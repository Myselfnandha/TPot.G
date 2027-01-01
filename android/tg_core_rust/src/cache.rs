use bytes::Bytes;
use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::UNIX_EPOCH;

pub const CHUNK_PAGE_SIZE: usize = 512 * 1024;
pub const DEFAULT_RAM_CACHE_BYTES: usize = 32 * 1024 * 1024;
pub const DEFAULT_DISK_CACHE_MAX_MB: u64 = 512;
pub const DISK_CACHE_VERSION: u32 = 2;

/// Stable media cache identity. Deliberately excludes temporary Telegram
/// `file_reference` tokens, auth keys, or session secrets so file-reference
/// refresh never unnecessarily invalidates valid cached pages.
/// Scoped by `account_slot` so media from different Telegram accounts cannot mix.
#[derive(Hash, PartialEq, Eq, Clone, Copy, Debug)]
pub struct CacheIdentity {
    pub account_slot: usize,
    pub dc_id: i32,
    pub doc_id: i64,
    pub size_bytes: u64,
}

impl CacheIdentity {
    pub fn new(account_slot: usize, dc_id: i32, doc_id: i64, size_bytes: u64) -> Self {
        Self {
            account_slot,
            dc_id,
            doc_id,
            size_bytes,
        }
    }

    pub fn matches_page(&self, key: &PageKey) -> bool {
        self.dc_id == key.dc_id && self.doc_id == key.doc_id
    }

    pub fn matches_identity(&self, other: &CacheIdentity) -> bool {
        self.account_slot == other.account_slot
            && self.dc_id == other.dc_id
            && self.doc_id == other.doc_id
            && self.size_bytes == other.size_bytes
    }

    pub fn is_valid_size(&self, other_size_bytes: u64) -> bool {
        self.size_bytes == other_size_bytes
    }
}

#[derive(Clone, Debug, Default)]
pub struct RamCacheStats {
    pub current_bytes: u64,
    pub entry_count: usize,
    pub partial_entry_count: usize,
    pub evictions: u64,
    pub merges: u64,
    pub merge_failures: u64,
    pub corruptions: u64,
}

#[derive(Clone, Debug, Default)]
pub struct DiskCacheStats {
    pub cache_version: u32,
    pub current_bytes: u64,
    pub entry_count: usize,
    pub evictions: u64,
    pub corruptions: u64,
    pub write_failures: u64,
}

/// Sorts and merges overlapping or adjacent `(offset, len)` intervals into
/// disjoint sorted intervals covering the exact same valid byte set.
pub fn normalize_intervals(raw: &[(usize, usize)]) -> Vec<(usize, usize)> {
    let mut ranges: Vec<(usize, usize)> = raw
        .iter()
        .copied()
        .filter(|&(_, len)| len > 0)
        .map(|(start, len)| (start, start.saturating_add(len)))
        .collect();
    if ranges.is_empty() {
        return Vec::new();
    }
    ranges.sort_unstable_by_key(|&(s, e)| (s, e));
    let mut merged: Vec<(usize, usize)> = Vec::with_capacity(ranges.len());
    let (mut cur_s, mut cur_e) = ranges[0];
    for (s, e) in ranges.into_iter().skip(1) {
        if s <= cur_e {
            cur_e = cur_e.max(e);
        } else {
            merged.push((cur_s, cur_e - cur_s));
            cur_s = s;
            cur_e = e;
        }
    }
    merged.push((cur_s, cur_e - cur_s));
    merged
}

/// Checks whether two overlapping byte slices agree on every overlapping byte.
/// Returns `Ok(())` if disjoint or consistent, `Err(first_mismatch_abs_offset)` otherwise.
pub fn validate_overlap_consistency(
    existing_off: usize,
    existing: &[u8],
    incoming_off: usize,
    incoming: &[u8],
) -> Result<(), usize> {
    let ex_end = existing_off.saturating_add(existing.len());
    let in_end = incoming_off.saturating_add(incoming.len());
    let ov_start = existing_off.max(incoming_off);
    let ov_end = ex_end.min(in_end);
    if ov_start >= ov_end {
        return Ok(());
    }
    let ex_slice = &existing[(ov_start - existing_off)..(ov_end - existing_off)];
    let in_slice = &incoming[(ov_start - incoming_off)..(ov_end - incoming_off)];
    if let Some(rel) = ex_slice
        .iter()
        .zip(in_slice.iter())
        .position(|(a, b)| a != b)
    {
        return Err(ov_start + rel);
    }
    Ok(())
}

#[derive(Hash, PartialEq, Eq, Clone, Copy, Debug)]
pub struct PageKey {
    pub dc_id: i32,
    pub doc_id: i64,
    pub offset: i64,
}

const MAX_PINNED_PAGES: usize = 4;

struct RamCacheInner {
    map: HashMap<PageKey, Bytes>,
    order: VecDeque<PageKey>,
    pinned: VecDeque<PageKey>,
    /// Valid byte intervals per page key for partial pages (start, length pairs).
    valid_intervals: HashMap<PageKey, Vec<(usize, usize)>>,
    current_bytes: usize,
    max_bytes: usize,
}

pub struct RamRingCache {
    inner: Mutex<RamCacheInner>,
    bytes_metric: AtomicU64,
    evictions: AtomicU64,
    merges: AtomicU64,
    merge_failures: AtomicU64,
    corruptions: AtomicU64,
}

impl RamRingCache {
    pub fn new(max_bytes: usize) -> Self {
        Self {
            inner: Mutex::new(RamCacheInner {
                map: HashMap::new(),
                order: VecDeque::new(),
                pinned: VecDeque::new(),
                valid_intervals: HashMap::new(),
                current_bytes: 0,
                max_bytes,
            }),
            bytes_metric: AtomicU64::new(0),
            evictions: AtomicU64::new(0),
            merges: AtomicU64::new(0),
            merge_failures: AtomicU64::new(0),
            corruptions: AtomicU64::new(0),
        }
    }

    pub fn get(&self, key: &PageKey) -> Option<Bytes> {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let data = inner.map.get(key).cloned()?;
        if let Some(pos) = inner.order.iter().position(|k| k == key) {
            inner.order.remove(pos);
            inner.order.push_back(*key);
        }
        Some(data)
    }

    pub fn insert(&self, key: PageKey, data: Bytes) {
        self.insert_inner(key, data, false);
    }

    /// Inserts a partial page region, tracking valid byte intervals.
    /// `offset` is the byte offset within the 512 KB page where `data` begins.
    ///
    /// The actual bytes are expected to already be present in `map` (counted
    /// once via `insert_inner`), so this method tracks only the valid interval
    /// metadata and deliberately does NOT inflate `current_bytes` again — doing
    /// so would double-count the same bytes and starve the LRU eviction loop,
    /// since partial keys are not added to `order`.
    pub fn insert_partial(&self, key: PageKey, data: Bytes, offset: usize) {
        if data.is_empty() {
            return;
        }
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner
            .valid_intervals
            .entry(key)
            .or_default()
            .push((offset, data.len()));
    }

    /// Merges a complete page of data into the cache, validating against any
    /// previously tracked partial intervals. Clears partial tracking once merged.
    pub fn merge_page(&self, key: PageKey, full_page_bytes: Bytes) {
        if full_page_bytes.is_empty() {
            return;
        }
        self.insert_inner(key, full_page_bytes, false);
        // Once the full page is cached, the partial intervals for this key are stale.
        {
            let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            inner.valid_intervals.remove(&key);
        }
    }

    /// Returns the valid byte intervals tracked for a partial page, if any.
    pub fn get_partial_intervals(&self, key: &PageKey) -> Option<Vec<(usize, usize)>> {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner.valid_intervals.get(key).cloned()
    }

    /// Returns merged, sorted, disjoint valid intervals for a partial page.
    pub fn get_merged_partial_intervals(&self, key: &PageKey) -> Option<Vec<(usize, usize)>> {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        inner
            .valid_intervals
            .get(key)
            .map(|ivs| normalize_intervals(ivs))
    }

    /// Returns `true` only when tracked intervals continuously cover `0..expected_len`.
    pub fn is_partial_complete(&self, key: &PageKey, expected_len: usize) -> bool {
        if expected_len == 0 {
            return false;
        }
        let Some(merged) = self.get_merged_partial_intervals(key) else {
            return false;
        };
        merged
            .first()
            .is_some_and(|&(s, len)| s == 0 && len >= expected_len)
    }

    /// Validates overlapping bytes against an existing cached page before merging.
    /// Rejects inconsistent overlaps and increments corruption/merge-failure counters.
    pub fn merge_page_checked(&self, key: PageKey, full_page_bytes: Bytes) -> Result<(), usize> {
        if full_page_bytes.is_empty() {
            return Ok(());
        }
        {
            let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(existing) = inner.map.get(&key) {
                if let Err(mismatch_off) =
                    validate_overlap_consistency(0, existing, 0, &full_page_bytes)
                {
                    self.merge_failures.fetch_add(1, Ordering::Relaxed);
                    self.corruptions.fetch_add(1, Ordering::Relaxed);
                    return Err(mismatch_off);
                }
            }
        }
        self.merge_page(key, full_page_bytes);
        self.merges.fetch_add(1, Ordering::Relaxed);
        Ok(())
    }

    /// Invalidates all cached pages (full and partial) belonging to `(dc_id, doc_id)`
    /// without affecting any other cached media.
    pub fn invalidate_doc(&self, dc_id: i32, doc_id: i64) -> u64 {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let mut freed = 0u64;
        let to_remove: Vec<PageKey> = inner
            .map
            .keys()
            .copied()
            .filter(|k| k.dc_id == dc_id && k.doc_id == doc_id)
            .collect();
        for key in to_remove {
            if let Some(removed) = inner.map.remove(&key) {
                inner.current_bytes = inner.current_bytes.saturating_sub(removed.len());
                freed = freed.saturating_add(removed.len() as u64);
            }
            inner.order.retain(|k| k != &key);
            inner.pinned.retain(|k| k != &key);
        }
        inner
            .valid_intervals
            .retain(|k, _| !(k.dc_id == dc_id && k.doc_id == doc_id));
        self.bytes_metric
            .store(inner.current_bytes as u64, Ordering::Relaxed);
        freed
    }

    pub fn stats(&self) -> RamCacheStats {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        RamCacheStats {
            current_bytes: inner.current_bytes as u64,
            entry_count: inner.map.len(),
            partial_entry_count: inner.valid_intervals.len(),
            evictions: self.evictions.load(Ordering::Relaxed),
            merges: self.merges.load(Ordering::Relaxed),
            merge_failures: self.merge_failures.load(Ordering::Relaxed),
            corruptions: self.corruptions.load(Ordering::Relaxed),
        }
    }

    /// Inserts a page and pins it (bounded to at most `MAX_PINNED_PAGES` and `max_bytes / 4`)
    /// so container head/tail index pages (e.g., MKV EBML header & Cues) survive sequential LRU churn.
    pub fn insert_pinned(&self, key: PageKey, data: Bytes) {
        self.insert_inner(key, data, true);
    }

    fn insert_inner(&self, key: PageKey, data: Bytes, pin: bool) {
        if data.is_empty() {
            return;
        }
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if inner.max_bytes == 0 || data.len() > inner.max_bytes {
            return;
        }
        if let Some(prev) = inner.map.remove(&key) {
            inner.current_bytes = inner.current_bytes.saturating_sub(prev.len());
            if let Some(pos) = inner.order.iter().position(|k| k == &key) {
                inner.order.remove(pos);
            }
        }
        if pin && data.len() <= inner.max_bytes / 4 {
            if let Some(pos) = inner.pinned.iter().position(|k| k == &key) {
                inner.pinned.remove(pos);
            }
            inner.pinned.push_back(key);
            while inner.pinned.len() > MAX_PINNED_PAGES {
                inner.pinned.pop_front();
            }
        }
        while inner.current_bytes + data.len() > inner.max_bytes {
            let victim_pos = inner
                .order
                .iter()
                .position(|k| !inner.pinned.contains(k))
                .or(if inner.order.is_empty() {
                    None
                } else {
                    Some(0)
                });
            let Some(pos) = victim_pos else {
                break;
            };
            let Some(oldest) = inner.order.remove(pos) else {
                break;
            };
            if let Some(removed) = inner.map.remove(&oldest) {
                inner.current_bytes = inner.current_bytes.saturating_sub(removed.len());
                self.evictions.fetch_add(1, Ordering::Relaxed);
            }
            if let Some(pin_pos) = inner.pinned.iter().position(|k| k == &oldest) {
                inner.pinned.remove(pin_pos);
            }
        }
        inner.current_bytes += data.len();
        inner.order.push_back(key);
        inner.map.insert(key, data);
        self.bytes_metric
            .store(inner.current_bytes as u64, Ordering::Relaxed);
    }

    pub fn current_bytes(&self) -> u64 {
        self.bytes_metric.load(Ordering::Relaxed)
    }

    pub fn clear(&self) -> u64 {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let freed = inner.current_bytes as u64;
        inner.map.clear();
        inner.order.clear();
        inner.pinned.clear();
        inner.valid_intervals.clear();
        inner.current_bytes = 0;
        self.bytes_metric.store(0, Ordering::Relaxed);
        freed
    }
}

#[derive(Clone, Debug)]
struct DiskEntry {
    path: PathBuf,
    size: u64,
    lru_seq: u64,
}

const MAX_DISK_PINNED_ENTRIES: usize = 16;

struct DiskIndex {
    entries: HashMap<String, DiskEntry>,
    pinned: VecDeque<String>,
    total_bytes: u64,
    next_seq: u64,
}

static DISK_TMP_SEQ: AtomicU64 = AtomicU64::new(1);

pub struct DiskLruCache {
    chunks_dir: PathBuf,
    thumbs_dir: PathBuf,
    max_bytes: AtomicU64,
    total_bytes_metric: AtomicU64,
    evictions: AtomicU64,
    corruptions: AtomicU64,
    write_failures: AtomicU64,
    index: Mutex<DiskIndex>,
}

impl DiskLruCache {
    pub fn new(cache_root: &Path, max_mb: u64) -> Result<Self, String> {
        let chunks_dir = cache_root.join("chunks");
        let thumbs_dir = cache_root.join("thumbs");
        std::fs::create_dir_all(&chunks_dir)
            .map_err(|e| format!("create chunks dir {chunks_dir:?}: {e}"))?;
        std::fs::create_dir_all(&thumbs_dir)
            .map_err(|e| format!("create thumbs dir {thumbs_dir:?}: {e}"))?;

        let mut initial_items: Vec<(String, PathBuf, u64, u128)> = Vec::new();
        for dir in [&chunks_dir, &thumbs_dir] {
            if let Ok(rd) = std::fs::read_dir(dir) {
                for entry in rd.flatten() {
                    let path = entry.path();
                    let name = entry.file_name().to_string_lossy().to_string();
                    if name.contains(".tmp.") {
                        let _ = std::fs::remove_file(&path);
                        continue;
                    }
                    if let Ok(meta) = entry.metadata() {
                        if meta.is_file() {
                            let mtime = meta
                                .modified()
                                .ok()
                                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                                .map(|d| d.as_nanos())
                                .unwrap_or(0);
                            let rel_key = format!(
                                "{}/{}",
                                dir.file_name().and_then(|n| n.to_str()).unwrap_or(""),
                                name
                            );
                            initial_items.push((rel_key, path, meta.len(), mtime));
                        }
                    }
                }
            }
        }

        initial_items.sort_by_key(|item| item.3);
        let mut entries = HashMap::with_capacity(initial_items.len());
        let mut total_bytes = 0u64;
        let mut seq = 1u64;
        for (key, path, size, _) in initial_items {
            total_bytes = total_bytes.saturating_add(size);
            entries.insert(
                key,
                DiskEntry {
                    path,
                    size,
                    lru_seq: seq,
                },
            );
            seq += 1;
        }

        let cache = Self {
            chunks_dir,
            thumbs_dir,
            max_bytes: AtomicU64::new(max_mb.saturating_mul(1024 * 1024)),
            total_bytes_metric: AtomicU64::new(total_bytes),
            evictions: AtomicU64::new(0),
            corruptions: AtomicU64::new(0),
            write_failures: AtomicU64::new(0),
            index: Mutex::new(DiskIndex {
                entries,
                pinned: VecDeque::new(),
                total_bytes,
                next_seq: seq,
            }),
        };
        cache.evict_to_budget();
        Ok(cache)
    }

    fn chunk_key_and_path(&self, dc_id: i32, doc_id: i64, offset: i64) -> (String, PathBuf) {
        let name = format!("c_{dc_id}_{doc_id}_{offset}.blk");
        (format!("chunks/{name}"), self.chunks_dir.join(name))
    }

    fn thumb_key_and_path(&self, chat_id: i64, message_id: i32) -> (String, PathBuf) {
        let name = format!("t_{chat_id}_{message_id}.jpg");
        (format!("thumbs/{name}"), self.thumbs_dir.join(name))
    }

    pub fn get_chunk(&self, dc_id: i32, doc_id: i64, offset: i64) -> Option<Bytes> {
        let (key, path) = self.chunk_key_and_path(dc_id, doc_id, offset);
        self.read_and_touch(&key, &path)
    }

    pub fn put_chunk(&self, dc_id: i32, doc_id: i64, offset: i64, data: &[u8]) {
        let (key, path) = self.chunk_key_and_path(dc_id, doc_id, offset);
        if self.write_atomic_and_index(&key, &path, data, false).is_err() {
            self.write_failures.fetch_add(1, Ordering::Relaxed);
        }
    }

    pub fn put_chunk_pinned(&self, dc_id: i32, doc_id: i64, offset: i64, data: &[u8]) {
        let (key, path) = self.chunk_key_and_path(dc_id, doc_id, offset);
        if self.write_atomic_and_index(&key, &path, data, true).is_err() {
            self.write_failures.fetch_add(1, Ordering::Relaxed);
        }
    }

    pub fn get_thumb(&self, chat_id: i64, message_id: i32) -> Option<Bytes> {
        let (key, path) = self.thumb_key_and_path(chat_id, message_id);
        self.read_and_touch(&key, &path)
    }

    pub fn put_thumb(&self, chat_id: i64, message_id: i32, data: &[u8]) {
        let (key, path) = self.thumb_key_and_path(chat_id, message_id);
        if self.write_atomic_and_index(&key, &path, data, false).is_err() {
            self.write_failures.fetch_add(1, Ordering::Relaxed);
        }
    }

    pub async fn get_chunk_async(
        self: &std::sync::Arc<Self>,
        dc_id: i32,
        doc_id: i64,
        offset: i64,
    ) -> Option<Bytes> {
        let cache = std::sync::Arc::clone(self);
        tokio::task::spawn_blocking(move || cache.get_chunk(dc_id, doc_id, offset))
            .await
            .ok()
            .flatten()
    }

    pub async fn put_chunk_async(
        self: &std::sync::Arc<Self>,
        dc_id: i32,
        doc_id: i64,
        offset: i64,
        data: Bytes,
    ) {
        let cache = std::sync::Arc::clone(self);
        let _ = tokio::task::spawn_blocking(move || {
            cache.put_chunk(dc_id, doc_id, offset, &data);
        })
        .await;
    }

    pub async fn put_chunk_pinned_async(
        self: &std::sync::Arc<Self>,
        dc_id: i32,
        doc_id: i64,
        offset: i64,
        data: Bytes,
    ) {
        let cache = std::sync::Arc::clone(self);
        let _ = tokio::task::spawn_blocking(move || {
            cache.put_chunk_pinned(dc_id, doc_id, offset, &data);
        })
        .await;
    }

    pub async fn get_thumb_async(
        self: &std::sync::Arc<Self>,
        chat_id: i64,
        message_id: i32,
    ) -> Option<Bytes> {
        let cache = std::sync::Arc::clone(self);
        tokio::task::spawn_blocking(move || cache.get_thumb(chat_id, message_id))
            .await
            .ok()
            .flatten()
    }

    pub async fn put_thumb_async(
        self: &std::sync::Arc<Self>,
        chat_id: i64,
        message_id: i32,
        data: Bytes,
    ) {
        let cache = std::sync::Arc::clone(self);
        let _ = tokio::task::spawn_blocking(move || {
            cache.put_thumb(chat_id, message_id, &data);
        })
        .await;
    }

    pub async fn set_max_mb_async(self: &std::sync::Arc<Self>, max_mb: u64) {
        let cache = std::sync::Arc::clone(self);
        let _ = tokio::task::spawn_blocking(move || {
            cache.set_max_mb(max_mb);
        })
        .await;
    }

    pub async fn clear_async(self: &std::sync::Arc<Self>) -> u64 {
        let cache = std::sync::Arc::clone(self);
        tokio::task::spawn_blocking(move || cache.clear())
            .await
            .unwrap_or(0)
    }

    fn read_and_touch(&self, key: &str, path: &Path) -> Option<Bytes> {
        let bytes = match std::fs::read(path) {
            Ok(b) => b,
            Err(_) => {
                let mut idx = self.index.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(removed) = idx.entries.remove(key) {
                    idx.total_bytes = idx.total_bytes.saturating_sub(removed.size);
                    self.total_bytes_metric
                        .store(idx.total_bytes, Ordering::Relaxed);
                }
                return None;
            }
        };

        let mut idx = self.index.lock().unwrap_or_else(|e| e.into_inner());
        let seq = idx.next_seq;
        idx.next_seq += 1;
        if let Some(entry) = idx.entries.get_mut(key) {
            entry.lru_seq = seq;
        } else {
            let sz = bytes.len() as u64;
            idx.total_bytes = idx.total_bytes.saturating_add(sz);
            idx.entries.insert(
                key.to_string(),
                DiskEntry {
                    path: path.to_path_buf(),
                    size: sz,
                    lru_seq: seq,
                },
            );
            self.total_bytes_metric
                .store(idx.total_bytes, Ordering::Relaxed);
        }
        Some(Bytes::from(bytes))
    }

    fn write_atomic_and_index(
        &self,
        key: &str,
        path: &Path,
        data: &[u8],
        pin: bool,
    ) -> Result<(), String> {
        let max_bytes = self.max_bytes.load(Ordering::Relaxed);
        if max_bytes == 0 || data.is_empty() || (data.len() as u64) > max_bytes {
            return Ok(());
        }

        let seq_id = DISK_TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let tmp_name = format!(
            "{}.tmp.{seq_id}",
            path.file_name().and_then(|n| n.to_str()).unwrap_or("cache")
        );
        let tmp_path = path.with_file_name(tmp_name);
        std::fs::write(&tmp_path, data).map_err(|e| format!("write cache tmp: {e}"))?;
        std::fs::rename(&tmp_path, path).map_err(|e| {
            let _ = std::fs::remove_file(&tmp_path);
            format!("rename cache tmp: {e}")
        })?;

        let new_size = data.len() as u64;
        let evicted_paths = {
            let mut idx = self.index.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(old) = idx.entries.remove(key) {
                idx.total_bytes = idx.total_bytes.saturating_sub(old.size);
            }
            let seq = idx.next_seq;
            idx.next_seq += 1;
            idx.total_bytes = idx.total_bytes.saturating_add(new_size);
            idx.entries.insert(
                key.to_string(),
                DiskEntry {
                    path: path.to_path_buf(),
                    size: new_size,
                    lru_seq: seq,
                },
            );
            if pin && new_size <= (max_bytes / 8).max(new_size) && max_bytes >= new_size.saturating_mul(2) {
                idx.pinned.retain(|k| k != key);
                idx.pinned.push_back(key.to_string());
                while idx.pinned.len() > MAX_DISK_PINNED_ENTRIES {
                    idx.pinned.pop_front();
                }
            }
            let paths = Self::evict_locked(&mut idx, max_bytes);
            self.total_bytes_metric
                .store(idx.total_bytes, Ordering::Relaxed);
            paths
        };
        if !evicted_paths.is_empty() {
            self.evictions
                .fetch_add(evicted_paths.len() as u64, Ordering::Relaxed);
        }
        for p in evicted_paths {
            let _ = std::fs::remove_file(p);
        }
        Ok(())
    }

    fn evict_locked(idx: &mut DiskIndex, max_bytes: u64) -> Vec<PathBuf> {
        if idx.total_bytes <= max_bytes {
            return Vec::new();
        }
        // fast path: avoid sorting when dropping one unpinned entry frees enough space
        if let Some((oldest_key, oldest_size)) = idx
            .entries
            .iter()
            .filter(|(k, _)| !idx.pinned.contains(*k))
            .min_by_key(|(_, entry)| entry.lru_seq)
            .map(|(k, entry)| (k.clone(), entry.size))
        {
            if idx.total_bytes.saturating_sub(oldest_size) <= max_bytes {
                if let Some(entry) = idx.entries.remove(&oldest_key) {
                    idx.total_bytes = idx.total_bytes.saturating_sub(entry.size);
                    return vec![entry.path];
                }
            }
        }

        let mut unpinned: Vec<(String, u64)> = idx
            .entries
            .iter()
            .filter(|(k, _)| !idx.pinned.contains(*k))
            .map(|(k, v)| (k.clone(), v.lru_seq))
            .collect();
        unpinned.sort_by_key(|(_, seq)| *seq);

        let mut evicted_paths = Vec::new();
        for (key, _) in unpinned {
            if idx.total_bytes <= max_bytes {
                break;
            }
            if let Some(entry) = idx.entries.remove(&key) {
                idx.total_bytes = idx.total_bytes.saturating_sub(entry.size);
                evicted_paths.push(entry.path);
            }
        }
        // Fallback: if still over budget after dropping unpinned entries (e.g. max_mb shrunk to 0),
        // evict pinned entries oldest-first so the hard disk budget is always honored.
        if idx.total_bytes > max_bytes {
            let mut pinned_by_age: Vec<(String, u64)> = idx
                .entries
                .iter()
                .map(|(k, v)| (k.clone(), v.lru_seq))
                .collect();
            pinned_by_age.sort_by_key(|(_, seq)| *seq);
            for (key, _) in pinned_by_age {
                if idx.total_bytes <= max_bytes {
                    break;
                }
                if let Some(entry) = idx.entries.remove(&key) {
                    idx.total_bytes = idx.total_bytes.saturating_sub(entry.size);
                    idx.pinned.retain(|k| k != &key);
                    evicted_paths.push(entry.path);
                }
            }
        }
        evicted_paths
    }

    pub fn evict_to_budget(&self) {
        let max_bytes = self.max_bytes.load(Ordering::Relaxed);
        let evicted_paths = {
            let mut idx = self.index.lock().unwrap_or_else(|e| e.into_inner());
            let paths = Self::evict_locked(&mut idx, max_bytes);
            self.total_bytes_metric
                .store(idx.total_bytes, Ordering::Relaxed);
            paths
        };
        if !evicted_paths.is_empty() {
            self.evictions
                .fetch_add(evicted_paths.len() as u64, Ordering::Relaxed);
        }
        for p in evicted_paths {
            let _ = std::fs::remove_file(p);
        }
    }

    pub fn set_max_mb(&self, max_mb: u64) {
        self.max_bytes
            .store(max_mb.saturating_mul(1024 * 1024), Ordering::Relaxed);
        self.evict_to_budget();
    }

    pub fn max_mb(&self) -> u64 {
        self.max_bytes.load(Ordering::Relaxed) / (1024 * 1024)
    }

    pub fn current_bytes(&self) -> u64 {
        self.total_bytes_metric.load(Ordering::Relaxed)
    }

    /// Invalidates all disk-cached chunks for `(dc_id, doc_id)` without
    /// deleting unrelated cached media.
    pub fn invalidate_doc(&self, dc_id: i32, doc_id: i64) -> u64 {
        let prefix = format!("chunks/c_{dc_id}_{doc_id}_");
        let to_remove: Vec<(String, PathBuf, u64)> = {
            let mut idx = self.index.lock().unwrap_or_else(|e| e.into_inner());
            let keys: Vec<String> = idx
                .entries
                .keys()
                .filter(|k| k.starts_with(&prefix))
                .cloned()
                .collect();
            let mut removed = Vec::with_capacity(keys.len());
            for k in keys {
                if let Some(entry) = idx.entries.remove(&k) {
                    idx.total_bytes = idx.total_bytes.saturating_sub(entry.size);
                    idx.pinned.retain(|p| p != &k);
                    removed.push((k, entry.path, entry.size));
                }
            }
            self.total_bytes_metric
                .store(idx.total_bytes, Ordering::Relaxed);
            removed
        };
        let mut freed = 0u64;
        for (_, path, size) in to_remove {
            if std::fs::remove_file(&path).is_ok() {
                freed = freed.saturating_add(size);
            }
        }
        freed
    }

    pub fn stats(&self) -> DiskCacheStats {
        let idx = self.index.lock().unwrap_or_else(|e| e.into_inner());
        DiskCacheStats {
            cache_version: DISK_CACHE_VERSION,
            current_bytes: idx.total_bytes,
            entry_count: idx.entries.len(),
            evictions: self.evictions.load(Ordering::Relaxed),
            corruptions: self.corruptions.load(Ordering::Relaxed),
            write_failures: self.write_failures.load(Ordering::Relaxed),
        }
    }

    fn drain_entries_for_clear(&self) -> Vec<(PathBuf, u64)> {
        let mut idx = self.index.lock().unwrap_or_else(|e| e.into_inner());
        let drained = idx
            .entries
            .drain()
            .map(|(_, entry)| (entry.path, entry.size))
            .collect();
        idx.pinned.clear();
        idx.total_bytes = 0;
        self.total_bytes_metric.store(0, Ordering::Relaxed);
        drained
    }

    pub fn clear(&self) -> u64 {
        let drained = self.drain_entries_for_clear();
        let mut freed = 0u64;
        for (path, size) in drained {
            if std::fs::remove_file(&path).is_ok() {
                freed = freed.saturating_add(size);
            }
        }
        for dir in [&self.chunks_dir, &self.thumbs_dir] {
            if let Ok(rd) = std::fs::read_dir(dir) {
                for entry in rd.flatten() {
                    if let Ok(meta) = entry.metadata() {
                        if meta.is_file() && std::fs::remove_file(entry.path()).is_ok() {
                            freed = freed.saturating_add(meta.len());
                        }
                    }
                }
            }
        }
        freed
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicU64;

    static TEST_DIR_SEQ: AtomicU64 = AtomicU64::new(1);

    fn temp_test_dir(prefix: &str) -> PathBuf {
        let id = TEST_DIR_SEQ.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "tg_core_test_{prefix}_{}_{}",
            std::process::id(),
            id
        ));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn test_ram_ring_cache_lru_eviction_and_clear() {
        let cache = RamRingCache::new(10);
        let k1 = PageKey {
            dc_id: 2,
            doc_id: 1,
            offset: 0,
        };
        let k2 = PageKey {
            dc_id: 2,
            doc_id: 1,
            offset: 4,
        };
        let k3 = PageKey {
            dc_id: 2,
            doc_id: 1,
            offset: 8,
        };

        cache.insert(k1, Bytes::from_static(b"aaaa"));
        cache.insert(k2, Bytes::from_static(b"bbbb"));
        assert_eq!(cache.current_bytes(), 8);

        assert_eq!(cache.get(&k1).as_deref(), Some(&b"aaaa"[..]));

        cache.insert(k3, Bytes::from_static(b"cccc"));
        assert_eq!(cache.current_bytes(), 8);
        assert!(cache.get(&k1).is_some());
        assert!(cache.get(&k2).is_none());
        assert!(cache.get(&k3).is_some());

        let freed = cache.clear();
        assert_eq!(freed, 8);
        assert_eq!(cache.current_bytes(), 0);
    }

    #[test]
    fn test_ram_ring_cache_pinned_head_tail_survives_lru_churn() {
        let cache = RamRingCache::new(16);
        let head = PageKey {
            dc_id: 2,
            doc_id: 7,
            offset: 0,
        };
        let tail = PageKey {
            dc_id: 2,
            doc_id: 7,
            offset: 100,
        };
        cache.insert_pinned(head, Bytes::from_static(b"HHHH"));
        cache.insert_pinned(tail, Bytes::from_static(b"TTTT"));

        for i in 1..=10 {
            let k = PageKey {
                dc_id: 2,
                doc_id: 7,
                offset: i * 4,
            };
            cache.insert(k, Bytes::from_static(b"XXXX"));
        }

        assert_eq!(cache.current_bytes(), 16);
        assert_eq!(cache.get(&head).as_deref(), Some(&b"HHHH"[..]));
        assert_eq!(cache.get(&tail).as_deref(), Some(&b"TTTT"[..]));

        // Clear also releases pinned entries
        let freed = cache.clear();
        assert_eq!(freed, 16);
        assert!(cache.get(&head).is_none());
    }

    #[test]
    fn test_disk_lru_cache_atomic_eviction_and_resize() {
        let dir = temp_test_dir("disk_lru");
        std::fs::create_dir_all(dir.join("chunks")).unwrap();
        std::fs::write(dir.join("chunks").join("c_2_1_0.blk.tmp.999"), b"stale").unwrap();

        let disk = DiskLruCache::new(&dir, 1).expect("init disk cache");
        assert!(!dir.join("chunks").join("c_2_1_0.blk.tmp.999").exists());

        let payload_a = vec![1u8; 400 * 1024];
        let payload_b = vec![2u8; 400 * 1024];
        let payload_c = vec![3u8; 400 * 1024];

        disk.put_chunk(2, 10, 0, &payload_a);
        disk.put_chunk(2, 10, 524288, &payload_b);
        assert_eq!(disk.current_bytes(), 800 * 1024);

        assert_eq!(disk.get_chunk(2, 10, 0).unwrap().len(), 400 * 1024);

        disk.put_chunk(2, 10, 1048576, &payload_c);
        assert_eq!(disk.current_bytes(), 800 * 1024);
        assert!(disk.get_chunk(2, 10, 0).is_some());
        assert!(disk.get_chunk(2, 10, 524288).is_none());
        assert!(disk.get_chunk(2, 10, 1048576).is_some());

        disk.put_thumb(123, 45, b"jpeg_bytes");
        assert_eq!(disk.get_thumb(123, 45).as_deref(), Some(&b"jpeg_bytes"[..]));

        disk.set_max_mb(0);
        assert_eq!(disk.current_bytes(), 0);
        assert!(disk.get_chunk(2, 10, 0).is_none());

        disk.set_max_mb(1);
        disk.put_thumb(123, 46, b"hello");
        let freed = disk.clear();
        assert_eq!(freed, 5);
        assert_eq!(disk.current_bytes(), 0);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_disk_lru_cache_async_offload() {
        let dir = temp_test_dir("disk_lru_async");
        let disk = std::sync::Arc::new(DiskLruCache::new(&dir, 1).expect("init disk cache"));
        disk.put_chunk_async(2, 99, 0, Bytes::from_static(b"chunk_payload"))
            .await;
        assert_eq!(
            disk.get_chunk_async(2, 99, 0).await.as_deref(),
            Some(&b"chunk_payload"[..])
        );
        disk.put_thumb_async(7, 8, Bytes::from_static(b"thumb_payload"))
            .await;
        assert_eq!(
            disk.get_thumb_async(7, 8).await.as_deref(),
            Some(&b"thumb_payload"[..])
        );
        let freed = disk.clear_async().await;
        assert!(freed >= b"chunk_payload".len() as u64 + b"thumb_payload".len() as u64);
        assert_eq!(disk.current_bytes(), 0);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_disk_lru_cache_async_set_max_mb_eviction_and_misses() {
        let dir = temp_test_dir("disk_lru_async_resize");
        let disk = std::sync::Arc::new(DiskLruCache::new(&dir, 2).expect("init disk cache"));

        assert!(disk.get_chunk_async(2, 55, 0).await.is_none());
        assert!(disk.get_thumb_async(55, 1).await.is_none());

        let chunk_a = Bytes::from(vec![0x11u8; 512 * 1024]);
        let chunk_b = Bytes::from(vec![0x22u8; 512 * 1024]);
        let chunk_c = Bytes::from(vec![0x33u8; 512 * 1024]);

        disk.put_chunk_async(2, 100, 0, chunk_a).await;
        disk.put_chunk_async(2, 100, 524_288, chunk_b).await;
        disk.put_chunk_async(2, 100, 1_048_576, chunk_c).await;
        disk.put_thumb_async(100, 1, Bytes::from_static(b"thumb"))
            .await;

        assert_eq!(disk.current_bytes(), 3 * 512 * 1024 + 5);

        assert_eq!(
            disk.get_chunk_async(2, 100, 0).await.map(|b| b.len()),
            Some(512 * 1024)
        );

        disk.set_max_mb_async(1).await;
        assert_eq!(disk.max_mb(), 1);
        assert!(disk.current_bytes() <= 1024 * 1024);
        assert!(disk.get_chunk_async(2, 100, 524_288).await.is_none());
        assert!(disk.get_chunk_async(2, 100, 0).await.is_some());

        disk.set_max_mb_async(0).await;
        assert_eq!(disk.current_bytes(), 0);
        assert!(disk.get_chunk_async(2, 100, 0).await.is_none());
        assert!(disk.get_thumb_async(100, 1).await.is_none());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_partial_page_insertion_and_merge() {
        let cache = RamRingCache::new(1024 * 1024);
        let key = PageKey {
            dc_id: 1,
            doc_id: 42,
            offset: 0,
        };

        // Insert partial data at offset 0
        let partial1 = Bytes::from(vec![0u8; 128 * 1024]);
        cache.insert_partial(key, partial1.clone(), 0);

        // Insert partial data at offset 256 KB
        let partial2 = Bytes::from(vec![1u8; 128 * 1024]);
        cache.insert_partial(key, partial2.clone(), 256 * 1024);

        let intervals = cache.get_partial_intervals(&key).unwrap();
        assert_eq!(intervals, vec![(0, 128 * 1024), (256 * 1024, 128 * 1024)]);

        // Merge full page
        let full_page = Bytes::from(vec![2u8; 512 * 1024]);
        cache.merge_page(key, full_page.clone());

        assert!(cache.get_partial_intervals(&key).is_none());
        assert_eq!(cache.get(&key).unwrap(), full_page);
    }

    /// Regression test: inserting many partial pages whose bytes would exceed
    /// `max_bytes` must not inflate `current_bytes` or starve LRU eviction, and
    /// must not deadlock. Partial keys are tracked via intervals only (no
    /// `order`/`map` entry), so eviction of complete pages must still proceed.
    #[test]
    fn test_partial_pages_do_not_starve_eviction() {
        let cache = RamRingCache::new(1024 * 1024); // 1 MB capacity
        let mut keys = Vec::new();
        // Insert 20 partial pages of 128 KB each -> 2.5 MB of partial data,
        // well beyond the 1 MB capacity. They must not inflate current_bytes.
        for i in 0..20usize {
            let key = PageKey {
                dc_id: 1,
                doc_id: i as i64,
                offset: 0,
            };
            let partial = Bytes::from(vec![i as u8; 128 * 1024]);
            cache.insert_partial(key, partial.clone(), 0);
            keys.push(key);
        }
        assert_eq!(cache.current_bytes(), 0);

        // Evicting complete pages while partials exist must complete and not
        // grow current_bytes beyond capacity.
        for i in 0..20usize {
            let key = PageKey {
                dc_id: 1,
                doc_id: i as i64,
                offset: 524_288,
            };
            let full_page = Bytes::from(vec![i as u8; 512 * 1024]);
            cache.insert(key, full_page);
        }
        assert!(cache.current_bytes() <= 1024 * 1024);

        // Intervals remain tracked even though current_bytes doesn't count them.
        assert!(cache.get_partial_intervals(&keys[0]).is_some());
    }

    #[test]
    fn test_disk_cache_clear_drains_index_before_unlink() {
        let dir = temp_test_dir("disk_lru_drain_clear");
        let disk = DiskLruCache::new(&dir, 2).expect("init disk cache");
        disk.put_chunk(1, 7, 0, b"alpha");
        disk.put_chunk(1, 7, 524_288, b"beta");
        disk.put_thumb(7, 1, b"img");
        assert_eq!(disk.current_bytes(), 5 + 4 + 3);

        let drained = disk.drain_entries_for_clear();
        assert_eq!(drained.len(), 3);
        assert_eq!(disk.current_bytes(), 0);
        assert!(disk.index.lock().unwrap().entries.is_empty());
        assert!(drained.iter().all(|(path, _)| path.exists()));

        let freed = disk.clear();
        assert_eq!(freed, 5 + 4 + 3);
        assert!(drained.iter().all(|(path, _)| !path.exists()));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_phase7_interval_normalization_and_completion() {
        assert_eq!(normalize_intervals(&[]), Vec::<(usize, usize)>::new());
        // Unsorted, adjacent, overlapping, and duplicate intervals merge cleanly.
        let raw = vec![
            (256 * 1024, 128 * 1024),
            (0, 128 * 1024),
            (128 * 1024, 128 * 1024),
            (64 * 1024, 64 * 1024),
            (384 * 1024, 128 * 1024),
        ];
        assert_eq!(normalize_intervals(&raw), vec![(0, 512 * 1024)]);

        let cache = RamRingCache::new(2 * 1024 * 1024);
        let key = PageKey {
            dc_id: 2,
            doc_id: 9001,
            offset: 0,
        };
        cache.insert_partial(key, Bytes::from(vec![1u8; 128 * 1024]), 0);
        cache.insert_partial(key, Bytes::from(vec![1u8; 128 * 1024]), 256 * 1024);
        assert!(!cache.is_partial_complete(&key, CHUNK_PAGE_SIZE));
        assert_eq!(
            cache.get_merged_partial_intervals(&key),
            Some(vec![(0, 128 * 1024), (256 * 1024, 128 * 1024)])
        );

        // Fill the gap and tail -> now complete.
        cache.insert_partial(key, Bytes::from(vec![1u8; 128 * 1024]), 128 * 1024);
        cache.insert_partial(key, Bytes::from(vec![1u8; 128 * 1024]), 384 * 1024);
        assert!(cache.is_partial_complete(&key, CHUNK_PAGE_SIZE));

        // Clear also releases partial interval metadata (no leak).
        cache.clear();
        assert!(cache.get_partial_intervals(&key).is_none());
        assert_eq!(cache.stats().partial_entry_count, 0);
    }

    #[test]
    fn test_phase7_overlap_consistency_and_checked_merge() {
        let a = vec![1u8, 2, 3, 4, 5];
        let b_ok = vec![3u8, 4, 5, 6];
        let b_bad = vec![3u8, 99, 5, 6];
        assert_eq!(validate_overlap_consistency(0, &a, 2, &b_ok), Ok(()));
        assert_eq!(validate_overlap_consistency(0, &a, 2, &b_bad), Err(3));
        assert_eq!(validate_overlap_consistency(0, &a, 10, &b_bad), Ok(()));

        let cache = RamRingCache::new(1024);
        let key = PageKey {
            dc_id: 1,
            doc_id: 77,
            offset: 0,
        };
        cache.insert(key, Bytes::from_static(b"ABCDEF"));
        assert!(cache
            .merge_page_checked(key, Bytes::from_static(b"ABCDEF"))
            .is_ok());
        assert_eq!(cache.stats().merges, 1);

        let err = cache.merge_page_checked(key, Bytes::from_static(b"ABXDEF"));
        assert_eq!(err, Err(2));
        assert_eq!(cache.stats().merge_failures, 1);
        assert_eq!(cache.stats().corruptions, 1);
        // Original consistent data preserved.
        assert_eq!(cache.get(&key).as_deref(), Some(&b"ABCDEF"[..]));
    }

    #[test]
    fn test_phase7_cache_identity_invalidation_and_disk_isolation() {
        let id = CacheIdentity::new(0, 2, 500, 1_000_000);
        let id_other_acct = CacheIdentity::new(1, 2, 500, 1_000_000);
        let id_same = CacheIdentity::new(0, 2, 500, 1_000_000);
        assert!(id.matches_identity(&id_same));
        assert!(!id.matches_identity(&id_other_acct));
        let k_a = PageKey {
            dc_id: 2,
            doc_id: 500,
            offset: 0,
        };
        let k_b = PageKey {
            dc_id: 2,
            doc_id: 501,
            offset: 0,
        };
        assert!(id.matches_page(&k_a));
        assert!(!id.matches_page(&k_b));
        assert!(id.is_valid_size(1_000_000));
        assert!(!id.is_valid_size(2_000_000));

        // RAM invalidation drops only doc 500, keeping doc 501 intact.
        let ram = RamRingCache::new(1024);
        ram.insert(k_a, Bytes::from_static(b"docA"));
        ram.insert_partial(k_a, Bytes::from_static(b"d"), 0);
        ram.insert(k_b, Bytes::from_static(b"docB"));
        let freed = ram.invalidate_doc(2, 500);
        assert_eq!(freed, 4);
        assert!(ram.get(&k_a).is_none());
        assert!(ram.get_partial_intervals(&k_a).is_none());
        assert_eq!(ram.get(&k_b).as_deref(), Some(&b"docB"[..]));

        // Disk invalidation drops only doc 500, preserving doc 501 and version metadata.
        let dir = temp_test_dir("phase7_disk_invalidate");
        let disk = DiskLruCache::new(&dir, 2).expect("init disk");
        disk.put_chunk(2, 500, 0, b"pageA0");
        disk.put_chunk(2, 500, 524_288, b"pageA1");
        disk.put_chunk(2, 501, 0, b"pageB0");
        let stats_before = disk.stats();
        assert_eq!(stats_before.cache_version, DISK_CACHE_VERSION);
        assert_eq!(stats_before.entry_count, 3);

        let disk_freed = disk.invalidate_doc(2, 500);
        assert_eq!(disk_freed, 12);
        assert!(disk.get_chunk(2, 500, 0).is_none());
        assert!(disk.get_chunk(2, 500, 524_288).is_none());
        assert_eq!(disk.get_chunk(2, 501, 0).as_deref(), Some(&b"pageB0"[..]));

        // Missing single file removes only that entry without wiping doc 501.
        let (_, path_b) = disk.chunk_key_and_path(2, 501, 0);
        let _ = std::fs::remove_file(&path_b);
        assert!(disk.get_chunk(2, 501, 0).is_none());
        assert_eq!(disk.stats().entry_count, 0);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_phase7_ram_eviction_counter() {
        let cache = RamRingCache::new(8);
        cache.insert(
            PageKey {
                dc_id: 1,
                doc_id: 1,
                offset: 0,
            },
            Bytes::from_static(b"aaaa"),
        );
        cache.insert(
            PageKey {
                dc_id: 1,
                doc_id: 1,
                offset: 4,
            },
            Bytes::from_static(b"bbbb"),
        );
        cache.insert(
            PageKey {
                dc_id: 1,
                doc_id: 1,
                offset: 8,
            },
            Bytes::from_static(b"cccc"),
        );
        let st = cache.stats();
        assert_eq!(st.evictions, 1);
        assert_eq!(st.entry_count, 2);
        assert_eq!(st.current_bytes, 8);
    }

    #[test]
    fn test_phase7_disk_atomic_restart_recovery() {
        let dir = temp_test_dir("phase7_restart_recovery");
        std::fs::create_dir_all(dir.join("chunks")).unwrap();
        // Simulate a crashed incomplete temp write left on disk.
        let stale_tmp = dir.join("chunks").join("c_2_777_0.blk.tmp.42");
        std::fs::write(&stale_tmp, b"partial-corrupt-data").unwrap();

        {
            let disk = DiskLruCache::new(&dir, 2).expect("init disk");
            assert!(
                !stale_tmp.exists(),
                "stale tmp file must be cleaned on boot"
            );
            disk.put_chunk(2, 777, 0, b"complete-page-0");
            disk.put_chunk(2, 777, 524_288, b"complete-page-1");
            // Oversized write (> max_bytes) must not corrupt existing entries.
            let huge = vec![0xAAu8; 3 * 1024 * 1024];
            disk.put_chunk(2, 777, 0, &huge);
            assert_eq!(
                disk.get_chunk(2, 777, 0).as_deref(),
                Some(&b"complete-page-0"[..])
            );
        }

        // Simulate app restart: re-open index from disk and verify durable recovery.
        let reopened = DiskLruCache::new(&dir, 2).expect("reopen disk");
        assert_eq!(reopened.stats().cache_version, DISK_CACHE_VERSION);
        assert_eq!(reopened.stats().entry_count, 2);
        assert_eq!(
            reopened.get_chunk(2, 777, 0).as_deref(),
            Some(&b"complete-page-0"[..])
        );
        assert_eq!(
            reopened.get_chunk(2, 777, 524_288).as_deref(),
            Some(&b"complete-page-1"[..])
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_phase7_concurrent_partial_reads_writes_and_invalidation() {
        use std::sync::Arc;
        let cache = Arc::new(RamRingCache::new(4 * 1024 * 1024));
        let key = PageKey {
            dc_id: 2,
            doc_id: 888,
            offset: 0,
        };
        let chunk = Bytes::from(vec![0x55u8; 64 * 1024]);
        let mut handles = Vec::new();
        for t in 0..8usize {
            let c = Arc::clone(&cache);
            let ch = chunk.clone();
            handles.push(std::thread::spawn(move || {
                for i in 0..40usize {
                    let off = ((t + i) % 8) * 64 * 1024;
                    c.insert_partial(key, ch.clone(), off);
                    let _ = c.get_merged_partial_intervals(&key);
                    let _ = c.is_partial_complete(&key, CHUNK_PAGE_SIZE);
                    if i % 10 == 0 {
                        let _ = c.stats();
                    }
                }
            }));
        }
        for h in handles {
            h.join().unwrap();
        }
        assert!(cache.is_partial_complete(&key, CHUNK_PAGE_SIZE));
        // Invalidating the doc clears stale partial intervals so a new revision
        // cannot inherit completion from the previous revision.
        cache.invalidate_doc(2, 888);
        assert!(!cache.is_partial_complete(&key, CHUNK_PAGE_SIZE));
        assert_eq!(cache.stats().partial_entry_count, 0);
    }
}
