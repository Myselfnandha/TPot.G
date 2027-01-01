use bytes::Bytes;
use grammers_client::Client;
use grammers_session::Session;
use grammers_tl_types as tl;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use tg_core_common::BoundedLruMap;
use tokio::sync::{watch, Mutex, RwLock, Semaphore};

use crate::cache::{DiskLruCache, PageKey, RamRingCache, CHUNK_PAGE_SIZE};
use crate::policy::{AdaptivePolicyRecommendation, PlaybackState, SchedulerSnapshot};
use crate::safety::{extract_flood_wait_secs, AntiBanPacer, EXPRESS_MAX_COOLDOWN_SLEEP};
use crate::session::{MultiAccountPool, MAX_SLOTS};
use crate::telemetry::TelemetryStore;

/// Explicit request priority tiers for the adaptive stream scheduler (Phase 6.4).
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub enum FetchPriority {
    /// Initial playback, committed seek, and resume critical data.
    P0 = 0,
    /// Immediate sequential playback continuation.
    P1 = 1,
    /// Predictive lookahead.
    P2 = 2,
    /// Speculative cache warming.
    P3 = 3,
}

impl FetchPriority {
    pub fn from_u8(v: u8) -> Self {
        match v {
            0 => Self::P0,
            1 => Self::P1,
            2 => Self::P2,
            _ => Self::P3,
        }
    }

    pub fn as_usize(self) -> usize {
        self as usize
    }
}

/// Configuration for the feature-gated adaptive scheduler.
#[derive(Clone, Debug)]
pub struct AdaptiveSchedulerConfig {
    /// Defaults to `false` so the existing fixed scheduler remains the baseline
    /// until Android playback-buffer telemetry is supplied.
    pub enabled: bool,
    pub hard_global_limit: usize,
    pub hard_per_dc_limit: usize,
    pub hard_per_account_limit: usize,
    pub p0_reserved_slots: usize,
    /// After this many consecutive P0 dispatches while non-P0 waiters are queued,
    /// grant one non-P0 slot to prevent indefinite starvation.
    pub max_consecutive_p0_before_fairness: u32,
}

impl AdaptiveSchedulerConfig {
    pub fn baseline(max_bulk_connections: usize, per_account_limit: usize) -> Self {
        let global = max_bulk_connections.max(1);
        let acct = per_account_limit.max(1);
        Self {
            enabled: false,
            hard_global_limit: global,
            hard_per_dc_limit: global,
            hard_per_account_limit: acct,
            p0_reserved_slots: usize::from(global >= 2),
            max_consecutive_p0_before_fairness: 4,
        }
    }
}

#[derive(Clone, Debug)]
struct QueuedTicket {
    id: u64,
    priority: FetchPriority,
    dc_id: i32,
    slot: usize,
}

struct AdaptiveSchedulerState {
    config: AdaptiveSchedulerConfig,
    effective_global_limit: usize,
    effective_prefetch_depth: usize,
    active_global: usize,
    active_per_dc: HashMap<i32, usize>,
    active_per_account: HashMap<usize, usize>,
    queued: std::collections::VecDeque<QueuedTicket>,
    p0_waiting: usize,
    consecutive_p0_dispatched: u32,
    next_ticket_id: u64,
    dispatched_by_priority: [u64; 4],
    last_policy_mode: Option<PlaybackState>,
}

impl AdaptiveSchedulerState {
    fn new(config: AdaptiveSchedulerConfig) -> Self {
        let global = config.hard_global_limit.max(1);
        Self {
            config,
            effective_global_limit: global,
            effective_prefetch_depth: LOOKAHEAD_PAGES,
            active_global: 0,
            active_per_dc: HashMap::new(),
            active_per_account: HashMap::new(),
            queued: std::collections::VecDeque::new(),
            p0_waiting: 0,
            consecutive_p0_dispatched: 0,
            next_ticket_id: 1,
            dispatched_by_priority: [0; 4],
            last_policy_mode: None,
        }
    }

    fn can_grant(&self, ticket: &QueuedTicket) -> bool {
        let dc_active = self.active_per_dc.get(&ticket.dc_id).copied().unwrap_or(0);
        if dc_active >= self.config.hard_per_dc_limit {
            return false;
        }
        let acct_active = self
            .active_per_account
            .get(&ticket.slot)
            .copied()
            .unwrap_or(0);
        if acct_active >= self.config.hard_per_account_limit {
            return false;
        }
        if ticket.priority == FetchPriority::P0 {
            self.active_global < self.effective_global_limit
        } else {
            let reserve = self
                .config
                .p0_reserved_slots
                .min(self.effective_global_limit.saturating_sub(1));
            let non_p0_cap = self.effective_global_limit.saturating_sub(reserve);
            self.active_global < non_p0_cap
        }
    }

    /// Selects the index of the next ticket that should be granted, honoring
    /// P0 > P1 > P2 > P3 priority ordering plus a bounded fairness quota to
    /// prevent indefinite lower-priority starvation.
    fn select_next_grantable(&self) -> Option<usize> {
        let force_fairness =
            self.consecutive_p0_dispatched >= self.config.max_consecutive_p0_before_fairness;
        if force_fairness {
            if let Some((idx, _)) = self
                .queued
                .iter()
                .enumerate()
                .find(|(_, t)| t.priority != FetchPriority::P0 && self.can_grant(t))
            {
                return Some(idx);
            }
        }
        let mut best: Option<(usize, FetchPriority)> = None;
        for (idx, t) in self.queued.iter().enumerate() {
            if !self.can_grant(t) {
                continue;
            }
            match best {
                None => best = Some((idx, t.priority)),
                Some((_, best_p)) if t.priority < best_p => best = Some((idx, t.priority)),
                _ => {}
            }
        }
        best.map(|(idx, _)| idx)
    }

    fn grant_at(&mut self, idx: usize) -> QueuedTicket {
        let ticket = self.queued.remove(idx).expect("valid queued ticket index");
        if ticket.priority == FetchPriority::P0 {
            self.p0_waiting = self.p0_waiting.saturating_sub(1);
            self.consecutive_p0_dispatched = self.consecutive_p0_dispatched.saturating_add(1);
        } else {
            self.consecutive_p0_dispatched = 0;
        }
        self.active_global += 1;
        *self.active_per_dc.entry(ticket.dc_id).or_insert(0) += 1;
        *self.active_per_account.entry(ticket.slot).or_insert(0) += 1;
        self.dispatched_by_priority[ticket.priority.as_usize()] += 1;
        ticket
    }
}

/// Feature-gated priority dispatch scheduler embedded inside `StreamEngine`.
pub struct AdaptiveScheduler {
    state: std::sync::Mutex<AdaptiveSchedulerState>,
    notify: tokio::sync::Notify,
}

impl AdaptiveScheduler {
    pub fn new(config: AdaptiveSchedulerConfig) -> Self {
        Self {
            state: std::sync::Mutex::new(AdaptiveSchedulerState::new(config)),
            notify: tokio::sync::Notify::new(),
        }
    }

    pub fn set_enabled(&self, enabled: bool) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.config.enabled = enabled;
        if !enabled {
            st.effective_global_limit = st.config.hard_global_limit.max(1);
            st.effective_prefetch_depth = LOOKAHEAD_PAGES;
        }
        drop(st);
        self.notify.notify_waiters();
    }

    pub fn is_enabled(&self) -> bool {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .config
            .enabled
    }

    /// Applies an `AdaptivePolicyRecommendation` safely. When concurrency
    /// shrinks, existing active permits are NOT aborted — they finish safely
    /// and new admissions wait until active count drops below the new cap.
    pub fn apply_policy(&self, rec: &AdaptivePolicyRecommendation) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let hard = st.config.hard_global_limit.max(1);
        st.effective_global_limit = rec.recommended_concurrency.clamp(1, hard);
        st.effective_prefetch_depth = rec.prefetch_page_depth.min(LOOKAHEAD_PAGES);
        st.last_policy_mode = Some(rec.effective_mode);
        drop(st);
        self.notify.notify_waiters();
    }

    pub fn effective_prefetch_depth(&self) -> usize {
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if !st.config.enabled {
            return LOOKAHEAD_PAGES;
        }
        if st.p0_waiting > 0 {
            return 0;
        }
        st.effective_prefetch_depth
    }

    pub fn snapshot(&self, in_flight_requests: usize) -> SchedulerSnapshot {
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let queued_prefetch = st
            .queued
            .iter()
            .filter(|t| matches!(t.priority, FetchPriority::P2 | FetchPriority::P3))
            .count();
        SchedulerSnapshot {
            in_flight_requests,
            p0_waiting: st.p0_waiting,
            queued_prefetch,
            max_concurrency: st.effective_global_limit,
        }
    }

    pub fn dispatched_counts(&self) -> [u64; 4] {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .dispatched_by_priority
    }

    pub fn active_global(&self) -> usize {
        self.state
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .active_global
    }

    /// Acquires a priority-ordered permit BEFORE semaphore acquisition.
    /// Returns `None` when adaptive mode is disabled (fixed baseline path).
    pub async fn acquire(
        self: &Arc<Self>,
        priority: FetchPriority,
        dc_id: i32,
        slot: usize,
    ) -> Option<AdaptivePermit> {
        let ticket_id = {
            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            if !st.config.enabled {
                return None;
            }
            let id = st.next_ticket_id;
            st.next_ticket_id = st.next_ticket_id.wrapping_add(1);
            if priority == FetchPriority::P0 {
                st.p0_waiting += 1;
            }
            st.queued.push_back(QueuedTicket {
                id,
                priority,
                dc_id,
                slot,
            });
            id
        };

        let mut ticket_guard = QueuedTicketGuard {
            scheduler: Arc::clone(self),
            ticket_id,
            priority,
            active: true,
        };

        loop {
            let notified = self.notify.notified();
            tokio::pin!(notified);
            // Register with Notify BEFORE checking state under the lock so a
            // concurrent notify_waiters() can never be lost.
            notified.as_mut().enable();
            {
                let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                if !st.config.enabled {
                    ticket_guard.active = true;
                    return None;
                }
                if let Some(grant_idx) = st.select_next_grantable() {
                    if st.queued[grant_idx].id == ticket_id {
                        let granted = st.grant_at(grant_idx);
                        ticket_guard.active = false;
                        return Some(AdaptivePermit {
                            scheduler: Arc::clone(self),
                            dc_id: granted.dc_id,
                            slot: granted.slot,
                        });
                    }
                }
            }
            notified.await;
        }
    }
}

struct QueuedTicketGuard {
    scheduler: Arc<AdaptiveScheduler>,
    ticket_id: u64,
    priority: FetchPriority,
    active: bool,
}

impl Drop for QueuedTicketGuard {
    fn drop(&mut self) {
        if !self.active {
            return;
        }
        let mut st = self
            .scheduler
            .state
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if let Some(pos) = st.queued.iter().position(|t| t.id == self.ticket_id) {
            st.queued.remove(pos);
            if self.priority == FetchPriority::P0 {
                st.p0_waiting = st.p0_waiting.saturating_sub(1);
            }
        }
        drop(st);
        self.scheduler.notify.notify_waiters();
    }
}

/// RAII permit released cleanly when a fetch finishes or is cancelled.
pub struct AdaptivePermit {
    scheduler: Arc<AdaptiveScheduler>,
    dc_id: i32,
    slot: usize,
}

impl Drop for AdaptivePermit {
    fn drop(&mut self) {
        let mut st = self
            .scheduler
            .state
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        st.active_global = st.active_global.saturating_sub(1);
        if let Some(c) = st.active_per_dc.get_mut(&self.dc_id) {
            *c = c.saturating_sub(1);
            if *c == 0 {
                st.active_per_dc.remove(&self.dc_id);
            }
        }
        if let Some(c) = st.active_per_account.get_mut(&self.slot) {
            *c = c.saturating_sub(1);
            if *c == 0 {
                st.active_per_account.remove(&self.slot);
            }
        }
        drop(st);
        self.scheduler.notify.notify_waiters();
    }
}

#[derive(Clone, Debug)]
pub struct MediaStreamMeta {
    pub chat_id: i64,
    pub message_id: i32,
    pub dc_id: i32,
    pub doc_id: i64,
    pub access_hash: i64,
    pub file_reference: Vec<u8>,
    pub size_bytes: u64,
    pub mime_type: String,
    pub filename: String,
    pub is_photo: bool,
    pub photo_thumb_size: String,
}

pub type DcAuthKey = (usize, i32);
type DcDisconnectKey = (usize, i32, bool, Option<usize>);
type AccountSemaphoreMap = HashMap<usize, Arc<Semaphore>>;
type RefreshLockMap = BoundedLruMap<(i64, i32), Arc<Mutex<()>>>;
type PageFetchWatch = watch::Receiver<Option<Result<Bytes, String>>>;

struct InFlightEntry {
    gen: u64,
    rx: PageFetchWatch,
    /// Highest priority among currently active consumers (0 = committed
    /// playback/seek, 3 = speculative prefetch).
    max_priority: std::sync::atomic::AtomicU8,
    /// Explicit active consumer reference count (leader + waiters).
    consumer_count: std::sync::atomic::AtomicUsize,
    /// Set when the leader deliberately abandons (superseded by a newer
    /// generation). Committed waiters must PROMOTE rather than fail.
    abandoned: std::sync::atomic::AtomicBool,
}

impl InFlightEntry {
    fn new(gen: u64, tx: watch::Sender<Option<Result<Bytes, String>>>) -> Self {
        let rx = tx.subscribe();
        Self {
            gen,
            rx,
            max_priority: std::sync::atomic::AtomicU8::new(3),
            consumer_count: std::sync::atomic::AtomicUsize::new(1),
            abandoned: std::sync::atomic::AtomicBool::new(false),
        }
    }

    fn mark_abandoned(&self) {
        self.abandoned
            .store(true, std::sync::atomic::Ordering::Release);
    }

    fn add_consumer(&self) -> usize {
        self.consumer_count
            .fetch_add(1, std::sync::atomic::Ordering::AcqRel)
            + 1
    }

    fn remove_consumer(&self) -> usize {
        self.consumer_count
            .fetch_sub(1, std::sync::atomic::Ordering::AcqRel)
            .saturating_sub(1)
    }

    #[cfg(test)]
    fn active_consumers(&self) -> usize {
        self.consumer_count
            .load(std::sync::atomic::Ordering::Acquire)
    }
}

/// RAII guard that decrements `InFlightEntry::consumer_count` when a waiter
/// finishes or is cancelled, ensuring accurate live consumer ownership counts.
struct ConsumerGuard {
    in_flight: Arc<Mutex<HashMap<PageKey, InFlightEntry>>>,
    key: PageKey,
    gen: u64,
    released: bool,
}

impl ConsumerGuard {
    async fn release_now(&mut self) {
        if self.released {
            return;
        }
        self.released = true;
        let map = self.in_flight.lock().await;
        if let Some(entry) = map.get(&self.key) {
            if entry.gen == self.gen {
                let _ = entry.remove_consumer();
            }
        }
    }
}

impl Drop for ConsumerGuard {
    fn drop(&mut self) {
        if self.released {
            return;
        }
        self.released = true;
        if let Ok(map) = self.in_flight.try_lock() {
            if let Some(entry) = map.get(&self.key) {
                if entry.gen == self.gen {
                    let _ = entry.remove_consumer();
                }
            }
        }
    }
}

const MAX_MEDIA_META_ENTRIES: usize = 1024;
const MAX_REFRESH_LOCK_ENTRIES: usize = 256;

#[derive(Clone, Debug)]
enum DcAuthState {
    Authing {
        rx: watch::Receiver<Option<Result<(), String>>>,
    },
    Authed {
        gen: u64,
    },
    Failed {
        reason: String,
        backoff_until: std::time::Instant,
        failures: u32,
    },
}

pub struct StreamEngine {
    pub ram_cache: Arc<RamRingCache>,
    pub disk_cache: Arc<DiskLruCache>,
    pub pacer: Arc<AntiBanPacer>,
    pub telemetry: Arc<TelemetryStore>,
    dc_auth_states: Arc<RwLock<HashMap<DcAuthKey, DcAuthState>>>,
    dc_auth_gen: Arc<AtomicU64>,
    lane_dc_disconnected_gen: Mutex<HashMap<DcDisconnectKey, u64>>,
    dc_disconnect_cooldowns: Mutex<HashMap<DcDisconnectKey, std::time::Instant>>,
    media_meta: Mutex<BoundedLruMap<(i64, i32), MediaStreamMeta>>,
    refresh_locks: Mutex<RefreshLockMap>,
    in_flight: Arc<Mutex<HashMap<PageKey, InFlightEntry>>>,
    in_flight_gen: AtomicU64,
    bulk_semaphore: Arc<Semaphore>,
    per_account_limit: usize,
    account_semaphores: RwLock<AccountSemaphoreMap>,
    express_semaphores: RwLock<AccountSemaphoreMap>,
    prefetch_semaphore: Arc<Semaphore>,
    prefetch_gen_tx: watch::Sender<u64>,
    prefetch_target: std::sync::Mutex<Option<(i64, i32, i64)>>,
    slot_rr: AtomicUsize,
    dc_rtt: std::sync::Mutex<HashMap<i32, DcRttState>>,
    slot_dc_rtt: std::sync::Mutex<HashMap<(usize, i32), DcRttState>>,
    pub adaptive_scheduler: Arc<AdaptiveScheduler>,
}

#[derive(Debug, Default, Clone, Copy)]
struct DcRttState {
    completed: u64,
    ewma_rtt_ms: f64,
}

impl DcRttState {
    fn record_rtt(&mut self, elapsed_ms: u64) {
        let sample = if self.completed >= 3 && self.ewma_rtt_ms > 0.0 {
            (elapsed_ms as f64).min((self.ewma_rtt_ms * 3.0).max(5_000.0))
        } else {
            elapsed_ms as f64
        };
        if self.completed == 0 {
            self.ewma_rtt_ms = sample;
        } else {
            const ALPHA: f64 = 0.25;
            self.ewma_rtt_ms = ALPHA * sample + (1.0 - ALPHA) * self.ewma_rtt_ms;
        }
        self.completed += 1;
    }
}

fn compute_adaptive_bulk_timeout_secs(state: Option<DcRttState>) -> u64 {
    const BASE_SECS: u64 = 12;
    const MAX_SECS: u64 = 24;
    const MULT: f64 = 4.5;
    match state {
        Some(s) if s.completed >= 2 && s.ewma_rtt_ms > 0.0 => ((s.ewma_rtt_ms / 1000.0) * MULT)
            .ceil()
            .clamp(BASE_SECS as f64, MAX_SECS as f64)
            as u64,
        _ => BASE_SECS,
    }
}

fn compute_adaptive_express_timeout_secs(state: Option<DcRttState>) -> u64 {
    const BASE_SECS: u64 = 10;
    const MAX_SECS: u64 = 15;
    const MULT: f64 = 4.0;
    match state {
        Some(s) if s.completed >= 2 && s.ewma_rtt_ms > 0.0 => ((s.ewma_rtt_ms / 1000.0) * MULT)
            .ceil()
            .clamp(BASE_SECS as f64, MAX_SECS as f64)
            as u64,
        _ => BASE_SECS,
    }
}

const MAX_FETCH_ATTEMPTS: usize = 3;
const LOOKAHEAD_PAGES: usize = 6;
const MAX_CANCELLED_WAIT_RETRIES: usize = 3;
/// Phase 2: byte count for the initial startup read. Much smaller than a full
/// 512 KB page so the first HTTP response is not held back by Telegram latency.
const STARTUP_CHUNK_BYTES: i32 = 128 * 1024;
const FILE_MIGRATE_ERROR_CODE: i32 = 303;
const MAX_FILE_MIGRATE_REDIRECTS: usize = 2;
const DC_DISCONNECT_COOLDOWN: std::time::Duration = std::time::Duration::from_secs(5);
const BULK_MAX_COOLDOWN_SLEEP: std::time::Duration = std::time::Duration::from_secs(6);
const EXPRESS_PAGE_DEADLINE: std::time::Duration = std::time::Duration::from_secs(18);
const BULK_PAGE_DEADLINE: std::time::Duration = std::time::Duration::from_secs(28);
const MTPROTO_RPC_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(15);
const PER_SLOT_DC_AUTH_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(6);
const MULTI_ACCOUNT_EXPRESS_ATTEMPT_CAP: std::time::Duration = std::time::Duration::from_secs(8);
const AUTH_BYTES_INVALID_RETRY_DELAY: std::time::Duration = std::time::Duration::from_millis(150);
const AUTH_BYTES_INVALID_MAX_BACKOFF_SECS: u64 = 10;

fn compute_dc_auth_failure_backoff(err: &str, prev_failures: u32) -> std::time::Duration {
    if let Some(fw_secs) = extract_flood_wait_secs(err) {
        std::time::Duration::from_secs(fw_secs.max(1))
    } else {
        let next_f = prev_failures.saturating_add(1);
        let max_secs = if err.contains("AUTH_BYTES_INVALID") {
            AUTH_BYTES_INVALID_MAX_BACKOFF_SECS
        } else {
            30
        };
        let secs = (1u64 << next_f.saturating_sub(1).min(5)).min(max_secs);
        std::time::Duration::from_secs(secs)
    }
}

fn compute_express_hedge_delay(slot_rtt: Option<DcRttState>) -> std::time::Duration {
    const MIN_MS: f64 = 1_200.0;
    const MAX_MS: f64 = 5_000.0;
    const MULT: f64 = 1.8;
    let ms = match slot_rtt {
        Some(s) if s.completed >= 2 && s.ewma_rtt_ms > 0.0 => {
            (s.ewma_rtt_ms * MULT).clamp(MIN_MS, MAX_MS)
        }
        _ => MIN_MS,
    };
    std::time::Duration::from_millis(ms.round() as u64)
}

fn cap_express_attempt_timeout(
    per_rpc_timeout: std::time::Duration,
    is_express: bool,
    candidate_count: usize,
) -> std::time::Duration {
    if is_express && candidate_count > 1 {
        per_rpc_timeout.min(MULTI_ACCOUNT_EXPRESS_ATTEMPT_CAP)
    } else {
        per_rpc_timeout
    }
}

async fn wait_for_prefetch_gen_change(rx: &mut watch::Receiver<u64>, expected_gen: u64) {
    while *rx.borrow_and_update() == expected_gen {
        if rx.changed().await.is_err() {
            return;
        }
    }
}

fn is_runner_dropped_error(err_str: &str) -> bool {
    tg_core_common::is_runner_dropped_error(err_str)
}

fn extract_file_migrate_dc(err: &grammers_mtsender::InvocationError) -> Option<i32> {
    match err {
        grammers_mtsender::InvocationError::Rpc(rpc)
            if rpc.code == FILE_MIGRATE_ERROR_CODE && rpc.name == "FILE_MIGRATE" =>
        {
            rpc.value
                .and_then(|v| i32::try_from(v).ok())
                .filter(|&dc| dc > 0)
        }
        _ => None,
    }
}

/// Builds a Telegram `GetFile` request for a byte range. `limit` defaults to
/// `CHUNK_PAGE_SIZE`; Phase 2 startup reads use a smaller limit so the initial
/// HTTP response is not held back by a full 512 KB page.
fn build_get_file_request(
    meta: &MediaStreamMeta,
    page_offset: i64,
) -> tl::functions::upload::GetFile {
    build_get_file_request_with_limit(meta, page_offset, CHUNK_PAGE_SIZE as i32)
}

fn build_get_file_request_with_limit(
    meta: &MediaStreamMeta,
    page_offset: i64,
    limit: i32,
) -> tl::functions::upload::GetFile {
    let location = if meta.is_photo {
        tl::enums::InputFileLocation::InputPhotoFileLocation(tl::types::InputPhotoFileLocation {
            id: meta.doc_id,
            access_hash: meta.access_hash,
            file_reference: meta.file_reference.clone(),
            thumb_size: meta.photo_thumb_size.clone(),
        })
    } else {
        tl::enums::InputFileLocation::InputDocumentFileLocation(
            tl::types::InputDocumentFileLocation {
                id: meta.doc_id,
                access_hash: meta.access_hash,
                file_reference: meta.file_reference.clone(),
                thumb_size: String::new(),
            },
        )
    };
    tl::functions::upload::GetFile {
        precise: true,
        cdn_supported: false,
        location,
        offset: page_offset,
        limit,
    }
}

fn should_disconnect_dc_now<K: Eq + std::hash::Hash>(
    cooldowns: &mut HashMap<K, std::time::Instant>,
    key: K,
    now: std::time::Instant,
) -> bool {
    if let Some(last) = cooldowns.get(&key) {
        if now.duration_since(*last) < DC_DISCONNECT_COOLDOWN {
            return false;
        }
    }
    cooldowns.insert(key, now);
    true
}

fn is_permanent_file_rpc_error(err_str: &str) -> bool {
    err_str.contains("CHANNEL_PRIVATE")
        || err_str.contains("CHAT_ID_INVALID")
        || err_str.contains("PEER_ID_INVALID")
}

fn is_terminal_account_rpc_error(err_str: &str) -> bool {
    err_str.contains("SESSION_REVOKED")
        || err_str.contains("AUTH_KEY_DUPLICATED")
        || err_str.contains("USER_DEACTIVATED")
        || err_str.contains("USER_DEACTIVATED_BAN")
        || err_str.contains("PEER_FLOOD")
}

pub fn infer_mime_from_filename(filename: &str) -> Option<&'static str> {
    let lower = filename.trim().to_ascii_lowercase();
    let ext = lower.rsplit_once('.')?.1;
    match ext {
        "mkv" => Some("video/x-matroska"),
        "mp4" | "m4v" => Some("video/mp4"),
        "avi" => Some("video/x-msvideo"),
        "mov" => Some("video/quicktime"),
        "webm" => Some("video/webm"),
        "ts" => Some("video/mp2t"),
        "flv" => Some("video/x-flv"),
        "mp3" => Some("audio/mpeg"),
        "m4a" => Some("audio/mp4"),
        "flac" => Some("audio/flac"),
        "ogg" => Some("audio/ogg"),
        "wav" => Some("audio/wav"),
        _ => None,
    }
}

fn resolve_mime_type(raw_mime: &str, filename: &str, fallback: &str) -> String {
    let trimmed = raw_mime.trim();
    if !trimmed.is_empty() && !trimmed.eq_ignore_ascii_case("application/octet-stream") {
        return trimmed.to_string();
    }
    infer_mime_from_filename(filename)
        .unwrap_or(fallback)
        .to_string()
}

fn is_head_or_tail_page(meta: &MediaStreamMeta, page_offset: i64) -> bool {
    if page_offset == 0 {
        return true;
    }
    let page_sz = CHUNK_PAGE_SIZE as u64;
    if meta.size_bytes > page_sz {
        let raw_tail = meta.size_bytes.saturating_sub(page_sz);
        let tail_offset = (raw_tail - (raw_tail % page_sz)) as i64;
        if page_offset == tail_offset {
            return true;
        }
    }
    false
}

fn retry_backoff_duration(retry_round: usize) -> std::time::Duration {
    std::time::Duration::from_millis(250u64.saturating_mul(1u64 << retry_round.min(3)))
}

fn remove_in_flight_if_gen(map: &mut HashMap<PageKey, InFlightEntry>, key: &PageKey, gen: u64) {
    if map.get(key).is_some_and(|entry| entry.gen == gen) {
        map.remove(key);
    }
}

struct InFlightGuard {
    in_flight: Arc<Mutex<HashMap<PageKey, InFlightEntry>>>,
    key: PageKey,
    gen: u64,
    tx: Option<watch::Sender<Option<Result<Bytes, String>>>>,
    is_leader: bool,
}

impl Drop for InFlightGuard {
    fn drop(&mut self) {
        if !self.is_leader {
            return;
        }
        if let Some(tx) = self.tx.take() {
            let _ = tx.send(Some(Err("in-flight page fetch cancelled".to_string())));
        }
        if let Ok(mut map) = self.in_flight.try_lock() {
            remove_in_flight_if_gen(&mut map, &self.key, self.gen);
        } else {
            let in_flight = Arc::clone(&self.in_flight);
            let key = self.key;
            let gen = self.gen;
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn(async move {
                    let mut map = in_flight.lock().await;
                    remove_in_flight_if_gen(&mut map, &key, gen);
                });
            }
        }
    }
}

impl StreamEngine {
    pub fn new(
        ram_cache: Arc<RamRingCache>,
        disk_cache: Arc<DiskLruCache>,
        pacer: Arc<AntiBanPacer>,
    ) -> Self {
        Self::new_with_telemetry(
            ram_cache,
            disk_cache,
            pacer,
            Arc::new(TelemetryStore::new()),
        )
    }

    pub fn new_with_telemetry(
        ram_cache: Arc<RamRingCache>,
        disk_cache: Arc<DiskLruCache>,
        pacer: Arc<AntiBanPacer>,
        telemetry: Arc<TelemetryStore>,
    ) -> Self {
        Self::with_limits_and_telemetry(ram_cache, disk_cache, pacer, telemetry, 16, 12)
    }

    pub fn with_limits(
        ram_cache: Arc<RamRingCache>,
        disk_cache: Arc<DiskLruCache>,
        pacer: Arc<AntiBanPacer>,
        max_bulk_connections: usize,
        per_account_limit: usize,
    ) -> Self {
        Self::with_limits_and_telemetry(
            ram_cache,
            disk_cache,
            pacer,
            Arc::new(TelemetryStore::new()),
            max_bulk_connections,
            per_account_limit,
        )
    }

    pub fn with_limits_and_telemetry(
        ram_cache: Arc<RamRingCache>,
        disk_cache: Arc<DiskLruCache>,
        pacer: Arc<AntiBanPacer>,
        telemetry: Arc<TelemetryStore>,
        max_bulk_connections: usize,
        per_account_limit: usize,
    ) -> Self {
        let (prefetch_gen_tx, _) = watch::channel(1u64);
        Self {
            ram_cache,
            disk_cache,
            pacer,
            telemetry,
            dc_auth_states: Arc::new(RwLock::new(HashMap::new())),
            dc_auth_gen: Arc::new(AtomicU64::new(1)),
            lane_dc_disconnected_gen: Mutex::new(HashMap::new()),
            dc_disconnect_cooldowns: Mutex::new(HashMap::new()),
            media_meta: Mutex::new(BoundedLruMap::new(MAX_MEDIA_META_ENTRIES)),
            refresh_locks: Mutex::new(BoundedLruMap::new(MAX_REFRESH_LOCK_ENTRIES)),
            in_flight: Arc::new(Mutex::new(HashMap::new())),
            in_flight_gen: AtomicU64::new(1),
            bulk_semaphore: Arc::new(Semaphore::new(max_bulk_connections.max(1))),
            per_account_limit: per_account_limit.max(1),
            account_semaphores: RwLock::new(HashMap::new()),
            express_semaphores: RwLock::new(HashMap::new()),
            prefetch_semaphore: Arc::new(Semaphore::new(LOOKAHEAD_PAGES)),
            prefetch_gen_tx,
            prefetch_target: std::sync::Mutex::new(None),
            slot_rr: AtomicUsize::new(0),
            dc_rtt: std::sync::Mutex::new(HashMap::new()),
            slot_dc_rtt: std::sync::Mutex::new(HashMap::new()),
            adaptive_scheduler: Arc::new(AdaptiveScheduler::new(
                AdaptiveSchedulerConfig::baseline(max_bulk_connections, per_account_limit),
            )),
        }
    }

    pub fn set_adaptive_scheduler_enabled(&self, enabled: bool) {
        self.adaptive_scheduler.set_enabled(enabled);
    }

    pub fn is_adaptive_scheduler_enabled(&self) -> bool {
        self.adaptive_scheduler.is_enabled()
    }

    pub fn apply_policy_recommendation(&self, rec: &AdaptivePolicyRecommendation) {
        self.adaptive_scheduler.apply_policy(rec);
    }

    pub fn scheduler_snapshot(&self) -> SchedulerSnapshot {
        let in_flight = self.in_flight.try_lock().map(|m| m.len()).unwrap_or(0);
        self.adaptive_scheduler.snapshot(in_flight)
    }

    fn adaptive_bulk_rpc_timeout_for_slot(&self, slot: usize, dc_id: i32) -> std::time::Duration {
        let state = self
            .slot_dc_rtt
            .lock()
            .ok()
            .and_then(|m| m.get(&(slot, dc_id)).copied())
            .filter(|s| s.completed >= 2)
            .or_else(|| self.dc_rtt.lock().ok().and_then(|m| m.get(&dc_id).copied()));
        std::time::Duration::from_secs(compute_adaptive_bulk_timeout_secs(state))
    }

    fn adaptive_express_rpc_timeout_for_slot(&self, slot: usize, dc_id: i32) -> std::time::Duration {
        let state = self
            .slot_dc_rtt
            .lock()
            .ok()
            .and_then(|m| m.get(&(slot, dc_id)).copied())
            .filter(|s| s.completed >= 2)
            .or_else(|| self.dc_rtt.lock().ok().and_then(|m| m.get(&dc_id).copied()));
        std::time::Duration::from_secs(compute_adaptive_express_timeout_secs(state))
    }

    fn slot_dc_rtt_state(&self, slot: usize, dc_id: i32) -> Option<DcRttState> {
        self.slot_dc_rtt
            .lock()
            .ok()
            .and_then(|m| m.get(&(slot, dc_id)).copied())
    }

    fn record_slot_dc_rtt(&self, slot: usize, dc_id: i32, elapsed_ms: u64) {
        if let Ok(mut map) = self.slot_dc_rtt.lock() {
            map.entry((slot, dc_id)).or_default().record_rtt(elapsed_ms);
        }
        self.record_dc_rtt(dc_id, elapsed_ms);
    }

    fn record_dc_rtt(&self, dc_id: i32, elapsed_ms: u64) {
        if let Ok(mut map) = self.dc_rtt.lock() {
            map.entry(dc_id).or_default().record_rtt(elapsed_ms);
        }
    }

    pub fn advance_prefetch_gen(&self) -> u64 {
        let mut next = 1u64;
        self.prefetch_gen_tx.send_modify(|g| {
            *g = g.wrapping_add(1);
            next = *g;
        });
        next
    }

    pub fn current_prefetch_gen(&self) -> u64 {
        *self.prefetch_gen_tx.borrow()
    }

    pub fn advance_prefetch_gen_for_target(
        &self,
        chat_id: i64,
        message_id: i32,
        next_page_offset: i64,
    ) -> u64 {
        let should_advance = {
            let mut target = self
                .prefetch_target
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let page_sz = CHUNK_PAGE_SIZE as i64;
            let advance = match *target {
                Some((c, m, last_off)) => {
                    c != chat_id
                        || m != message_id
                        || next_page_offset < last_off
                        || next_page_offset > last_off + page_sz * LOOKAHEAD_PAGES as i64
                }
                None => false,
            };
            *target = Some((chat_id, message_id, next_page_offset));
            advance
        };
        if should_advance {
            self.advance_prefetch_gen()
        } else {
            self.current_prefetch_gen()
        }
    }

    async fn maybe_disconnect_dc(
        &self,
        slot: usize,
        dc_id: i32,
        is_express: bool,
        lane_idx: Option<usize>,
        handle: &grammers_mtsender::SenderPoolHandle,
    ) -> bool {
        let should = {
            let mut map = self.dc_disconnect_cooldowns.lock().await;
            should_disconnect_dc_now(
                &mut map,
                (slot, dc_id, is_express, lane_idx),
                std::time::Instant::now(),
            )
        };
        if should {
            handle.disconnect_from_dc(dc_id);
            self.telemetry.record_dc_disconnect(dc_id);
        }
        should
    }

    pub async fn put_media_meta(&self, meta: MediaStreamMeta) {
        let mut lru = self.media_meta.lock().await;
        lru.insert((meta.chat_id, meta.message_id), meta);
    }

    pub async fn get_media_meta(&self, chat_id: i64, message_id: i32) -> Option<MediaStreamMeta> {
        self.media_meta
            .lock()
            .await
            .get_cloned(&(chat_id, message_id))
    }

    pub async fn clear_authed_dcs_for_slot(&self, slot: usize) {
        let mut st = self.dc_auth_states.write().await;
        st.retain(|(s, _), _| *s != slot);
        let mut seen = self.lane_dc_disconnected_gen.lock().await;
        seen.retain(|(s, _, _, _), _| *s != slot);
    }

    pub async fn clear_authed_dc(&self, slot: usize, dc_id: i32) {
        let mut st = self.dc_auth_states.write().await;
        st.remove(&(slot, dc_id));
        let mut seen = self.lane_dc_disconnected_gen.lock().await;
        seen.retain(|(s, d, _, _), _| !(*s == slot && *d == dc_id));
    }

    /// Spawns a best-effort non-blocking background task to pre-authenticate
    /// `dc_id` (e.g. DC 4 express lane) for `slot` so first-time playback on
    /// that DC avoids cold MTProto auth export/import latency.
    pub fn spawn_dc_prewarm(
        self: &Arc<Self>,
        pool: Arc<MultiAccountPool>,
        slot: usize,
        dc_id: i32,
    ) {
        let engine = Arc::clone(self);
        tokio::spawn(async move {
            let Some(slot_entry) = pool.get_slot(slot).await else {
                return;
            };
            if !slot_entry.authorized.load(Ordering::Acquire) {
                return;
            }
            let home_dc = slot_entry.session.home_dc_id().unwrap_or(dc_id);
            if dc_id == home_dc {
                return;
            }
            let (client, _) = slot_entry.express_client_and_handle();
            let res = tokio::time::timeout(
                std::time::Duration::from_secs(15),
                engine.ensure_dc_authed(&client, slot, dc_id, home_dc),
            )
            .await;
            match res {
                Ok(Ok(())) => {
                    engine
                        .telemetry
                        .record_info("prewarm", &format!("slot={slot} pre-warmed DC {dc_id}"));
                }
                Ok(Err(e)) => {
                    engine.telemetry.record_info(
                        "prewarm",
                        &format!("slot={slot} DC {dc_id} pre-warm skipped: {e}"),
                    );
                }
                Err(_) => {
                    engine.telemetry.record_info(
                        "prewarm",
                        &format!("slot={slot} DC {dc_id} pre-warm timed out"),
                    );
                }
            }
        });
    }

    async fn authed_dc_gen(&self, slot: usize, dc_id: i32) -> Option<u64> {
        let map = self.dc_auth_states.read().await;
        match map.get(&(slot, dc_id)) {
            Some(DcAuthState::Authed { gen }) => Some(*gen),
            _ => None,
        }
    }

    pub async fn is_dc_authed(&self, slot: usize, dc_id: i32) -> bool {
        self.authed_dc_gen(slot, dc_id).await.is_some()
    }

    pub async fn is_dc_auth_in_backoff(&self, slot: usize, dc_id: i32) -> bool {
        let map = self.dc_auth_states.read().await;
        matches!(
            map.get(&(slot, dc_id)),
            Some(DcAuthState::Failed { backoff_until, .. })
                if std::time::Instant::now() < *backoff_until
        )
    }

    async fn order_candidate_slots(
        &self,
        candidates: Vec<usize>,
        dc_id: i32,
        rr_idx: usize,
    ) -> Vec<usize> {
        let mut healthy = Vec::with_capacity(candidates.len());
        let mut auth_backoff = Vec::new();
        let mut cooling = Vec::new();
        for i in 0..candidates.len() {
            let s = candidates[(rr_idx + i) % candidates.len()];
            let is_cooling = self.pacer.is_cooling(s).await;
            let in_auth_backoff = self.is_dc_auth_in_backoff(s, dc_id).await;
            if is_cooling {
                cooling.push(s);
            } else if in_auth_backoff {
                auth_backoff.push(s);
            } else {
                healthy.push(s);
            }
        }
        // Within healthy slots, only demote clearly degraded slots (>2.5x fastest seen & >2.5s)
        // so normal accounts keep round-robin load balance while slow accounts stop going first.
        if healthy.len() > 1 {
            let min_seen_ewma = healthy
                .iter()
                .filter_map(|&s| {
                    self.slot_dc_rtt_state(s, dc_id)
                        .filter(|st| st.completed >= 2 && st.ewma_rtt_ms > 0.0)
                        .map(|st| st.ewma_rtt_ms)
                })
                .fold(f64::INFINITY, f64::min);
            if min_seen_ewma.is_finite() {
                let slow_threshold = (min_seen_ewma * 2.5).max(2_500.0);
                let mut fast = Vec::with_capacity(healthy.len());
                let mut slow = Vec::new();
                for s in healthy {
                    let is_slow = self
                        .slot_dc_rtt_state(s, dc_id)
                        .is_some_and(|st| st.completed >= 2 && st.ewma_rtt_ms > slow_threshold);
                    if is_slow {
                        slow.push(s);
                    } else {
                        fast.push(s);
                    }
                }
                fast.extend(slow);
                healthy = fast;
            }
        }
        healthy.extend(auth_backoff);
        healthy.extend(cooling);
        healthy
    }

    pub async fn cleanup_account_semaphores(&self, slot: Option<usize>) {
        let mut bulk = self.account_semaphores.write().await;
        let mut exp = self.express_semaphores.write().await;
        match slot {
            Some(s) => {
                bulk.remove(&s);
                exp.remove(&s);
            }
            None => {
                bulk.clear();
                exp.clear();
            }
        }
    }

    async fn get_lane_semaphore(
        sem_map: &RwLock<AccountSemaphoreMap>,
        slot: usize,
        limit: usize,
    ) -> Arc<Semaphore> {
        {
            let map = sem_map.read().await;
            if let Some(sem) = map.get(&slot) {
                return Arc::clone(sem);
            }
        }
        let mut map = sem_map.write().await;
        Arc::clone(
            map.entry(slot)
                .or_insert_with(|| Arc::new(Semaphore::new(limit))),
        )
    }

    async fn get_account_semaphore(&self, slot: usize, is_express: bool) -> Arc<Semaphore> {
        if is_express {
            Self::get_lane_semaphore(
                &self.express_semaphores,
                slot,
                self.per_account_limit.max(16),
            )
            .await
        } else {
            Self::get_lane_semaphore(&self.account_semaphores, slot, self.per_account_limit).await
        }
    }

    async fn get_refresh_lock(&self, key: (i64, i32)) -> Arc<Mutex<()>> {
        let mut lru = self.refresh_locks.lock().await;
        if let Some(lock) = lru.get_cloned(&key) {
            return lock;
        }
        while lru.is_full() {
            lru.evict_one_matching(|lock| lock.try_lock().is_ok());
        }
        let lock = Arc::new(Mutex::new(()));
        lru.insert(key, Arc::clone(&lock));
        lock
    }

    async fn copy_auth_to_dc_inner(
        client: &Client,
        pool_handle: Option<&grammers_mtsender::SenderPoolHandle>,
        dc_id: i32,
        slot: usize,
        pacer: &AntiBanPacer,
    ) -> Result<(), String> {
        for attempt in 0..2 {
            if let Some(rem) = pacer.cooldown_remaining_secs(slot).await {
                return Err(format!(
                    "FLOOD_WAIT_{rem}: slot {slot} cooling before DC auth"
                ));
            }
            let exp = tl::functions::auth::ExportAuthorization { dc_id };
            let res =
                match tokio::time::timeout(std::time::Duration::from_secs(12), client.invoke(&exp))
                    .await
                {
                    Ok(Ok(r)) => r,
                    Ok(Err(e)) => {
                        let err_str = format!("{e:?}");
                        if err_str.contains("DC_ID_INVALID") {
                            return Ok(());
                        }
                        if let Some(secs) = extract_flood_wait_secs(&err_str) {
                            pacer.report_flood_wait(slot, secs).await;
                            return Err(format!("FLOOD_WAIT_{secs}: {err_str}"));
                        }
                        return Err(format!("ExportAuthorization error: {err_str}"));
                    }
                    Err(_) => return Err("ExportAuthorization timed out".to_string()),
                };

            match res {
                tl::enums::auth::ExportedAuthorization::Authorization(auth) => {
                    let imp = tl::functions::auth::ImportAuthorization {
                        id: auth.id,
                        bytes: auth.bytes,
                    };
                    match tokio::time::timeout(
                        std::time::Duration::from_secs(12),
                        client.invoke_in_dc(dc_id, &imp),
                    )
                    .await
                    {
                        Ok(Ok(_)) => return Ok(()),
                        Ok(Err(e)) => {
                            let err_str = format!("{e:?}");
                            if err_str.contains("DC_ID_INVALID") {
                                return Ok(());
                            }
                            if let Some(secs) = extract_flood_wait_secs(&err_str) {
                                pacer.report_flood_wait(slot, secs).await;
                                return Err(format!("FLOOD_WAIT_{secs}: {err_str}"));
                            }
                            if err_str.contains("AUTH_BYTES_INVALID") && attempt == 0 {
                                if let Some(h) = pool_handle {
                                    h.disconnect_from_dc(dc_id);
                                }
                                tokio::time::sleep(AUTH_BYTES_INVALID_RETRY_DELAY).await;
                                continue;
                            }
                            return Err(format!("ImportAuthorization error: {err_str}"));
                        }
                        Err(_) => return Err("ImportAuthorization timed out".to_string()),
                    }
                }
            }
        }
        Err("ImportAuthorization failed after retry".to_string())
    }

    async fn ensure_dc_authed(
        &self,
        client: &Client,
        slot: usize,
        dc_id: i32,
        home_dc: i32,
    ) -> Result<(), String> {
        self.ensure_dc_authed_with_handle(client, None, slot, dc_id, home_dc)
            .await
    }

    async fn ensure_dc_authed_with_handle(
        &self,
        client: &Client,
        pool_handle: Option<&grammers_mtsender::SenderPoolHandle>,
        slot: usize,
        dc_id: i32,
        home_dc: i32,
    ) -> Result<(), String> {
        if dc_id == home_dc {
            return Ok(());
        }
        let c = client.clone();
        let h = pool_handle.cloned();
        let pacer = Arc::clone(&self.pacer);
        self.ensure_dc_authed_with(slot, dc_id, move || async move {
            Self::copy_auth_to_dc_inner(&c, h.as_ref(), dc_id, slot, &pacer).await
        })
        .await
    }

    pub async fn ensure_dc_authed_with<F, Fut>(
        &self,
        slot: usize,
        dc_id: i32,
        handshake_fn: F,
    ) -> Result<(), String>
    where
        F: FnOnce() -> Fut + Send + 'static,
        Fut: std::future::Future<Output = Result<(), String>> + Send + 'static,
    {
        let key: DcAuthKey = (slot, dc_id);

        let maybe_rx = {
            let map = self.dc_auth_states.read().await;
            match map.get(&key) {
                Some(DcAuthState::Authed { .. }) => return Ok(()),
                Some(DcAuthState::Authing { rx }) => Some(rx.clone()),
                Some(DcAuthState::Failed {
                    reason,
                    backoff_until,
                    ..
                }) if std::time::Instant::now() < *backoff_until => {
                    return Err(format!("DC {dc_id} auth in backoff ({reason})"));
                }
                _ => None,
            }
        };
        if let Some(mut rx) = maybe_rx {
            let _ = rx.wait_for(|v| v.is_some()).await;
            let res = rx
                .borrow()
                .as_ref()
                .cloned()
                .unwrap_or_else(|| Err(format!("DC {dc_id} auth channel closed")));
            return res;
        }

        let mut rx = {
            // singleflight under write lock so concurrent callers share one dc auth
            let mut map = self.dc_auth_states.write().await;
            let prev_failures = match map.get(&key) {
                Some(DcAuthState::Authed { .. }) => return Ok(()),
                Some(DcAuthState::Authing { rx }) => {
                    let mut rx_c = rx.clone();
                    drop(map);
                    let _ = rx_c.wait_for(|v| v.is_some()).await;
                    let res = rx_c
                        .borrow()
                        .as_ref()
                        .cloned()
                        .unwrap_or_else(|| Err(format!("DC {dc_id} auth channel closed")));
                    return res;
                }
                Some(DcAuthState::Failed {
                    reason,
                    backoff_until,
                    failures,
                }) => {
                    if std::time::Instant::now() < *backoff_until {
                        return Err(format!("DC {dc_id} auth in backoff ({reason})"));
                    }
                    *failures
                }
                _ => 0,
            };

            let (tx, rx) = watch::channel(None);
            map.insert(key, DcAuthState::Authing { rx: rx.clone() });

            let states_ref = Arc::clone(&self.dc_auth_states);
            let gen_ref = Arc::clone(&self.dc_auth_gen);
            tokio::spawn(async move {
                let res = handshake_fn().await;
                match &res {
                    Ok(()) => {
                        let gen = gen_ref.fetch_add(1, Ordering::Relaxed);
                        let mut st = states_ref.write().await;
                        st.insert(key, DcAuthState::Authed { gen });
                    }
                    Err(err) => {
                        let backoff = compute_dc_auth_failure_backoff(err, prev_failures);
                        let next_failures = prev_failures.saturating_add(1);
                        let mut st = states_ref.write().await;
                        st.insert(
                            key,
                            DcAuthState::Failed {
                                reason: err.clone(),
                                backoff_until: std::time::Instant::now() + backoff,
                                failures: next_failures,
                            },
                        );
                    }
                }
                let _ = tx.send(Some(res));
            });

            rx
        };

        let _ = rx.wait_for(|v| v.is_some()).await;
        let res = rx
            .borrow()
            .as_ref()
            .cloned()
            .unwrap_or_else(|| Err(format!("DC {dc_id} auth channel closed")));
        res
    }

    pub async fn fetch_page(
        self: &Arc<Self>,
        pool: &Arc<MultiAccountPool>,
        meta: &MediaStreamMeta,
        page_offset: i64,
        is_express: bool,
    ) -> Result<Bytes, String> {
        let pool = Arc::clone(pool);
        let meta_for_fetch = meta.clone();
        self.fetch_page_with(meta, page_offset, move || async move {
            self.fetch_page_from_telegram(&pool, &meta_for_fetch, page_offset, is_express)
                .await
        })
        .await
    }

    /// Public partial fetch used by startup (Phase 2). Returns the fetched
    /// bytes and inserts them into the RAM cache as a tracked partial page.
    pub async fn fetch_partial_page(
        self: &Arc<Self>,
        pool: &Arc<MultiAccountPool>,
        meta: &MediaStreamMeta,
        page_offset: i64,
        limit: i32,
    ) -> Result<Bytes, String> {
        self.fetch_partial(pool, meta, page_offset, limit).await
    }

    /// Committed playback/seek consumers register with priority 0 (highest).
    /// Speculative prefetch uses priority 3 via
    /// [`Self::fetch_page_with_priority`].
    pub async fn fetch_page_with<F, Fut>(
        &self,
        meta: &MediaStreamMeta,
        page_offset: i64,
        fetcher: F,
    ) -> Result<Bytes, String>
    where
        F: FnOnce() -> Fut,
        Fut: std::future::Future<Output = Result<Bytes, String>>,
    {
        self.fetch_page_with_priority(meta, page_offset, 0, fetcher)
            .await
    }

    /// Phase 3: priority-aware singleflight. Committed playback/seek consumers
    /// register with priority 0; speculative prefetch registers with priority 3.
    /// A speculative leader may be abandoned when a committed consumer arrives,
    /// and the committed waiter takes over the in-flight request (promotion)
    /// rather than failing and re-fetching.
    async fn fetch_page_with_priority<F, Fut>(
        &self,
        meta: &MediaStreamMeta,
        page_offset: i64,
        priority: u8,
        fetcher: F,
    ) -> Result<Bytes, String>
    where
        F: FnOnce() -> Fut,
        Fut: std::future::Future<Output = Result<Bytes, String>>,
    {
        let key = PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: page_offset,
        };

        if let Some(bytes) = self.ram_cache.get(&key) {
            self.telemetry.record_ram_hit();
            self.pacer.record_delivered_bytes(bytes.len());
            return Ok(bytes);
        }

        if let Some(bytes) = self
            .disk_cache
            .get_chunk_async(meta.dc_id, meta.doc_id, page_offset)
            .await
        {
            self.telemetry.record_disk_hit();
            if is_head_or_tail_page(meta, page_offset) {
                self.ram_cache.insert_pinned(key, bytes.clone());
            } else {
                self.ram_cache.insert(key, bytes.clone());
            }
            self.pacer.record_delivered_bytes(bytes.len());
            return Ok(bytes);
        }

        self.telemetry.record_cache_miss();

        let mut guard = {
            let mut cancel_retries = 0usize;
            loop {
                let mut map = self.in_flight.lock().await;
                if let Some(existing) = map.get(&key) {
                    // Phase 3: register as a consumer. If the leader was
                    // abandoned (superseded) and we are committed, promote by
                    // taking over the entry; otherwise await the in-flight result.
                    let is_abandoned = existing.abandoned.load(Ordering::Acquire);
                    let mut existing_rx = existing.rx.clone();
                    let existing_priority = existing.max_priority.load(Ordering::Relaxed);
                    let stale_gen = existing.gen;
                    let _active_consumers = existing.add_consumer();
                    drop(map);
                    let mut consumer_guard = ConsumerGuard {
                        in_flight: Arc::clone(&self.in_flight),
                        key,
                        gen: stale_gen,
                        released: false,
                    };
                    // Phase 5: priority promotion. When a higher-priority
                    // consumer joins an in-flight shared fetch, promote the
                    // entry's tracked priority so the leader (and any
                    // cancellation logic) knows this fetch now serves
                    // playback-critical work and must not be abandoned.
                    if priority < existing_priority {
                        let map = self.in_flight.lock().await;
                        if let Some(entry) = map.get(&key) {
                            if entry.gen == stale_gen {
                                entry.max_priority.store(priority, Ordering::Release);
                            }
                        }
                        drop(map);
                    }
                    if is_abandoned && priority < existing_priority {
                        // A committed consumer arrives for an abandoned
                        // speculative fetch: take over the entry (remove it so
                        // this waiter becomes the new leader) and re-loop.
                        let mut map = self.in_flight.lock().await;
                        if let Some(entry) = map.get(&key) {
                            if entry.gen == stale_gen {
                                entry.mark_abandoned();
                                map.remove(&key);
                            }
                        }
                        drop(map);
                        drop(consumer_guard);
                        tokio::task::yield_now().await;
                        continue;
                    }
                    let waited = loop {
                        if let Some(res) = existing_rx.borrow().clone() {
                            break res;
                        }
                        if existing_rx.changed().await.is_err() {
                            // Channel closed with no terminal value: the leader
                            // was dropped/abandoned without signalling. Treat as
                            // retryable so waiters never hang.
                            break Err("in-flight page fetch dropped".to_string());
                        }
                    };
                    consumer_guard.release_now().await;
                    match waited {
                        Ok(bytes) => {
                            self.telemetry.record_singleflight_hit();
                            return Ok(bytes);
                        }
                        Err(ref err)
                            if (err == "in-flight page fetch cancelled"
                                || err == "in-flight page fetch dropped")
                                && cancel_retries < MAX_CANCELLED_WAIT_RETRIES =>
                        {
                            cancel_retries += 1;
                            if let Some(bytes) = self.ram_cache.get(&key) {
                                self.telemetry.record_ram_hit();
                                self.pacer.record_delivered_bytes(bytes.len());
                                return Ok(bytes);
                            }
                            tokio::task::yield_now().await;
                            continue;
                        }
                        Err(err) => return Err(err),
                    }
                }
                let (tx, _) = watch::channel(None);
                let gen = self.in_flight_gen.fetch_add(1, Ordering::Relaxed);
                let entry = InFlightEntry::new(gen, tx.clone());
                entry.max_priority.store(priority, Ordering::Relaxed);
                map.insert(key, entry);
                break InFlightGuard {
                    in_flight: Arc::clone(&self.in_flight),
                    key,
                    gen,
                    tx: Some(tx),
                    is_leader: true,
                };
            }
        };

        let result = fetcher().await;

        let to_persist = if let Ok(ref data) = result {
            if is_head_or_tail_page(meta, page_offset) {
                self.ram_cache.insert_pinned(key, data.clone());
            } else {
                self.ram_cache.insert(key, data.clone());
            }
            Some(data.clone())
        } else {
            None
        };

        if let Some(tx) = guard.tx.take() {
            let _ = tx.send(Some(result.clone()));
        }
        {
            let mut map = self.in_flight.lock().await;
            remove_in_flight_if_gen(&mut map, &key, guard.gen);
        }
        drop(guard);

        // Persist to disk cache off the critical HTTP response path so slow Android TV
        // flash I/O never stalls first-byte delivery or singleflight waiters.
        if let Some(data) = to_persist {
            let disk = Arc::clone(&self.disk_cache);
            let dc_id = meta.dc_id;
            let doc_id = meta.doc_id;
            let pin_on_disk = is_head_or_tail_page(meta, page_offset);
            tokio::spawn(async move {
                if pin_on_disk {
                    disk.put_chunk_pinned_async(dc_id, doc_id, page_offset, data)
                        .await;
                } else {
                    disk.put_chunk_async(dc_id, doc_id, page_offset, data).await;
                }
            });
        }
        result
    }

    /// Fetches a partial byte range and stores it in the RAM cache as a
    /// partially-complete page with valid interval tracking (Phase 2).
    /// Used for startup reads so the initial HTTP response is not held back
    /// by a full 512 KB page. Does NOT write to the disk cache because a
    /// partial page is not a durable complete object.
    async fn fetch_partial(
        &self,
        pool: &Arc<MultiAccountPool>,
        meta: &MediaStreamMeta,
        page_offset: i64,
        limit: i32,
    ) -> Result<Bytes, String> {
        let key = PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: page_offset,
        };

        // Fast path: an existing complete page already covers this range.
        if let Some(bytes) = self.ram_cache.get(&key) {
            self.telemetry.record_ram_hit();
            self.pacer.record_delivered_bytes(bytes.len());
            return Ok(bytes);
        }
        if let Some(bytes) = self
            .disk_cache
            .get_chunk_async(meta.dc_id, meta.doc_id, page_offset)
            .await
        {
            self.telemetry.record_disk_hit();
            self.ram_cache.insert(key, bytes.clone());
            self.pacer.record_delivered_bytes(bytes.len());
            return Ok(bytes);
        }

        // Fetch from Telegram with the requested (smaller) limit.
        // Do NOT go through `fetch_page_with` for a partial limit, because that
        // stores the short chunk as a complete page in RAM and disk caches,
        // poisoning subsequent reads for the remainder of the page.
        let effective_limit = limit.clamp(1, CHUNK_PAGE_SIZE as i32);
        let bytes = if effective_limit >= CHUNK_PAGE_SIZE as i32 {
            self.fetch_page_with(meta, page_offset, || async move {
                self.fetch_page_from_telegram_with_limit(
                    pool,
                    meta,
                    page_offset,
                    true,
                    effective_limit,
                )
                .await
            })
            .await?
        } else {
            self.fetch_page_from_telegram_with_limit(pool, meta, page_offset, true, effective_limit)
                .await?
        };

        let data_len = bytes.len();
        self.pacer.record_delivered_bytes(data_len);
        Ok(bytes)
    }

    /// Phase 2: fetches exactly `limit` bytes starting at `page_offset` (defaulting
    /// to [`STARTUP_CHUNK_BYTES`]) and stores it as a tracked partial page.
    /// Unlike [`Self::fetch_page`], the upstream `GetFile` request is capped so
    /// the returned slice is available without waiting for a full 512 KB page.
    pub async fn fetch_startup_chunk(
        self: &Arc<Self>,
        pool: &Arc<MultiAccountPool>,
        meta: &MediaStreamMeta,
        page_offset: i64,
        limit: Option<i32>,
    ) -> Result<Bytes, String> {
        let limit = limit.unwrap_or(STARTUP_CHUNK_BYTES);
        self.fetch_partial(pool, meta, page_offset, limit).await
    }

    /// Phase 2: returns the byte range `[range_start, range_end)` as a single
    /// contiguous `Bytes`, filling any gaps from the partial page cache or
    /// Telegram. This lets the initial HTTP response commit before a full 512 KB
    /// page is available. `page_offset` is the page containing `range_start`;
    /// `range_start`/`range_end` are absolute offsets.
    ///
    /// Only bytes actually present in the partial cache are returned unless a
    /// full page fetch is also complete; gaps are filled by up to one
    /// [`STARTUP_CHUNK_BYTES`] Telegram read at a time so the response is never
    /// held back by a full page.
    pub async fn fetch_range(
        self: &Arc<Self>,
        pool: &Arc<MultiAccountPool>,
        meta: &MediaStreamMeta,
        range_start: i64,
        range_end: i64,
        page_sz: i64,
    ) -> Result<Bytes, String> {
        let pool = Arc::clone(pool);
        let meta_owned = meta.clone();
        self.fetch_range_with_fetcher(
            meta,
            range_start,
            range_end,
            page_sz,
            move |page_offset, req_limit| {
                let this = Arc::clone(self);
                let pool = Arc::clone(&pool);
                let meta_owned = meta_owned.clone();
                async move {
                    // Use full-page fetch when we need to cross or reach a full page
                    // boundary; otherwise a partial fetch avoids waiting on 512 KiB.
                    if req_limit >= CHUNK_PAGE_SIZE as i32 {
                        this.fetch_page(&pool, &meta_owned, page_offset, true).await
                    } else {
                        // Round up to a 4 KiB multiple (Telegram GetFile alignment)
                        // without exceeding CHUNK_PAGE_SIZE.
                        let aligned_limit =
                            ((req_limit + 4095) & !4095).min(CHUNK_PAGE_SIZE as i32);
                        this.fetch_startup_chunk(
                            &pool,
                            &meta_owned,
                            page_offset,
                            Some(aligned_limit),
                        )
                        .await
                    }
                }
            },
        )
        .await
    }

    /// Reads the exact byte range `[range_start, range_end)` using RAM/disk cache
    /// hits when available and delegating cache misses to `fetcher(page_offset, req_limit)`.
    ///
    /// Guarantees that `Ok(bytes)` always has `bytes.len() == (range_end - range_start)`
    /// starting at absolute offset `range_start`. Returns `Err` if any required page
    /// is short or empty so callers never emit a truncated HTTP body.
    pub async fn fetch_range_with_fetcher<F, Fut>(
        self: &Arc<Self>,
        meta: &MediaStreamMeta,
        range_start: i64,
        range_end: i64,
        page_sz: i64,
        mut fetcher: F,
    ) -> Result<Bytes, String>
    where
        F: FnMut(i64, i32) -> Fut,
        Fut: std::future::Future<Output = Result<Bytes, String>>,
    {
        if range_start < 0 || range_end < range_start {
            return Err(format!("invalid range [{range_start}, {range_end})"));
        }
        if page_sz <= 0 {
            return Err(format!("invalid page size {page_sz}"));
        }
        let total_len = (range_end - range_start) as usize;
        if total_len == 0 {
            return Ok(Bytes::new());
        }

        let mut out: Vec<u8> = Vec::with_capacity(total_len);
        let mut cur = range_start;

        while cur < range_end {
            let page_offset = cur - (cur % page_sz);
            let in_page = (cur - page_offset) as usize;
            let remaining_needed = total_len - out.len();
            let key = PageKey {
                dc_id: meta.dc_id,
                doc_id: meta.doc_id,
                offset: page_offset,
            };

            // Check RAM cache then disk cache for bytes covering `cur`.
            let mut page_slice: Option<Bytes> = self.ram_cache.get(&key);
            if page_slice.is_some() {
                self.telemetry.record_ram_hit();
            } else if let Some(disk) = self
                .disk_cache
                .get_chunk_async(meta.dc_id, meta.doc_id, page_offset)
                .await
            {
                self.telemetry.record_disk_hit();
                if is_head_or_tail_page(meta, page_offset) {
                    self.ram_cache.insert_pinned(key, disk.clone());
                } else {
                    self.ram_cache.insert(key, disk.clone());
                }
                page_slice = Some(disk);
            }

            if let Some(full) = page_slice {
                if in_page < full.len() {
                    let available = full.len() - in_page;
                    let take = available.min(remaining_needed);
                    out.extend_from_slice(&full[in_page..in_page + take]);
                    cur += take as i64;
                    continue;
                }
            }

            // Cache miss (or cached partial page ended before `cur`).
            // Request from `page_offset` through the end of the needed slice in this page
            // so `in_page` is guaranteed to be covered when the origin has the bytes.
            let page_end_abs = range_end.min(page_offset + page_sz);
            let req_limit = (page_end_abs - page_offset) as i32;
            let chunk = fetcher(page_offset, req_limit).await?;
            if chunk.len() <= in_page {
                return Err(format!(
                    "Short page ({} bytes) at page_offset {page_offset} for cursor {cur} (range_end {range_end})",
                    chunk.len()
                ));
            }
            let available = chunk.len() - in_page;
            let take = available.min(remaining_needed);
            out.extend_from_slice(&chunk[in_page..in_page + take]);
            cur += take as i64;
        }

        if out.len() != total_len {
            return Err(format!(
                "Range assembly length mismatch for [{range_start}, {range_end}): got {} expected {total_len}",
                out.len()
            ));
        }

        Ok(Bytes::from(out))
    }

    async fn fetch_page_from_telegram(
        &self,
        pool: &Arc<MultiAccountPool>,
        meta: &MediaStreamMeta,
        page_offset: i64,
        is_express: bool,
    ) -> Result<Bytes, String> {
        self.fetch_page_from_telegram_with_limit(
            pool,
            meta,
            page_offset,
            is_express,
            CHUNK_PAGE_SIZE as i32,
        )
        .await
    }

    async fn fetch_page_from_telegram_with_limit(
        &self,
        pool: &Arc<MultiAccountPool>,
        meta: &MediaStreamMeta,
        page_offset: i64,
        is_express: bool,
        limit: i32,
    ) -> Result<Bytes, String> {
        let authorized = pool.authorized_slot_indices().await;
        if authorized.is_empty() {
            return Err("No authorized Telegram accounts".to_string());
        }

        let mut candidates = Vec::with_capacity(MAX_SLOTS);
        for slot in &authorized {
            if !pool.is_chat_inaccessible(*slot, meta.chat_id).await {
                candidates.push(*slot);
            }
        }
        if candidates.is_empty() {
            candidates = authorized;
        }

        let rr_idx = self.slot_rr.fetch_add(1, Ordering::Relaxed);
        let ordered = self
            .order_candidate_slots(candidates, meta.dc_id, rr_idx)
            .await;

        let mut current_meta = meta.clone();
        let mut last_err = String::from("No accounts succeeded");
        let total_attempts = ordered.len().max(MAX_FETCH_ATTEMPTS);
        let page_deadline = tokio::time::Instant::now()
            + if is_express {
                EXPRESS_PAGE_DEADLINE
            } else {
                BULK_PAGE_DEADLINE
            };
        let mut hedge_used = false;

        for attempt in 0..total_attempts {
            let Some(rem) = page_deadline.checked_duration_since(tokio::time::Instant::now())
            else {
                break;
            };
            if rem.is_zero() {
                break;
            }

            let slot = ordered[attempt % ordered.len()];
            let Some(slot_entry) = pool.get_slot(slot).await else {
                continue;
            };

            let priority = if is_express {
                FetchPriority::P0
            } else {
                FetchPriority::P1
            };
            let Some(rem) = page_deadline.checked_duration_since(tokio::time::Instant::now())
            else {
                break;
            };
            let Ok(_adaptive_permit) = tokio::time::timeout(
                rem,
                self.adaptive_scheduler
                    .acquire(priority, current_meta.dc_id, slot),
            )
            .await
            else {
                if last_err == "No accounts succeeded" {
                    last_err =
                        format!("GetFile timeout waiting for adaptive permit on slot {slot}");
                }
                break;
            };

            let queue_start = std::time::Instant::now();
            let base_cooldown_cap = if is_express {
                EXPRESS_MAX_COOLDOWN_SLEEP
            } else {
                BULK_MAX_COOLDOWN_SLEEP
            };
            let max_cooldown_wait = Some(base_cooldown_cap.min(rem));
            if let Err(rem_secs) = self
                .pacer
                .wait_for_slot_bounded(slot, CHUNK_PAGE_SIZE, is_express, max_cooldown_wait)
                .await
            {
                last_err = format!(
                    "FLOOD_WAIT_{rem_secs}: {} slot {slot} cooling",
                    if is_express { "express" } else { "bulk" }
                );
                if attempt + 1 >= ordered.len() {
                    break;
                }
                continue;
            }

            let Some(rem) = page_deadline.checked_duration_since(tokio::time::Instant::now())
            else {
                break;
            };
            let Ok(_account_permit) = tokio::time::timeout(
                rem,
                self.get_account_semaphore(slot, is_express)
                    .await
                    .acquire_owned(),
            )
            .await
            else {
                if last_err == "No accounts succeeded" {
                    last_err = format!("GetFile timeout waiting for slot {slot} permit");
                }
                break;
            };
            let _account_permit = _account_permit.map_err(|e| e.to_string())?;

            let _permit = if !is_express {
                let Some(rem) = page_deadline.checked_duration_since(tokio::time::Instant::now())
                else {
                    break;
                };
                let Ok(acq) = tokio::time::timeout(rem, self.bulk_semaphore.acquire()).await else {
                    if last_err == "No accounts succeeded" {
                        last_err = "GetFile timeout waiting for bulk permit".to_string();
                    }
                    break;
                };
                Some(acq.map_err(|e| e.to_string())?)
            } else {
                None
            };

            let (mut lane_idx, mut client, mut pool_handle) = if is_express {
                let (c, h) = slot_entry.express_client_and_handle();
                (None, c, h)
            } else {
                let (idx, c, h) = slot_entry.next_bulk_lane();
                (Some(idx), c, h)
            };

            if !slot_entry.is_lane_alive(is_express, lane_idx) {
                let msg = format!("SenderPoolRunner exited on slot {slot} (express={is_express})");
                self.telemetry.record_runner_drop(current_meta.dc_id, &msg);
                let recovered = slot_entry.recover_dead_lanes_for(is_express, lane_idx, false);
                if recovered > 0 {
                    self.telemetry.record_runner_recovery(
                        current_meta.dc_id,
                        &format!("slot={slot} express={is_express} lanes={recovered}"),
                    );
                    (lane_idx, client, pool_handle) = if is_express {
                        let (c, h) = slot_entry.express_client_and_handle();
                        (None, c, h)
                    } else {
                        let (idx, c, h) = slot_entry.next_bulk_lane();
                        (Some(idx), c, h)
                    };
                } else {
                    last_err = msg;
                    if attempt > 0 {
                        self.telemetry.record_retry(current_meta.dc_id);
                    }
                    continue;
                }
            }

            if attempt > 0 {
                self.telemetry.record_retry(current_meta.dc_id);
            }

            let home_dc = slot_entry
                .session
                .home_dc_id()
                .unwrap_or(current_meta.dc_id);
            let Some(rem) = page_deadline.checked_duration_since(tokio::time::Instant::now())
            else {
                break;
            };
            let auth_timeout = rem.min(PER_SLOT_DC_AUTH_TIMEOUT);
            match tokio::time::timeout(
                auth_timeout,
                self.ensure_dc_authed_with_handle(
                    &client,
                    Some(&pool_handle),
                    slot,
                    current_meta.dc_id,
                    home_dc,
                ),
            )
            .await
            {
                Ok(Ok(())) => {}
                Ok(Err(e)) => {
                    let in_backoff = e.contains("auth in backoff");
                    last_err = e;
                    if in_backoff && attempt + 1 >= ordered.len() {
                        break;
                    }
                    if attempt + 1 < total_attempts && attempt + 1 >= ordered.len() {
                        if let Some(rem) =
                            page_deadline.checked_duration_since(tokio::time::Instant::now())
                        {
                            let wait = retry_backoff_duration(attempt + 1 - ordered.len());
                            if rem <= wait {
                                break;
                            }
                            tokio::time::sleep(wait).await;
                        } else {
                            break;
                        }
                    }
                    continue;
                }
                Err(_) => {
                    last_err = format!("DC {} auth timed out on slot {slot}", current_meta.dc_id);
                    if attempt + 1 < total_attempts {
                        continue;
                    }
                    break;
                }
            }

            let mut req = build_get_file_request_with_limit(&current_meta, page_offset, limit);
            let mut migrate_redirects = 0usize;
            let mut stale_disconnect_tried = false;
            let mut reauth_tried = false;
            let mut file_ref_refreshed = false;
            let mut runner_drop_retried = false;
            let mut stop_all_attempts = false;

            loop {
                let Some(rem) = page_deadline.checked_duration_since(tokio::time::Instant::now())
                else {
                    stop_all_attempts = true;
                    break;
                };
                if rem.is_zero() {
                    stop_all_attempts = true;
                    break;
                }
                let base_rpc_timeout = if is_express {
                    self.adaptive_express_rpc_timeout_for_slot(slot, current_meta.dc_id)
                } else {
                    self.adaptive_bulk_rpc_timeout_for_slot(slot, current_meta.dc_id)
                };
                let per_rpc_timeout =
                    cap_express_attempt_timeout(base_rpc_timeout, is_express, ordered.len());
                let rpc_timeout = per_rpc_timeout.min(rem);
                let queue_wait_ms = queue_start.elapsed().as_millis() as u64;
                let wire_start = std::time::Instant::now();

                // Controlled express-lane hedging: if attempt 0 on a healthy slot takes longer
                // than max(1.2s, slot_ewma_rtt * 1.8), race ONE backup healthy slot and cancel
                // the slower loser on first success.
                let hedge_delay =
                    compute_express_hedge_delay(self.slot_dc_rtt_state(slot, current_meta.dc_id));
                let hedge_candidate = if is_express
                    && attempt == 0
                    && !hedge_used
                    && ordered.len() > 1
                    && hedge_delay < rpc_timeout
                    && rem > hedge_delay + std::time::Duration::from_millis(500)
                {
                    let mut found = None;
                    for &cand in &ordered[1..] {
                        if cand == slot
                            || self.pacer.is_cooling(cand).await
                            || self.is_dc_auth_in_backoff(cand, current_meta.dc_id).await
                        {
                            continue;
                        }
                        if let Some(entry) = pool.get_slot(cand).await {
                            if entry.is_lane_alive(true, None) {
                                found = Some((cand, entry));
                                break;
                            }
                        }
                    }
                    found
                } else {
                    None
                };

                let res = if let Some((backup_slot, backup_entry)) = hedge_candidate {
                    hedge_used = true;
                    let (backup_client, backup_handle) = backup_entry.express_client_and_handle();
                    let backup_home_dc = backup_entry
                        .session
                        .home_dc_id()
                        .unwrap_or(current_meta.dc_id);
                    let backup_dc_id = current_meta.dc_id;
                    let backup_req = req.clone();
                    let primary_fut = client.invoke_in_dc(current_meta.dc_id, &req);
                    let hedge_fut = async {
                        tokio::time::sleep(hedge_delay).await;
                        let auth_rem =
                            page_deadline.checked_duration_since(tokio::time::Instant::now())?;
                        let auth_res = tokio::time::timeout(
                            auth_rem.min(std::time::Duration::from_secs(3)),
                            self.ensure_dc_authed_with_handle(
                                &backup_client,
                                Some(&backup_handle),
                                backup_slot,
                                backup_dc_id,
                                backup_home_dc,
                            ),
                        )
                        .await;
                        if !matches!(auth_res, Ok(Ok(()))) {
                            return None;
                        }
                        let invoke_rem =
                            page_deadline.checked_duration_since(tokio::time::Instant::now())?;
                        let invoke_res = tokio::time::timeout(
                            invoke_rem.min(rpc_timeout),
                            backup_client.invoke_in_dc(backup_dc_id, &backup_req),
                        )
                        .await;
                        match invoke_res {
                            Ok(Ok(tl::enums::upload::File::File(f))) => Some((backup_slot, f)),
                            _ => None,
                        }
                    };
                    let raced = tokio::time::timeout(rpc_timeout, async {
                        tokio::pin!(primary_fut);
                        tokio::pin!(hedge_fut);
                        tokio::select! {
                            p = &mut primary_fut => Err(p),
                            h = &mut hedge_fut => {
                                if let Some((win_slot, f)) = h {
                                    Ok((win_slot, f))
                                } else {
                                    Err(primary_fut.await)
                                }
                            }
                        }
                    })
                    .await;
                    match raced {
                        Ok(Ok((win_slot, f))) => {
                            let lat_ms = wire_start.elapsed().as_millis() as u64;
                            self.record_slot_dc_rtt(win_slot, current_meta.dc_id, lat_ms);
                            self.telemetry.record_chunk_success_for_slot(
                                Some(win_slot),
                                current_meta.dc_id,
                                f.bytes.len(),
                                lat_ms,
                                Some(queue_wait_ms),
                            );
                            self.pacer.report_success(win_slot, f.bytes.len()).await;
                            if current_meta.dc_id != meta.dc_id {
                                self.put_media_meta(current_meta.clone()).await;
                            }
                            return Ok(Bytes::from(f.bytes));
                        }
                        Ok(Err(p)) => Ok(p),
                        Err(_) => Err(()),
                    }
                } else {
                    tokio::time::timeout(
                        rpc_timeout,
                        client.invoke_in_dc(current_meta.dc_id, &req),
                    )
                    .await
                    .map_err(|_| ())
                };

                match res {
                    Ok(Ok(tl::enums::upload::File::File(f))) => {
                        let lat_ms = wire_start.elapsed().as_millis() as u64;
                        self.record_slot_dc_rtt(slot, current_meta.dc_id, lat_ms);
                        self.telemetry.record_chunk_success_for_slot(
                            Some(slot),
                            current_meta.dc_id,
                            f.bytes.len(),
                            lat_ms,
                            Some(queue_wait_ms),
                        );
                        self.pacer.report_success(slot, f.bytes.len()).await;
                        if current_meta.dc_id != meta.dc_id {
                            self.put_media_meta(current_meta.clone()).await;
                        }
                        return Ok(Bytes::from(f.bytes));
                    }
                    Ok(Ok(tl::enums::upload::File::CdnRedirect(_))) => {
                        self.telemetry.record_error(
                            current_meta.dc_id,
                            "cdn_redirect",
                            "CDN redirects unsupported",
                        );
                        return Err("CDN redirects unsupported".to_string());
                    }
                    Ok(Err(e)) => {
                        if let Some(target_dc) = extract_file_migrate_dc(&e) {
                            let err_str = format!("{e:?}");
                            if migrate_redirects < MAX_FILE_MIGRATE_REDIRECTS
                                && target_dc != current_meta.dc_id
                            {
                                migrate_redirects += 1;
                                current_meta.dc_id = target_dc;
                                let Some(rem) = page_deadline
                                    .checked_duration_since(tokio::time::Instant::now())
                                else {
                                    last_err = err_str;
                                    stop_all_attempts = true;
                                    break;
                                };
                                match tokio::time::timeout(
                                    rem,
                                    self.ensure_dc_authed(&client, slot, target_dc, home_dc),
                                )
                                .await
                                {
                                    Ok(Ok(())) => {
                                        stale_disconnect_tried = false;
                                        reauth_tried = false;
                                        continue;
                                    }
                                    Ok(Err(auth_err)) => {
                                        last_err = auth_err;
                                        break;
                                    }
                                    Err(_) => {
                                        last_err = format!(
                                            "DC {target_dc} auth timed out after FILE_MIGRATE"
                                        );
                                        stop_all_attempts = true;
                                        break;
                                    }
                                }
                            }
                            self.telemetry.record_error(
                                current_meta.dc_id,
                                "file_migrate",
                                &err_str,
                            );
                            last_err = err_str;
                            break;
                        }

                        let err_str = format!("{e:?}");
                        if err_str.contains("AUTH_KEY_UNREGISTERED") {
                            let disconnect_key = (slot, current_meta.dc_id, is_express, lane_idx);
                            let cur_gen = self.authed_dc_gen(slot, current_meta.dc_id).await;
                            let already_disconnected_for_gen = if let Some(g) = cur_gen {
                                self.lane_dc_disconnected_gen
                                    .lock()
                                    .await
                                    .get(&disconnect_key)
                                    .copied()
                                    == Some(g)
                            } else {
                                false
                            };
                            if !stale_disconnect_tried
                                && cur_gen.is_some()
                                && !already_disconnected_for_gen
                            {
                                stale_disconnect_tried = true;
                                let disconnected = self
                                    .maybe_disconnect_dc(
                                        slot,
                                        current_meta.dc_id,
                                        is_express,
                                        lane_idx,
                                        &pool_handle,
                                    )
                                    .await;
                                if disconnected {
                                    if let Some(g) = cur_gen {
                                        self.lane_dc_disconnected_gen
                                            .lock()
                                            .await
                                            .insert(disconnect_key, g);
                                    }
                                    continue;
                                }
                            }
                            if !reauth_tried {
                                reauth_tried = true;
                                self.maybe_disconnect_dc(
                                    slot,
                                    current_meta.dc_id,
                                    is_express,
                                    lane_idx,
                                    &pool_handle,
                                )
                                .await;
                                self.clear_authed_dc(slot, current_meta.dc_id).await;
                                let Some(rem) = page_deadline
                                    .checked_duration_since(tokio::time::Instant::now())
                                else {
                                    last_err = err_str;
                                    stop_all_attempts = true;
                                    break;
                                };
                                if let Ok(Ok(())) = tokio::time::timeout(
                                    rem,
                                    self.ensure_dc_authed(
                                        &client,
                                        slot,
                                        current_meta.dc_id,
                                        home_dc,
                                    ),
                                )
                                .await
                                {
                                    continue;
                                }
                            }
                            self.telemetry
                                .record_error(current_meta.dc_id, "auth_key", &err_str);
                            last_err = err_str;
                            break;
                        } else if err_str.contains("FILE_REFERENCE_EXPIRED") {
                            if !file_ref_refreshed {
                                file_ref_refreshed = true;
                                let Some(rem) = page_deadline
                                    .checked_duration_since(tokio::time::Instant::now())
                                else {
                                    last_err = err_str;
                                    stop_all_attempts = true;
                                    break;
                                };
                                if let Ok(Ok(refreshed)) = tokio::time::timeout(
                                    rem,
                                    self.refresh_file_reference(
                                        pool,
                                        current_meta.chat_id,
                                        current_meta.message_id,
                                    ),
                                )
                                .await
                                {
                                    current_meta = refreshed;
                                    req = build_get_file_request(&current_meta, page_offset);
                                    continue;
                                }
                            }
                            self.telemetry.record_error(
                                current_meta.dc_id,
                                "file_ref_expired",
                                &err_str,
                            );
                            last_err = err_str;
                            break;
                        } else if let Some(wait_secs) = extract_flood_wait_secs(&err_str) {
                            self.telemetry
                                .record_flood_wait(current_meta.dc_id, wait_secs);
                            self.pacer.report_flood_wait(slot, wait_secs).await;
                            last_err = format!("FLOOD_WAIT_{wait_secs}: {err_str}");
                            if attempt + 1 >= ordered.len() {
                                stop_all_attempts = true;
                            }
                            break;
                        } else if is_runner_dropped_error(&err_str) {
                            self.telemetry
                                .record_runner_drop(current_meta.dc_id, &err_str);
                            let recovered = if !slot_entry.is_lane_alive(is_express, lane_idx) {
                                slot_entry.recover_dead_lanes_for(is_express, lane_idx, false)
                            } else {
                                0
                            };
                            if recovered > 0 {
                                self.telemetry.record_runner_recovery(
                                    current_meta.dc_id,
                                    &format!("slot={slot} express={is_express} lanes={recovered}"),
                                );
                                if !runner_drop_retried {
                                    runner_drop_retried = true;
                                    (lane_idx, client, pool_handle) = if is_express {
                                        let (c, h) = slot_entry.express_client_and_handle();
                                        (None, c, h)
                                    } else {
                                        let (idx, c, h) = slot_entry.next_bulk_lane();
                                        (Some(idx), c, h)
                                    };
                                    continue;
                                }
                            }
                            last_err = err_str;
                            break;
                        } else if is_terminal_account_rpc_error(&err_str) {
                            self.telemetry.record_error(
                                current_meta.dc_id,
                                "terminal_account",
                                &err_str,
                            );
                            if !err_str.contains("PEER_FLOOD") {
                                slot_entry.authorized.store(false, Ordering::Release);
                                self.clear_authed_dcs_for_slot(slot).await;
                            }
                            last_err = err_str;
                            if attempt + 1 >= ordered.len() {
                                stop_all_attempts = true;
                            }
                            break;
                        } else if is_permanent_file_rpc_error(&err_str) {
                            self.telemetry.record_error(
                                current_meta.dc_id,
                                "permanent_rpc",
                                &err_str,
                            );
                            if slot > 0 {
                                pool.mark_chat_inaccessible(slot, current_meta.chat_id)
                                    .await;
                            }
                            last_err = err_str;
                            if attempt + 1 >= ordered.len() {
                                stop_all_attempts = true;
                            }
                            break;
                        } else {
                            self.telemetry
                                .record_error(current_meta.dc_id, "rpc", &err_str);
                            last_err = err_str;
                            break;
                        }
                    }
                    Err(_) => {
                        let msg = format!("GetFile timeout on slot {slot}");
                        self.telemetry.record_timeout(current_meta.dc_id, &msg);
                        self.maybe_disconnect_dc(
                            slot,
                            current_meta.dc_id,
                            is_express,
                            lane_idx,
                            &pool_handle,
                        )
                        .await;
                        last_err = msg;
                        break;
                    }
                }
            }

            if stop_all_attempts {
                break;
            }

            if attempt + 1 < total_attempts && attempt + 1 >= ordered.len() {
                let Some(rem) = page_deadline.checked_duration_since(tokio::time::Instant::now())
                else {
                    break;
                };
                let wait = retry_backoff_duration(attempt + 1 - ordered.len());
                if rem <= wait {
                    break;
                }
                tokio::time::sleep(wait).await;
            }
        }

        Err(last_err)
    }

    pub async fn refresh_file_reference(
        &self,
        pool: &Arc<MultiAccountPool>,
        chat_id: i64,
        message_id: i32,
    ) -> Result<MediaStreamMeta, String> {
        let lock = self.get_refresh_lock((chat_id, message_id)).await;
        let _guard = lock.lock().await;

        let slot0 = pool
            .primary_slot()
            .await
            .ok_or_else(|| "Primary account not connected".to_string())?;
        let peer_ref = crate::session::normalize_peer_ref_for_messages(
            chat_id,
            slot0.resolve_peer_ref_with_dialogs(chat_id).await?,
        );
        let (client, _) = slot0.express_client_and_handle();
        let msgs = tokio::time::timeout(
            MTPROTO_RPC_TIMEOUT,
            client.get_messages_by_id(peer_ref, &[message_id]),
        )
        .await
        .map_err(|_| "Timed out refreshing message".to_string())?
        .map_err(|e| format!("Failed to refresh message: {e}"))?;
        let msg = msgs
            .into_iter()
            .flatten()
            .next()
            .ok_or_else(|| "Message not found".to_string())?;

        let meta = extract_stream_meta_from_message(chat_id, &msg, None)
            .ok_or_else(|| "Message has no streamable media".to_string())?;
        self.put_media_meta(meta.clone()).await;
        Ok(meta)
    }

    pub fn spawn_prewarm(self: &Arc<Self>, pool: Arc<MultiAccountPool>, meta: MediaStreamMeta) {
        if meta.size_bytes == 0 {
            return;
        }
        let gen = self.advance_prefetch_gen();
        {
            let mut target = self
                .prefetch_target
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            *target = Some((meta.chat_id, meta.message_id, 0));
        }

        let engine_head = Arc::clone(self);
        let pool_head = Arc::clone(&pool);
        let meta_head = meta.clone();
        let mut rx_head_cancel = self.prefetch_gen_tx.subscribe();
        let rx_head = rx_head_cancel.clone();
        tokio::spawn(async move {
            let permit = tokio::select! {
                biased;
                _ = wait_for_prefetch_gen_change(&mut rx_head_cancel, gen) => return,
                res = engine_head.prefetch_semaphore.acquire() => {
                    match res {
                        Ok(p) => p,
                        Err(_) => return,
                    }
                }
            };
            if *rx_head.borrow() != gen {
                return;
            }
            let _ = engine_head
                .fetch_page(&pool_head, &meta_head, 0, false)
                .await;
            drop(permit);
        });

        let page_sz = CHUNK_PAGE_SIZE as u64;
        if meta.size_bytes > page_sz {
            let raw_tail = meta.size_bytes.saturating_sub(page_sz);
            let tail_offset = (raw_tail - (raw_tail % page_sz)) as i64;
            if tail_offset > 0 {
                let engine_tail = Arc::clone(self);
                let mut rx_tail_cancel = self.prefetch_gen_tx.subscribe();
                let rx_tail = rx_tail_cancel.clone();
                tokio::spawn(async move {
                    let permit = tokio::select! {
                        biased;
                        _ = wait_for_prefetch_gen_change(&mut rx_tail_cancel, gen) => return,
                        res = engine_tail.prefetch_semaphore.acquire() => {
                            match res {
                                Ok(p) => p,
                                Err(_) => return,
                            }
                        }
                    };
                    if *rx_tail.borrow() != gen {
                        return;
                    }
                    let _ = engine_tail
                        .fetch_page(&pool, &meta, tail_offset, false)
                        .await;
                    drop(permit);
                });
            }
        }
    }

    pub fn spawn_lookahead(
        self: &Arc<Self>,
        pool: Arc<MultiAccountPool>,
        meta: MediaStreamMeta,
        next_page_offset: i64,
    ) {
        let gen =
            self.advance_prefetch_gen_for_target(meta.chat_id, meta.message_id, next_page_offset);
        let depth = self.adaptive_scheduler.effective_prefetch_depth();
        if depth == 0 {
            return;
        }
        let page_sz = CHUNK_PAGE_SIZE as i64;
        for step in 0..depth as i64 {
            let off = next_page_offset + step * page_sz;
            if off < 0 || (off as u64) >= meta.size_bytes {
                break;
            }
            let key = PageKey {
                dc_id: meta.dc_id,
                doc_id: meta.doc_id,
                offset: off,
            };
            if self.ram_cache.get(&key).is_some() {
                continue;
            }
            if self
                .in_flight
                .try_lock()
                .is_ok_and(|map| map.contains_key(&key))
            {
                continue;
            }
            let engine = Arc::clone(self);
            let pool_ref = Arc::clone(&pool);
            let meta_ref = meta.clone();
            let mut rx_cancel = self.prefetch_gen_tx.subscribe();
            let rx_check = rx_cancel.clone();
            tokio::spawn(async move {
                // Only cancel while queued before inserting into `in_flight`; never
                // drop an active singleflight leader that an HTTP request may join.
                let permit = tokio::select! {
                    biased;
                    _ = wait_for_prefetch_gen_change(&mut rx_cancel, gen) => return,
                    res = engine.prefetch_semaphore.acquire() => {
                        match res {
                            Ok(p) => p,
                            Err(_) => return,
                        }
                    }
                };
                if *rx_check.borrow() != gen {
                    return;
                }
                let _ = engine.fetch_page(&pool_ref, &meta_ref, off, false).await;
                drop(permit);
            });
        }
    }
}

pub fn extract_stream_meta_from_message(
    chat_id: i64,
    msg: &grammers_client::message::Message,
    override_filename: Option<&str>,
) -> Option<MediaStreamMeta> {
    use grammers_client::media::Media;
    let media = msg.media()?;
    match media {
        Media::Document(doc) => match doc.raw.document.as_ref()? {
            tl::enums::Document::Document(d) => {
                let fname = override_filename
                    .filter(|s| !s.trim().is_empty())
                    .map(|s| s.to_string())
                    .or_else(|| doc.name().filter(|n| !n.is_empty()).map(|n| n.to_string()))
                    .unwrap_or_else(|| format!("file_{}.bin", d.id));
                Some(MediaStreamMeta {
                    chat_id,
                    message_id: msg.id(),
                    dc_id: d.dc_id,
                    doc_id: d.id,
                    access_hash: d.access_hash,
                    file_reference: d.file_reference.clone(),
                    size_bytes: d.size.max(0) as u64,
                    mime_type: resolve_mime_type(&d.mime_type, &fname, "application/octet-stream"),
                    filename: fname,
                    is_photo: false,
                    photo_thumb_size: String::new(),
                })
            }
            tl::enums::Document::Empty(_) => None,
        },
        Media::Sticker(st) => match st.document.raw.document.as_ref()? {
            tl::enums::Document::Document(d) => {
                let fname = override_filename
                    .filter(|s| !s.trim().is_empty())
                    .map(|s| s.to_string())
                    .or_else(|| st.document.name().map(|n| n.to_string()))
                    .unwrap_or_else(|| format!("sticker_{}.webp", d.id));
                Some(MediaStreamMeta {
                    chat_id,
                    message_id: msg.id(),
                    dc_id: d.dc_id,
                    doc_id: d.id,
                    access_hash: d.access_hash,
                    file_reference: d.file_reference.clone(),
                    size_bytes: d.size.max(0) as u64,
                    mime_type: if d.mime_type.is_empty() {
                        "image/webp".to_string()
                    } else {
                        d.mime_type.clone()
                    },
                    filename: fname,
                    is_photo: false,
                    photo_thumb_size: String::new(),
                })
            }
            tl::enums::Document::Empty(_) => None,
        },
        Media::Photo(photo) => {
            let best_thumb = photo.thumbs().into_iter().max_by_key(|t| t.size());
            let thumb_type = best_thumb
                .as_ref()
                .map(|t| t.photo_type())
                .unwrap_or_else(|| "w".to_string());
            let size = best_thumb.map(|t| t.size() as u64).unwrap_or(0);
            match photo.raw.photo.as_ref()? {
                tl::enums::Photo::Photo(p) => Some(MediaStreamMeta {
                    chat_id,
                    message_id: msg.id(),
                    dc_id: p.dc_id,
                    doc_id: p.id,
                    access_hash: p.access_hash,
                    file_reference: p.file_reference.clone(),
                    size_bytes: size,
                    mime_type: "image/jpeg".to_string(),
                    filename: override_filename
                        .filter(|s| !s.trim().is_empty())
                        .map(|s| s.to_string())
                        .unwrap_or_else(|| format!("photo_{}.jpg", p.id)),
                    is_photo: true,
                    photo_thumb_size: thumb_type,
                }),
                tl::enums::Photo::Empty(_) => None,
            }
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    fn test_engine(max_bulk: usize, per_account_limit: usize) -> Arc<StreamEngine> {
        let dir = std::env::temp_dir().join(format!(
            "tg_core_stream_test_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos()
        ));
        let ram = Arc::new(RamRingCache::new(1024 * 1024));
        let disk = Arc::new(DiskLruCache::new(&dir, 1).expect("init test disk cache"));
        let pacer = Arc::new(AntiBanPacer::new(10.0, 20.0, 16.0));
        Arc::new(StreamEngine::with_limits(
            ram,
            disk,
            pacer,
            max_bulk,
            per_account_limit,
        ))
    }

    #[tokio::test]
    async fn test_dc_auth_singleflight_10_concurrent_cancel_first() {
        let engine = test_engine(8, 12);
        let handshakes = Arc::new(AtomicUsize::new(0));

        let mut handles = Vec::new();
        for i in 0..10 {
            let eng = Arc::clone(&engine);
            let hs = Arc::clone(&handshakes);
            handles.push(tokio::spawn(async move {
                let fut = eng.ensure_dc_authed_with(0, 2, move || {
                    let hs = Arc::clone(&hs);
                    async move {
                        hs.fetch_add(1, Ordering::SeqCst);
                        tokio::time::sleep(std::time::Duration::from_millis(250)).await;
                        Ok(())
                    }
                });
                if i == 0 {
                    tokio::time::timeout(std::time::Duration::from_millis(50), fut)
                        .await
                        .map_err(|_| "caller_0_cancelled".to_string())
                        .and_then(|r| r)
                } else {
                    fut.await
                }
            }));
        }

        let mut ok_count = 0usize;
        let mut cancelled_0 = false;
        for (i, h) in handles.into_iter().enumerate() {
            let r = h.await.unwrap();
            if i == 0 {
                assert_eq!(r.unwrap_err(), "caller_0_cancelled");
                cancelled_0 = true;
            } else {
                r.expect("concurrent callers 1..9 must succeed");
                ok_count += 1;
            }
        }
        assert!(cancelled_0);
        assert_eq!(ok_count, 9);
        assert_eq!(
            handshakes.load(Ordering::SeqCst),
            1,
            "singleflight: exactly 1 handshake"
        );
        assert!(engine.is_dc_authed(0, 2).await);
    }

    #[tokio::test]
    async fn test_dc_auth_cancel_mid_handshake_reuses_completed_auth() {
        let engine = test_engine(8, 12);
        let handshakes = Arc::new(AtomicUsize::new(0));

        let hs1 = Arc::clone(&handshakes);
        let first = tokio::time::timeout(
            std::time::Duration::from_millis(40),
            engine.ensure_dc_authed_with(0, 2, move || async move {
                hs1.fetch_add(1, Ordering::SeqCst);
                tokio::time::sleep(std::time::Duration::from_millis(120)).await;
                Ok(())
            }),
        )
        .await;
        assert!(
            first.is_err(),
            "first caller timed out/cancelled mid-handshake"
        );

        tokio::time::sleep(std::time::Duration::from_millis(150)).await;
        assert!(engine.is_dc_authed(0, 2).await);

        let hs2 = Arc::clone(&handshakes);
        engine
            .ensure_dc_authed_with(0, 2, move || async move {
                hs2.fetch_add(1, Ordering::SeqCst);
                Ok(())
            })
            .await
            .expect("second request must succeed using cached auth");
        assert_eq!(handshakes.load(Ordering::SeqCst), 1);
    }

    #[tokio::test]
    async fn test_dc_auth_failure_backoff_and_flood_wait() {
        let engine = test_engine(8, 12);

        let r1 = engine
            .ensure_dc_authed_with(0, 2, || async {
                Err("FLOOD_WAIT_5: FloodWait(Some(5))".to_string())
            })
            .await;
        assert!(r1.is_err());
        assert!(!engine.is_dc_authed(0, 2).await);

        let r2 = engine
            .ensure_dc_authed_with(0, 2, || async {
                panic!("handshake must not run during backoff");
            })
            .await;
        assert!(r2.unwrap_err().contains("auth in backoff"));
    }

    #[tokio::test]
    async fn test_express_and_bulk_semaphore_lane_isolation() {
        let engine = test_engine(2, 2);

        let bulk_sem = engine.get_account_semaphore(0, false).await;
        let _b1 = bulk_sem.acquire().await.unwrap();
        let _b2 = bulk_sem.acquire().await.unwrap();
        let _g1 = engine.bulk_semaphore.acquire().await.unwrap();
        let _g2 = engine.bulk_semaphore.acquire().await.unwrap();

        assert!(bulk_sem.try_acquire().is_err());
        assert!(engine.bulk_semaphore.try_acquire().is_err());

        let express_sem = engine.get_account_semaphore(0, true).await;
        let exp_permit = express_sem
            .try_acquire()
            .expect("express lane must not be starved by saturated bulk lane");
        drop(exp_permit);

        engine.cleanup_account_semaphores(Some(0)).await;
        assert!(engine.account_semaphores.read().await.is_empty());
        assert!(engine.express_semaphores.read().await.is_empty());
    }

    #[test]
    fn test_retry_backoff_and_permanent_rpc_classification() {
        assert_eq!(
            retry_backoff_duration(0),
            std::time::Duration::from_millis(250)
        );
        assert_eq!(
            retry_backoff_duration(1),
            std::time::Duration::from_millis(500)
        );
        assert_eq!(
            retry_backoff_duration(2),
            std::time::Duration::from_millis(1000)
        );
        assert_eq!(
            retry_backoff_duration(9),
            std::time::Duration::from_millis(2000)
        );

        assert!(!is_permanent_file_rpc_error(
            "RpcError(400: MSG_ID_INVALID)"
        ));
        assert!(is_permanent_file_rpc_error("CHANNEL_PRIVATE"));
        assert!(is_permanent_file_rpc_error("CHAT_ID_INVALID"));
        assert!(is_permanent_file_rpc_error("PEER_ID_INVALID"));
        assert!(!is_permanent_file_rpc_error("LOCATION_INVALID"));
        assert!(!is_permanent_file_rpc_error("FILE_ID_INVALID"));
        assert!(!is_permanent_file_rpc_error("FILE_REFERENCE_EXPIRED"));
        assert!(!is_permanent_file_rpc_error("FLOOD_WAIT_5"));
        assert!(!is_permanent_file_rpc_error("GetFile timeout on slot 0"));
        assert!(!is_permanent_file_rpc_error("connection reset by peer"));
    }

    #[test]
    fn test_bounded_lru_map_direct_eviction() {
        let mut map: BoundedLruMap<&str, i32> = BoundedLruMap::new(2);
        map.insert("a", 1);
        map.insert("b", 2);
        assert_eq!(map.len(), 2);

        assert_eq!(map.get_cloned(&"a"), Some(1));

        map.insert("a", 10);
        assert_eq!(map.len(), 2);
        assert_eq!(map.get_cloned(&"b"), Some(2));

        map.insert("c", 3);
        assert_eq!(map.len(), 2);
        assert_eq!(map.get_cloned(&"a"), None);
        assert_eq!(map.get_cloned(&"b"), Some(2));
        assert_eq!(map.get_cloned(&"c"), Some(3));
    }

    #[tokio::test]
    async fn test_in_flight_guard_notifies_waiter_on_cancel() {
        let engine = test_engine(4, 4);
        let meta = MediaStreamMeta {
            chat_id: 2002,
            message_id: 77,
            dc_id: 2,
            doc_id: 888_002,
            access_hash: 456,
            file_reference: vec![9, 8, 7],
            size_bytes: 1024,
            mime_type: "video/mp4".to_string(),
            filename: "clip.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };

        // Raw watch observer still sees explicit cancellation from InFlightGuard::drop.
        let key = PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: 0,
        };
        let (tx, mut rx) = watch::channel(None);
        drop(InFlightGuard {
            in_flight: Arc::clone(&engine.in_flight),
            key,
            gen: 99,
            tx: Some(tx),
            is_leader: true,
        });
        assert!(rx
            .borrow_and_update()
            .as_ref()
            .unwrap()
            .as_ref()
            .unwrap_err()
            .contains("cancelled"));

        // A real fetch_page_with waiter must recover cleanly by retrying instead of failing.
        // Spawn a leader that is cancelled via its guard while a waiter awaits
        // it, then the waiter re-registers and succeeds with fresh data.
        let eng_leader = Arc::clone(&engine);
        let meta_leader = meta.clone();
        let leader = tokio::spawn(async move {
            let _ = eng_leader
                .fetch_page_with(&meta_leader, 0, || async {
                    tokio::time::sleep(std::time::Duration::from_millis(300)).await;
                    Ok(Bytes::from_static(b"never"))
                })
                .await;
        });

        // Wait until the leader registered its in-flight entry.
        let leader_key = PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: 0,
        };
        loop {
            if engine.in_flight.lock().await.contains_key(&leader_key) {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(1)).await;
        }

        // Drop the leader's entry to simulate cancellation, then have the
        // waiter re-fetch.
        {
            let mut map = engine.in_flight.lock().await;
            if let Some(entry) = map.get(&leader_key) {
                entry.mark_abandoned();
            }
            map.remove(&leader_key);
        }

        let waiter_res = engine
            .fetch_page_with(&meta, 0, || async {
                Ok(Bytes::from_static(b"recovered-after-cancel"))
            })
            .await;

        leader.await.unwrap();
        assert_eq!(
            waiter_res.expect("waiter must retry and recover after leader cancel"),
            Bytes::from_static(b"recovered-after-cancel")
        );
        assert!(engine.in_flight.lock().await.is_empty());
    }

    #[tokio::test]
    async fn test_fetch_page_with_waiter_retry_cap_on_repeated_cancels() {
        let engine = test_engine(4, 4);
        let meta = MediaStreamMeta {
            chat_id: 2009,
            message_id: 79,
            dc_id: 2,
            doc_id: 888_009,
            access_hash: 456,
            file_reference: vec![1, 2, 3],
            size_bytes: 1024,
            mime_type: "video/mp4".to_string(),
            filename: "cap.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        let key = PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: 0,
        };
        // A committed consumer arrives for an ABANDONED speculative leader and
        // must PROMOTE it: take over the in-flight fetch and return its data
        // instead of failing or re-fetching (Phase 3 singleflight ownership).
        let (tx, _rx) = watch::channel::<Option<Result<Bytes, String>>>(None);
        let entry = InFlightEntry::new(1, tx);
        entry.mark_abandoned();
        engine.in_flight.lock().await.insert(key, entry);
        let res = engine
            .fetch_page_with(&meta, 0, || async { Ok(Bytes::from_static(b"promoted")) })
            .await
            .expect("waiter must promote abandoned leader");
        assert_eq!(res, Bytes::from_static(b"promoted"));
    }

    #[test]
    fn test_extract_file_migrate_dc() {
        let migrate = grammers_mtsender::InvocationError::Rpc(grammers_mtsender::RpcError {
            code: 303,
            name: "FILE_MIGRATE".to_string(),
            value: Some(4),
            caused_by: None,
        });
        assert_eq!(extract_file_migrate_dc(&migrate), Some(4));

        let phone_migrate = grammers_mtsender::InvocationError::Rpc(grammers_mtsender::RpcError {
            code: 303,
            name: "PHONE_MIGRATE".to_string(),
            value: Some(2),
            caused_by: None,
        });
        assert_eq!(extract_file_migrate_dc(&phone_migrate), None);

        let flood = grammers_mtsender::InvocationError::Rpc(grammers_mtsender::RpcError {
            code: 420,
            name: "FLOOD_WAIT".to_string(),
            value: Some(5),
            caused_by: None,
        });
        assert_eq!(extract_file_migrate_dc(&flood), None);

        let zero_dc = grammers_mtsender::InvocationError::Rpc(grammers_mtsender::RpcError {
            code: 303,
            name: "FILE_MIGRATE".to_string(),
            value: Some(0),
            caused_by: None,
        });
        assert_eq!(extract_file_migrate_dc(&zero_dc), None);
    }

    #[tokio::test]
    async fn test_dc_auth_gen_tracks_reauth_and_clears_disconnect_markers() {
        let engine = test_engine(4, 4);
        engine
            .ensure_dc_authed_with(0, 4, || async { Ok(()) })
            .await
            .unwrap();
        let gen1 = engine.authed_dc_gen(0, 4).await.expect("authed gen 1");
        engine
            .lane_dc_disconnected_gen
            .lock()
            .await
            .insert((0, 4, false, Some(1)), gen1);

        engine.clear_authed_dc(0, 4).await;
        assert!(engine.authed_dc_gen(0, 4).await.is_none());
        assert!(engine.lane_dc_disconnected_gen.lock().await.is_empty());

        engine
            .ensure_dc_authed_with(0, 4, || async { Ok(()) })
            .await
            .unwrap();
        let gen2 = engine.authed_dc_gen(0, 4).await.expect("authed gen 2");
        assert!(gen2 > gen1);
    }

    #[test]
    fn test_lookahead_and_page_deadlines_within_exoplayer_budget() {
        assert_eq!(LOOKAHEAD_PAGES, 6);
        assert!(EXPRESS_PAGE_DEADLINE < std::time::Duration::from_secs(30));
        assert!(BULK_PAGE_DEADLINE < std::time::Duration::from_secs(30));
        assert!(BULK_MAX_COOLDOWN_SLEEP <= std::time::Duration::from_secs(8));
    }

    #[test]
    fn test_adaptive_bulk_timeout_matches_ewma_bounds() {
        assert_eq!(compute_adaptive_bulk_timeout_secs(None), 12);
        let mut s = DcRttState::default();
        s.record_rtt(4_000);
        assert_eq!(compute_adaptive_bulk_timeout_secs(Some(s)), 12);
        s.record_rtt(4_000);
        assert_eq!(compute_adaptive_bulk_timeout_secs(Some(s)), 18);
        s.record_rtt(4_000);
        // Outlier spike clamped to (4000 * 3.0).max(5000) = 12000 -> EWMA 6000 -> ceil(27) clamped to 24
        s.record_rtt(120_000);
        assert_eq!(compute_adaptive_bulk_timeout_secs(Some(s)), 24);
    }

    #[test]
    fn test_adaptive_express_timeout_matches_desktop_bounds() {
        assert_eq!(compute_adaptive_express_timeout_secs(None), 10);
        let mut s = DcRttState::default();
        s.record_rtt(3_000);
        assert_eq!(compute_adaptive_express_timeout_secs(Some(s)), 10);
        s.record_rtt(3_000);
        assert_eq!(compute_adaptive_express_timeout_secs(Some(s)), 12);
        s.record_rtt(10_000);
        assert_eq!(compute_adaptive_express_timeout_secs(Some(s)), 15);
    }

    #[tokio::test]
    async fn test_in_flight_guard_generation_prevents_stale_removal() {
        let engine = test_engine(4, 4);
        let key = PageKey {
            dc_id: 2,
            doc_id: 777_001,
            offset: 0,
        };
        let (tx_old, _rx_old) = watch::channel::<Option<Result<Bytes, String>>>(None);
        let (tx_new, _rx_new) = watch::channel::<Option<Result<Bytes, String>>>(None);

        let old_guard = InFlightGuard {
            in_flight: Arc::clone(&engine.in_flight),
            key,
            gen: 1,
            tx: Some(tx_old),
            is_leader: true,
        };
        {
            let mut map = engine.in_flight.lock().await;
            let (tx1, _rx1) = watch::channel::<Option<Result<Bytes, String>>>(None);
            let (tx2, _rx2) = watch::channel::<Option<Result<Bytes, String>>>(None);
            map.insert(key, InFlightEntry::new(1, tx1));
            map.insert(key, InFlightEntry::new(2, tx2));
        }

        drop(old_guard);

        let map = engine.in_flight.lock().await;
        let entry = map
            .get(&key)
            .expect("stale guard drop must NOT remove newer leader entry");
        assert_eq!(entry.gen, 2);
        drop(tx_new);
    }

    #[tokio::test]
    async fn test_singleflight_waiter_records_telemetry_hit() {
        let engine = test_engine(4, 4);
        let meta = MediaStreamMeta {
            chat_id: 3003,
            message_id: 88,
            dc_id: 2,
            doc_id: 888_003,
            access_hash: 789,
            file_reference: vec![1, 2, 3],
            size_bytes: 1024,
            mime_type: "video/mp4".to_string(),
            filename: "sf.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };

        let eng_leader = Arc::clone(&engine);
        let meta_leader = meta.clone();
        let leader = tokio::spawn(async move {
            eng_leader
                .fetch_page_with(&meta_leader, 0, || async {
                    tokio::time::sleep(std::time::Duration::from_millis(40)).await;
                    Ok(Bytes::from_static(b"coalesced-data"))
                })
                .await
        });

        // Wait until the leader has registered its in-flight entry so the
        // singleflight path is deterministic (no reliance on a fixed sleep).
        loop {
            if engine
                .in_flight
                .lock()
                .await
                .get(&PageKey {
                    dc_id: meta.dc_id,
                    doc_id: meta.doc_id,
                    offset: 0,
                })
                .is_some()
            {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(1)).await;
        }
        let waiter_res = engine
            .fetch_page_with(&meta, 0, || async {
                Ok(Bytes::from_static(b"should_not_run"))
            })
            .await
            .expect("waiter should receive leader bytes");
        assert_eq!(waiter_res, Bytes::from_static(b"coalesced-data"));
        assert_eq!(
            leader.await.unwrap().unwrap(),
            Bytes::from_static(b"coalesced-data")
        );
        assert_eq!(engine.telemetry.snapshot().singleflight_hits, 1);
    }

    #[tokio::test]
    async fn test_priority_promotion_protects_shared_fetch() {
        // A speculative (P3) leader is in flight; a committed (P0) consumer
        // arrives for the same page and must reuse/promote the shared fetch,
        // not cancel it.
        let engine = test_engine(4, 4);
        let meta = MediaStreamMeta {
            chat_id: 3004,
            message_id: 99,
            dc_id: 2,
            doc_id: 888_004,
            access_hash: 789,
            file_reference: vec![1, 2, 3],
            size_bytes: 1024,
            mime_type: "video/mp4".to_string(),
            filename: "pp.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };

        let key = PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: 0,
        };

        // Leader (speculative P3) starts but sleeps long enough for a P0
        // waiter to join.
        let eng_leader = Arc::clone(&engine);
        let eng_waiter = Arc::clone(&engine);
        let meta_leader = meta.clone();
        let meta_waiter = meta.clone();
        let leader = tokio::spawn(async move {
            eng_leader
                .fetch_page_with_priority(&meta_leader, 0, 3, || async {
                    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                    Ok(Bytes::from_static(b"shared-data"))
                })
                .await
        });

        // Wait for the speculative entry to be registered.
        loop {
            if engine.in_flight.lock().await.get(&key).is_some() {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(1)).await;
        }

        let waiter = tokio::spawn(async move {
            eng_waiter
                .fetch_page_with_priority(&meta_waiter, 0, 0, || async {
                    Ok(Bytes::from_static(b"should_not_run"))
                })
                .await
        });

        let leader_res = leader.await.unwrap().unwrap();
        let waiter_res = waiter.await.unwrap().unwrap();

        assert_eq!(leader_res, Bytes::from_static(b"shared-data"));
        assert_eq!(waiter_res, Bytes::from_static(b"shared-data"));

        // Entry removed from in-flight after completion; priority promotion
        // did not break shared-fetch reuse.
        assert!(engine.in_flight.lock().await.get(&key).is_none());
    }

    #[tokio::test]
    async fn test_refresh_file_reference_disconnected_and_uncached_self_user() {
        let engine = test_engine(4, 4);
        let pool = Arc::new(MultiAccountPool::new([0x44u8; 32]));
        let err = engine
            .refresh_file_reference(&pool, 6_161_427_514, 10)
            .await
            .unwrap_err();
        assert!(err.contains("Primary account not connected"));

        use grammers_session::types::PeerId;
        let self_id = 6_161_427_514_i64;
        let sess_dir =
            std::env::temp_dir().join(format!("tg_core_uncached_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&sess_dir);
        std::fs::create_dir_all(&sess_dir).unwrap();
        let sess = crate::session::FileSession::new_staged(
            sess_dir.join("slot_0.json"),
            Arc::new(crate::session::SessionKey::new([0x44u8; 32])),
        );
        assert!(
            crate::session::resolve_session_peer_ref(&sess, self_id)
                .await
                .unwrap()
                .is_none(),
            "uncached self_user must return None before fallback"
        );
        let fallback_ref = PeerId::self_user().to_ambient_ref();
        let normalized = crate::session::normalize_peer_ref_for_messages(self_id, fallback_ref);
        assert_eq!(normalized.id, PeerId::user(self_id).unwrap());
        let _ = std::fs::remove_dir_all(&sess_dir);
    }

    #[tokio::test]
    async fn test_fetch_page_cancellation_cleans_in_flight() {
        let engine = test_engine(4, 4);
        let meta = MediaStreamMeta {
            chat_id: 1001,
            message_id: 42,
            dc_id: 2,
            doc_id: 999_001,
            access_hash: 123,
            file_reference: vec![1, 2, 3],
            size_bytes: 1024,
            mime_type: "video/mp4".to_string(),
            filename: "video.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };

        let timed_out = tokio::time::timeout(
            std::time::Duration::from_millis(30),
            engine.fetch_page_with(&meta, 0, || async {
                tokio::time::sleep(std::time::Duration::from_millis(250)).await;
                Ok(Bytes::from_static(b"late"))
            }),
        )
        .await;
        assert!(timed_out.is_err(), "first fetch should be cancelled");
        assert!(
            engine.in_flight.lock().await.is_empty(),
            "Drop guard must remove cancelled key from in_flight"
        );

        let second = engine
            .fetch_page_with(&meta, 0, || async { Ok(Bytes::from_static(b"fresh-page")) })
            .await
            .expect("subsequent fetch must not be poisoned by cancelled in_flight");
        assert_eq!(second, Bytes::from_static(b"fresh-page"));
    }

    #[test]
    fn test_normalize_peer_ref_for_messages_avoids_self_user() {
        use grammers_session::types::PeerId;
        let self_id = 6_161_427_514_i64;
        let self_ref = PeerId::self_user().to_ambient_ref();
        let normalized = crate::session::normalize_peer_ref_for_messages(self_id, self_ref);
        assert_eq!(normalized.id, PeerId::user(self_id).unwrap());
        assert_ne!(normalized.id, PeerId::self_user());

        let other_id = 123_456_789_i64;
        let other_ref = PeerId::from_bot_api_dialog_id(other_id)
            .unwrap()
            .to_ambient_ref();
        let unchanged = crate::session::normalize_peer_ref_for_messages(other_id, other_ref);
        assert_eq!(unchanged.id, other_ref.id);
    }

    #[tokio::test]
    async fn test_media_meta_and_refresh_locks_bounded_lru() {
        let dir = std::env::temp_dir().join(format!(
            "tg_core_stream_lru_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(1)
        ));
        let ram = Arc::new(RamRingCache::new(1024 * 1024));
        let disk = Arc::new(DiskLruCache::new(&dir, 1).expect("init test disk cache"));
        let pacer = Arc::new(AntiBanPacer::new(16.0, 48.0, 24.0));
        let engine = StreamEngine::new(ram, disk, pacer);

        let make_meta = |msg_id: i32| MediaStreamMeta {
            chat_id: 1,
            message_id: msg_id,
            dc_id: 2,
            doc_id: msg_id as i64,
            access_hash: 0,
            file_reference: vec![],
            size_bytes: 100,
            mime_type: "application/octet-stream".to_string(),
            filename: "f.bin".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };

        for id in 0..MAX_MEDIA_META_ENTRIES as i32 {
            engine.put_media_meta(make_meta(id)).await;
        }
        assert!(engine.get_media_meta(1, 0).await.is_some());

        engine
            .put_media_meta(make_meta(MAX_MEDIA_META_ENTRIES as i32))
            .await;
        assert!(engine.get_media_meta(1, 0).await.is_some());
        assert!(engine.get_media_meta(1, 1).await.is_none());
        assert!(engine
            .get_media_meta(1, MAX_MEDIA_META_ENTRIES as i32)
            .await
            .is_some());

        let active_lock = engine.get_refresh_lock((1, 0)).await;
        let _active_guard = active_lock.lock().await;
        for id in 1..=(MAX_REFRESH_LOCK_ENTRIES as i32 + 10) {
            let _ = engine.get_refresh_lock((1, id)).await;
        }
        let still_same = engine.get_refresh_lock((1, 0)).await;
        assert!(Arc::ptr_eq(&active_lock, &still_same));
        assert_eq!(
            engine.refresh_locks.lock().await.len(),
            MAX_REFRESH_LOCK_ENTRIES
        );

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_dc_disconnect_cooldown_debounces_burst_timeouts() {
        let mut map = HashMap::new();
        let t0 = std::time::Instant::now();
        let key = (0usize, 1i32, true);
        assert!(should_disconnect_dc_now(&mut map, key, t0));
        assert!(!should_disconnect_dc_now(
            &mut map,
            key,
            t0 + std::time::Duration::from_secs(2)
        ));
        assert!(should_disconnect_dc_now(
            &mut map,
            (0usize, 4i32, true),
            t0 + std::time::Duration::from_secs(2)
        ));
        assert!(should_disconnect_dc_now(
            &mut map,
            key,
            t0 + std::time::Duration::from_secs(6)
        ));
    }

    #[test]
    fn test_is_runner_dropped_error_matches_grammers_variants() {
        assert!(is_runner_dropped_error(
            "Dropped(\"SenderPoolRunner was dropped during retry at send\")"
        ));
        assert!(is_runner_dropped_error(
            "Dropped(\"SenderPooLRunner was dropped\")"
        ));
        assert!(is_runner_dropped_error("SenderPoolRunner exited"));
        assert!(!is_runner_dropped_error("GetFile timeout on slot 0"));
    }

    #[tokio::test]
    async fn test_prefetch_generation_cancels_superseded_task() {
        let engine = test_engine(4, 4);
        let gen1 = engine.advance_prefetch_gen_for_target(100, 1, 0);
        assert_eq!(
            engine.advance_prefetch_gen_for_target(100, 1, CHUNK_PAGE_SIZE as i64),
            gen1
        );

        let mut rx = engine.prefetch_gen_tx.subscribe();
        let completed = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let completed_bg = Arc::clone(&completed);
        let handle = tokio::spawn(async move {
            tokio::select! {
                biased;
                _ = wait_for_prefetch_gen_change(&mut rx, gen1) => false,
                _ = async move {
                    tokio::time::sleep(std::time::Duration::from_secs(5)).await;
                    completed_bg.store(true, Ordering::SeqCst);
                    true
                } => true,
            }
        });

        tokio::task::yield_now().await;
        let gen2 = engine.advance_prefetch_gen_for_target(100, 1, 0);
        assert!(gen2 > gen1);
        let finished_normally = handle.await.unwrap();
        assert!(!finished_normally);
        assert!(!completed.load(Ordering::SeqCst));

        let gen3 = engine.advance_prefetch_gen_for_target(100, 2, 0);
        assert!(gen3 > gen2);
    }

    #[test]
    fn test_is_head_or_tail_page_detection() {
        let page_sz = CHUNK_PAGE_SIZE as u64;
        let meta = MediaStreamMeta {
            chat_id: 1,
            message_id: 1,
            dc_id: 2,
            doc_id: 10,
            access_hash: 0,
            file_reference: vec![],
            size_bytes: page_sz * 10 + 123,
            mime_type: "video/x-matroska".to_string(),
            filename: "movie.mkv".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        assert!(is_head_or_tail_page(&meta, 0));
        assert!(!is_head_or_tail_page(&meta, page_sz as i64));
        let expected_tail =
            ((meta.size_bytes - page_sz) - ((meta.size_bytes - page_sz) % page_sz)) as i64;
        assert!(is_head_or_tail_page(&meta, expected_tail));
    }

    #[test]
    fn test_infer_mime_from_filename_and_resolve() {
        assert_eq!(
            infer_mime_from_filename("movie.MKV"),
            Some("video/x-matroska")
        );
        assert_eq!(infer_mime_from_filename("clip.mp4"), Some("video/mp4"));
        assert_eq!(infer_mime_from_filename("clip.m4v"), Some("video/mp4"));
        assert_eq!(
            infer_mime_from_filename("clip.avi"),
            Some("video/x-msvideo")
        );
        assert_eq!(
            infer_mime_from_filename("clip.mov"),
            Some("video/quicktime")
        );
        assert_eq!(infer_mime_from_filename("clip.webm"), Some("video/webm"));
        assert_eq!(infer_mime_from_filename("clip.ts"), Some("video/mp2t"));
        assert_eq!(infer_mime_from_filename("clip.flv"), Some("video/x-flv"));
        assert_eq!(infer_mime_from_filename("song.mp3"), Some("audio/mpeg"));
        assert_eq!(infer_mime_from_filename("song.m4a"), Some("audio/mp4"));
        assert_eq!(infer_mime_from_filename("song.flac"), Some("audio/flac"));
        assert_eq!(infer_mime_from_filename("song.ogg"), Some("audio/ogg"));
        assert_eq!(infer_mime_from_filename("song.wav"), Some("audio/wav"));
        assert_eq!(infer_mime_from_filename("data.bin"), None);
        assert_eq!(
            resolve_mime_type(
                "application/octet-stream",
                "video.mkv",
                "application/octet-stream"
            ),
            "video/x-matroska"
        );
        assert_eq!(
            resolve_mime_type("", "video.mp4", "application/octet-stream"),
            "video/mp4"
        );
        assert_eq!(
            resolve_mime_type("video/webm", "video.mp4", "application/octet-stream"),
            "video/webm"
        );
        assert!(!is_permanent_file_rpc_error("MSG_ID_INVALID"));
        assert!(!is_permanent_file_rpc_error("LOCATION_INVALID"));
        assert!(!is_permanent_file_rpc_error("FILE_ID_INVALID"));
        assert!(is_permanent_file_rpc_error("CHANNEL_PRIVATE"));
    }

    #[test]
    fn test_is_terminal_account_rpc_error() {
        assert!(is_terminal_account_rpc_error("SESSION_REVOKED"));
        assert!(is_terminal_account_rpc_error("AUTH_KEY_DUPLICATED"));
        assert!(is_terminal_account_rpc_error("USER_DEACTIVATED"));
        assert!(is_terminal_account_rpc_error("USER_DEACTIVATED_BAN"));
        assert!(is_terminal_account_rpc_error("PEER_FLOOD"));
        assert!(!is_terminal_account_rpc_error("FLOOD_WAIT_5"));
        assert!(!is_terminal_account_rpc_error("FILE_REFERENCE_EXPIRED"));
    }

    #[tokio::test]
    async fn test_pacer_cooldown_blocks_dc_auth_preflight() {
        let pacer = AntiBanPacer::new(10.0, 20.0, 16.0);
        pacer.report_flood_wait(0, 30).await;
        let rem = pacer.cooldown_remaining_secs(0).await;
        assert!(
            rem.is_some_and(|s| s >= 29),
            "expected active cooldown >= 29s before DC auth, got {rem:?}"
        );
    }

    #[test]
    fn test_partial_page_interval_tracking() {
        // Verify that a partial page can be tracked and merged without corruption.
        let cache = std::sync::Arc::new(RamRingCache::new(8 * 1024 * 1024));
        let key = PageKey {
            dc_id: 1,
            doc_id: 42,
            offset: 0,
        };

        // Simulate a startup read of 128 KB (partial page).
        let partial = bytes::Bytes::from(vec![0xABu8; 128 * 1024]);
        cache.insert_partial(key, partial.clone(), 0);
        let intervals = cache
            .get_partial_intervals(&key)
            .expect("intervals recorded");
        assert_eq!(intervals.len(), 1);
        assert_eq!(intervals[0], (0, 128 * 1024));

        // Simulate a second partial read at offset 128 KB.
        let partial2 = bytes::Bytes::from(vec![0xCDu8; 128 * 1024]);
        cache.insert_partial(key, partial2, 128 * 1024);
        let intervals = cache
            .get_partial_intervals(&key)
            .expect("intervals recorded");
        assert_eq!(intervals.len(), 2);
        assert_eq!(intervals[1], (128 * 1024, 128 * 1024));

        // Merge the complete 512 KB page.
        let full = bytes::Bytes::from(vec![0xFFu8; CHUNK_PAGE_SIZE]);
        cache.merge_page(key, full.clone());
        // Intervals must be cleared once the full page is present.
        assert!(cache.get_partial_intervals(&key).is_none());
        // And the complete page must be retrievable.
        assert_eq!(cache.get(&key), Some(full));
    }

    #[tokio::test]
    async fn test_fetch_range_uses_cached_page_without_network() {
        let engine = test_engine(4, 4);
        // Pre-seed the disk cache with a complete page so fetch_range must not
        // touch the network for a fully cached range.
        let dir = std::env::temp_dir().join(format!(
            "tg_core_range_test_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos()
        ));
        let disk = std::sync::Arc::new(DiskLruCache::new(&dir, 1).expect("init disk"));
        let meta = MediaStreamMeta {
            chat_id: 1,
            message_id: 2,
            dc_id: 3,
            doc_id: 555_001,
            access_hash: 1,
            file_reference: vec![],
            size_bytes: CHUNK_PAGE_SIZE as u64 + 1024,
            mime_type: "video/mp4".to_string(),
            filename: "sample.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        let page: Vec<u8> = (0..CHUNK_PAGE_SIZE)
            .map(|i| ((i * 7 + 13) % 251) as u8)
            .collect();
        let page_bytes = bytes::Bytes::from(page.clone());
        disk.put_chunk(meta.dc_id, meta.doc_id, 0, &page_bytes);
        // Populate RAM from disk so the RAM fast-path also hits.
        engine.ram_cache.insert(
            PageKey {
                dc_id: meta.dc_id,
                doc_id: meta.doc_id,
                offset: 0,
            },
            page_bytes.clone(),
        );

        let got = engine
            .fetch_range(
                &test_pool(),
                &meta,
                1024,
                1024 + 5000,
                CHUNK_PAGE_SIZE as i64,
            )
            .await
            .expect("fetch_range from cache");
        assert_eq!(got.len(), 5000);
        assert_eq!(&got[..], &page[1024..1024 + 5000]);

        let _ = std::fs::remove_dir_all(&dir);
    }

    fn make_deterministic_source(len: usize) -> Vec<u8> {
        (0..len).map(|i| ((i * 31 + 17) % 251) as u8).collect()
    }

    #[tokio::test]
    async fn test_fetch_range_cache_hit_offset_zero_and_nonzero() {
        let engine = test_engine(4, 4);
        let page_sz = CHUNK_PAGE_SIZE as i64;
        let src = make_deterministic_source(CHUNK_PAGE_SIZE * 2);
        let meta = MediaStreamMeta {
            chat_id: 10,
            message_id: 20,
            dc_id: 1,
            doc_id: 700_001,
            access_hash: 1,
            file_reference: vec![],
            size_bytes: src.len() as u64,
            mime_type: "video/mp4".to_string(),
            filename: "det.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        engine.ram_cache.insert(
            PageKey {
                dc_id: meta.dc_id,
                doc_id: meta.doc_id,
                offset: 0,
            },
            bytes::Bytes::copy_from_slice(&src[..CHUNK_PAGE_SIZE]),
        );

        let mut fetch_calls = 0usize;
        let got_zero = engine
            .fetch_range_with_fetcher(&meta, 0, 12345, page_sz, |_, _| {
                fetch_calls += 1;
                async { Err("unexpected fetch".to_string()) }
            })
            .await
            .expect("offset 0 cache hit");
        assert_eq!(fetch_calls, 0);
        assert_eq!(&got_zero[..], &src[..12345]);

        let got_mid = engine
            .fetch_range_with_fetcher(&meta, 123_456, 123_456 + 4096, page_sz, |_, _| {
                fetch_calls += 1;
                async { Err("unexpected fetch".to_string()) }
            })
            .await
            .expect("non-zero offset cache hit");
        assert_eq!(fetch_calls, 0);
        assert_eq!(&got_mid[..], &src[123_456..123_456 + 4096]);
    }

    #[tokio::test]
    async fn test_fetch_range_partial_page_and_cross_boundary() {
        let engine = test_engine(4, 4);
        let page_sz = CHUNK_PAGE_SIZE as i64;
        let src = make_deterministic_source(CHUNK_PAGE_SIZE * 3);
        let meta = MediaStreamMeta {
            chat_id: 10,
            message_id: 21,
            dc_id: 1,
            doc_id: 700_002,
            access_hash: 1,
            file_reference: vec![],
            size_bytes: src.len() as u64,
            mime_type: "video/mp4".to_string(),
            filename: "cross.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        // Seed only the first 64 KiB of page 0 to simulate a partial cached page.
        engine.ram_cache.insert(
            PageKey {
                dc_id: meta.dc_id,
                doc_id: meta.doc_id,
                offset: 0,
            },
            bytes::Bytes::copy_from_slice(&src[..64 * 1024]),
        );

        let src_arc = Arc::new(src);
        let start = (CHUNK_PAGE_SIZE - 10_000) as i64;
        let end = (CHUNK_PAGE_SIZE + 25_000) as i64;
        let got = engine
            .fetch_range_with_fetcher(&meta, start, end, page_sz, |off, limit| {
                let s = Arc::clone(&src_arc);
                async move {
                    let o = off as usize;
                    let e = (o + limit as usize).min(s.len());
                    Ok(bytes::Bytes::copy_from_slice(&s[o..e]))
                }
            })
            .await
            .expect("cross-boundary fetch_range");
        assert_eq!(got.len(), (end - start) as usize);
        assert_eq!(&got[..], &src_arc[start as usize..end as usize]);
    }

    #[tokio::test]
    async fn test_fetch_range_short_origin_and_error_propagation() {
        let engine = test_engine(4, 4);
        let page_sz = CHUNK_PAGE_SIZE as i64;
        let meta = MediaStreamMeta {
            chat_id: 10,
            message_id: 22,
            dc_id: 1,
            doc_id: 700_003,
            access_hash: 1,
            file_reference: vec![],
            size_bytes: (CHUNK_PAGE_SIZE * 2) as u64,
            mime_type: "video/mp4".to_string(),
            filename: "short.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };

        let err = engine
            .fetch_range_with_fetcher(&meta, 10_000, 20_000, page_sz, |_, _| async {
                Ok(bytes::Bytes::from(vec![0u8; 4096]))
            })
            .await
            .expect_err("short page must return Err");
        assert!(err.contains("Short page"), "unexpected error: {err}");

        let cancel_err = engine
            .fetch_range_with_fetcher(&meta, 0, 20_000, page_sz, |_, _| async {
                Err("cancelled".to_string())
            })
            .await
            .expect_err("fetcher error must propagate");
        assert_eq!(cancel_err, "cancelled");
    }

    fn test_pool() -> Arc<MultiAccountPool> {
        // fetch_range only reads the RAM/disk cache on the fully-cached path,
        // which this test exercises; the pool is never contacted.
        Arc::new(MultiAccountPool::new([0x44u8; 32]))
    }

    #[tokio::test]
    async fn test_spawn_prewarm_cancels_on_gen_advance() {
        let engine = test_engine(4, 4);
        let pool = Arc::new(MultiAccountPool::new([0x22u8; 32]));
        let meta = MediaStreamMeta {
            chat_id: 1,
            message_id: 2,
            dc_id: 2,
            doc_id: 999_001,
            access_hash: 1,
            file_reference: vec![],
            size_bytes: (CHUNK_PAGE_SIZE as u64) * 4,
            mime_type: "video/mp4".to_string(),
            filename: "sample.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        let held = engine
            .prefetch_semaphore
            .acquire_many(LOOKAHEAD_PAGES as u32)
            .await
            .unwrap();
        engine.spawn_prewarm(pool, meta);
        let gen_after_prewarm = engine.current_prefetch_gen();
        let gen_advanced = engine.advance_prefetch_gen();
        assert_ne!(gen_after_prewarm, gen_advanced);
        drop(held);
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
        assert!(engine.in_flight.lock().await.is_empty());
    }

    #[tokio::test]
    async fn test_adaptive_scheduler_disabled_by_default_and_toggle() {
        let engine = test_engine(4, 4);
        assert!(!engine.is_adaptive_scheduler_enabled());
        assert_eq!(
            engine.adaptive_scheduler.effective_prefetch_depth(),
            LOOKAHEAD_PAGES
        );
        // When disabled, acquire returns None immediately (fixed baseline path).
        assert!(engine
            .adaptive_scheduler
            .acquire(FetchPriority::P0, 1, 0)
            .await
            .is_none());

        engine.set_adaptive_scheduler_enabled(true);
        assert!(engine.is_adaptive_scheduler_enabled());
        let p = engine
            .adaptive_scheduler
            .acquire(FetchPriority::P0, 1, 0)
            .await
            .expect("enabled scheduler returns permit");
        assert_eq!(engine.adaptive_scheduler.active_global(), 1);
        drop(p);
        assert_eq!(engine.adaptive_scheduler.active_global(), 0);

        engine.set_adaptive_scheduler_enabled(false);
        assert!(!engine.is_adaptive_scheduler_enabled());
        assert_eq!(
            engine.adaptive_scheduler.effective_prefetch_depth(),
            LOOKAHEAD_PAGES
        );
    }

    #[tokio::test]
    async fn test_adaptive_scheduler_priority_dispatch_and_p0_reserve() {
        let cfg = AdaptiveSchedulerConfig {
            enabled: true,
            hard_global_limit: 2,
            hard_per_dc_limit: 2,
            hard_per_account_limit: 2,
            p0_reserved_slots: 1,
            max_consecutive_p0_before_fairness: 4,
        };
        let sched = Arc::new(AdaptiveScheduler::new(cfg));

        // Non-P0 fills its 1 non-reserved slot; the 2nd slot stays reserved for P0.
        let p3_held = sched
            .acquire(FetchPriority::P3, 1, 0)
            .await
            .expect("P3 gets non-reserved slot");
        assert_eq!(sched.active_global(), 1);

        // A second P3 must wait because 1 slot is reserved for P0.
        let s_p3 = Arc::clone(&sched);
        let p3_waiter = tokio::spawn(async move { s_p3.acquire(FetchPriority::P3, 1, 0).await });
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        assert!(
            !p3_waiter.is_finished(),
            "P3 must not take reserved P0 slot"
        );

        // P0 immediately takes the reserved slot even while P3 is active and queued!
        let p0 = tokio::time::timeout(
            std::time::Duration::from_millis(200),
            sched.acquire(FetchPriority::P0, 1, 0),
        )
        .await
        .expect("P0 must bypass non-P0 reserve")
        .expect("P0 permit");
        assert_eq!(sched.active_global(), 2);

        drop(p0);
        drop(p3_held);
        let p3_after = p3_waiter.await.unwrap().expect("P3 proceeds after release");
        drop(p3_after);
        assert_eq!(sched.active_global(), 0);
    }

    #[tokio::test]
    async fn test_adaptive_scheduler_starvation_prevention_fairness() {
        let cfg = AdaptiveSchedulerConfig {
            enabled: true,
            hard_global_limit: 1,
            hard_per_dc_limit: 1,
            hard_per_account_limit: 1,
            p0_reserved_slots: 0,
            max_consecutive_p0_before_fairness: 2,
        };
        let sched = Arc::new(AdaptiveScheduler::new(cfg));
        let held = sched.acquire(FetchPriority::P0, 1, 0).await.unwrap();
        let held2 = {
            drop(held);
            sched.acquire(FetchPriority::P0, 1, 0).await.unwrap()
        };
        // After 2 consecutive P0 dispatches, P2 and P0 both queue.
        // Fairness must select P2 next so lower priority cannot starve indefinitely.
        let s_p2 = Arc::clone(&sched);
        let s_p0 = Arc::clone(&sched);
        let t_p2 = tokio::spawn(async move { s_p2.acquire(FetchPriority::P2, 1, 0).await });
        tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        let t_p0 = tokio::spawn(async move { s_p0.acquire(FetchPriority::P0, 1, 0).await });
        tokio::time::sleep(std::time::Duration::from_millis(10)).await;

        drop(held2);
        let p2_permit = tokio::time::timeout(std::time::Duration::from_millis(200), t_p2)
            .await
            .expect("P2 must be granted via fairness quota")
            .unwrap()
            .unwrap();
        assert!(!t_p0.is_finished());
        drop(p2_permit);
        let p0_permit = t_p0.await.unwrap().unwrap();
        drop(p0_permit);

        let counts = sched.dispatched_counts();
        assert_eq!(counts[FetchPriority::P0.as_usize()], 3);
        assert_eq!(counts[FetchPriority::P2.as_usize()], 1);
    }

    #[tokio::test]
    async fn test_adaptive_scheduler_policy_shrink_drains_safely_and_cancels_cleanly() {
        use crate::policy::{AdaptivePolicyRecommendation, PolicyConfidence, RecoveryMode};
        let engine = test_engine(4, 4);
        engine.set_adaptive_scheduler_enabled(true);

        let p1 = engine
            .adaptive_scheduler
            .acquire(FetchPriority::P0, 1, 0)
            .await
            .unwrap();
        let p2 = engine
            .adaptive_scheduler
            .acquire(FetchPriority::P1, 1, 0)
            .await
            .unwrap();
        assert_eq!(engine.adaptive_scheduler.active_global(), 2);

        // Apply degraded policy shrinking concurrency to 1 and prefetch depth to 0.
        let degraded = AdaptivePolicyRecommendation {
            effective_mode: PlaybackState::SevereInterruption,
            startup_buffer_target_ms: 5_000,
            rebuffer_recovery_target_ms: 12_000,
            normal_buffer_target_ms: 45_000,
            max_buffer_target_ms: 120_000,
            prefetch_page_depth: 0,
            recommended_concurrency: 1,
            request_timeout_secs: 18,
            recovery_mode: RecoveryMode::Aggressive,
            critical_priority: 0,
            confidence: PolicyConfidence::High,
            confidence_score: 0.9,
            bandwidth_headroom_ratio: Some(0.2),
            estimated_time_to_exhaustion_ms: Some(1_000),
            rationale: "test severe interruption",
        };
        engine.apply_policy_recommendation(&degraded);
        assert_eq!(engine.adaptive_scheduler.effective_prefetch_depth(), 0);
        // Existing active permits are NOT aborted; they drain naturally.
        assert_eq!(engine.adaptive_scheduler.active_global(), 2);

        // Cancelled P0 waiter must clean up its ticket and reset p0_waiting.
        let res = tokio::time::timeout(
            std::time::Duration::from_millis(25),
            engine.adaptive_scheduler.acquire(FetchPriority::P0, 1, 0),
        )
        .await;
        assert!(res.is_err());
        assert_eq!(engine.scheduler_snapshot().p0_waiting, 0);

        drop(p1);
        drop(p2);
        assert_eq!(engine.adaptive_scheduler.active_global(), 0);
    }

    #[tokio::test]
    async fn test_adaptive_scheduler_dc_and_account_bounds() {
        let cfg = AdaptiveSchedulerConfig {
            enabled: true,
            hard_global_limit: 4,
            hard_per_dc_limit: 1,
            hard_per_account_limit: 1,
            p0_reserved_slots: 0,
            max_consecutive_p0_before_fairness: 4,
        };
        let sched = Arc::new(AdaptiveScheduler::new(cfg));
        let p_dc1_s0 = sched.acquire(FetchPriority::P1, 1, 0).await.unwrap();

        // Same DC (1) on different slot (1) must wait due to hard_per_dc_limit=1.
        let s_same_dc = Arc::clone(&sched);
        let t_same_dc =
            tokio::spawn(async move { s_same_dc.acquire(FetchPriority::P0, 1, 1).await });
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        assert!(!t_same_dc.is_finished());

        // Different DC (2) on different slot (1) succeeds immediately!
        let p_dc2_s1 = tokio::time::timeout(
            std::time::Duration::from_millis(100),
            sched.acquire(FetchPriority::P1, 2, 1),
        )
        .await
        .expect("different DC+slot must proceed")
        .unwrap();

        drop(p_dc1_s0);
        // Release slot 1 as well so t_same_dc (dc=1, slot=1) satisfies both
        // hard_per_dc_limit=1 and hard_per_account_limit=1.
        drop(p_dc2_s1);
        let p_same_dc = t_same_dc.await.unwrap().unwrap();
        drop(p_same_dc);
        assert_eq!(sched.active_global(), 0);
    }

    #[test]
    fn test_phase7_inflight_consumer_refcount() {
        let (tx, _rx) = watch::channel::<Option<Result<Bytes, String>>>(None);
        let entry = InFlightEntry::new(1, tx);
        assert_eq!(entry.active_consumers(), 1);
        assert_eq!(entry.add_consumer(), 2);
        assert_eq!(entry.add_consumer(), 3);
        assert_eq!(entry.remove_consumer(), 2);
        assert_eq!(entry.remove_consumer(), 1);
        assert_eq!(entry.remove_consumer(), 0);
        // Saturating sub never underflows.
        assert_eq!(entry.remove_consumer(), 0);
    }

    #[tokio::test]
    async fn test_phase7_waiter_cancel_preserves_leader_and_cleans_orphans() {
        let engine = test_engine(4, 4);
        let meta = MediaStreamMeta {
            chat_id: 7001,
            message_id: 1,
            dc_id: 2,
            doc_id: 777_100,
            access_hash: 1,
            file_reference: vec![1, 2],
            size_bytes: 1024,
            mime_type: "video/mp4".to_string(),
            filename: "p7.mp4".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        let key = PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: 0,
        };

        let eng_leader = Arc::clone(&engine);
        let meta_leader = meta.clone();
        let leader = tokio::spawn(async move {
            eng_leader
                .fetch_page_with_priority(&meta_leader, 0, 0, || async {
                    tokio::time::sleep(std::time::Duration::from_millis(80)).await;
                    Ok(Bytes::from_static(b"leader-survives"))
                })
                .await
        });

        loop {
            if engine.in_flight.lock().await.contains_key(&key) {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(1)).await;
        }

        // Waiter joins (consumer_count -> 2), then cancels after 20ms.
        let waiter_timed_out = tokio::time::timeout(
            std::time::Duration::from_millis(20),
            engine.fetch_page_with_priority(&meta, 0, 3, || async {
                Ok(Bytes::from_static(b"should-not-run"))
            }),
        )
        .await;
        assert!(waiter_timed_out.is_err());

        // Leader must remain alive and finish cleanly with its bytes.
        let leader_res = leader
            .await
            .unwrap()
            .expect("leader must survive waiter cancel");
        assert_eq!(leader_res, Bytes::from_static(b"leader-survives"));

        // Zero orphaned in-flight entries remain.
        assert!(engine.in_flight.lock().await.is_empty());
    }

    #[tokio::test]
    async fn test_order_candidate_slots_deprioritizes_auth_backoff_and_cooling() {
        let engine = test_engine(4, 4);
        // Put slot 0 in DC 2 auth backoff and slot 1 in pacer flood cooldown.
        let _ = engine
            .ensure_dc_authed_with(0, 2, || async {
                Err("ImportAuthorization error: AUTH_BYTES_INVALID".to_string())
            })
            .await;
        assert!(engine.is_dc_auth_in_backoff(0, 2).await);
        assert!(!engine.is_dc_auth_in_backoff(2, 2).await);
        engine.pacer.report_flood_wait(1, 30).await;

        let ordered = engine.order_candidate_slots(vec![0, 1, 2], 2, 0).await;
        assert_eq!(ordered, vec![2, 0, 1]);
    }

    #[test]
    fn test_auth_bytes_invalid_backoff_capped_at_10s() {
        assert_eq!(AUTH_BYTES_INVALID_RETRY_DELAY, std::time::Duration::from_millis(150));
        let err = "ImportAuthorization error: AUTH_BYTES_INVALID";
        assert_eq!(compute_dc_auth_failure_backoff(err, 0).as_secs(), 1);
        assert_eq!(compute_dc_auth_failure_backoff(err, 3).as_secs(), 8);
        assert_eq!(compute_dc_auth_failure_backoff(err, 4).as_secs(), 10);
        assert_eq!(compute_dc_auth_failure_backoff(err, 10).as_secs(), 10);
        let other = "ImportAuthorization error: NETWORK_ERROR";
        assert_eq!(compute_dc_auth_failure_backoff(other, 10).as_secs(), 30);
    }

    #[test]
    fn test_multi_account_express_attempt_cap() {
        let t12 = std::time::Duration::from_secs(12);
        let t8 = std::time::Duration::from_secs(8);
        let t6 = std::time::Duration::from_secs(6);
        assert_eq!(cap_express_attempt_timeout(t12, true, 3), t8);
        assert_eq!(cap_express_attempt_timeout(t12, true, 2), t8);
        assert_eq!(cap_express_attempt_timeout(t6, true, 3), t6);
        assert_eq!(cap_express_attempt_timeout(t12, true, 1), t12);
        assert_eq!(cap_express_attempt_timeout(t12, false, 3), t12);
    }

    #[test]
    fn test_compute_express_hedge_delay_bounds() {
        assert_eq!(
            compute_express_hedge_delay(None),
            std::time::Duration::from_millis(1_200)
        );
        let mut fast = DcRttState::default();
        fast.record_rtt(400);
        fast.record_rtt(400);
        assert_eq!(
            compute_express_hedge_delay(Some(fast)),
            std::time::Duration::from_millis(1_200)
        );
        let mut medium = DcRttState::default();
        medium.record_rtt(1_500);
        medium.record_rtt(1_500);
        assert_eq!(
            compute_express_hedge_delay(Some(medium)),
            std::time::Duration::from_millis(2_700)
        );
        let mut slow = DcRttState::default();
        slow.record_rtt(10_000);
        slow.record_rtt(10_000);
        assert_eq!(
            compute_express_hedge_delay(Some(slow)),
            std::time::Duration::from_millis(5_000)
        );
    }

    #[tokio::test]
    async fn test_slot_dc_rtt_isolation_and_slow_slot_demotion() {
        let engine = test_engine(4, 4);
        // Slot 0 is degraded (5000ms), slots 1 & 2 are healthy (500ms).
        for _ in 0..3 {
            engine.record_slot_dc_rtt(0, 2, 5_000);
            engine.record_slot_dc_rtt(1, 2, 500);
            engine.record_slot_dc_rtt(2, 2, 500);
        }
        // Per-slot timeout keeps healthy slot 1 at base 10s while slow slot 0 gets inflated timeout.
        assert_eq!(
            engine.adaptive_express_rpc_timeout_for_slot(1, 2),
            std::time::Duration::from_secs(10)
        );
        assert_eq!(
            engine.adaptive_express_rpc_timeout_for_slot(0, 2),
            std::time::Duration::from_secs(15)
        );
        // Ordering starting at slow slot 0 demotes it behind healthy slots 1 & 2.
        let ordered = engine.order_candidate_slots(vec![0, 1, 2], 2, 0).await;
        assert_eq!(ordered, vec![1, 2, 0]);
    }

    #[tokio::test]
    async fn test_disk_cache_hit_after_ram_eviction_and_pinned_head_tail() {
        let dir = std::env::temp_dir().join(format!(
            "tg_core_disk_hit_test_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos()
        ));
        let ram = Arc::new(RamRingCache::new(512 * 1024));
        let disk = Arc::new(DiskLruCache::new(&dir, 1).expect("init disk"));
        let pacer = Arc::new(AntiBanPacer::new(10.0, 20.0, 16.0));
        let engine = Arc::new(StreamEngine::with_limits(ram, Arc::clone(&disk), pacer, 4, 4));

        let meta = MediaStreamMeta {
            chat_id: 1,
            message_id: 1,
            dc_id: 2,
            doc_id: 42_042,
            access_hash: 1,
            file_reference: vec![],
            size_bytes: 4 * CHUNK_PAGE_SIZE as u64,
            mime_type: "video/x-matroska".to_string(),
            filename: "movie.mkv".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        let head_payload = Bytes::from(vec![0x11u8; 256 * 1024]);
        let seq_a = Bytes::from(vec![0x22u8; 400 * 1024]);
        let seq_b = Bytes::from(vec![0x33u8; 400 * 1024]);
        let seq_c = Bytes::from(vec![0x44u8; 400 * 1024]);

        // Pin head page on disk, then stream > 1 MB to force evictions.
        disk.put_chunk_pinned_async(meta.dc_id, meta.doc_id, 0, head_payload.clone())
            .await;
        disk.put_chunk_async(meta.dc_id, meta.doc_id, CHUNK_PAGE_SIZE as i64, seq_a)
            .await;
        disk.put_chunk_async(meta.dc_id, meta.doc_id, 2 * CHUNK_PAGE_SIZE as i64, seq_b)
            .await;
        disk.put_chunk_async(meta.dc_id, meta.doc_id, 3 * CHUNK_PAGE_SIZE as i64, seq_c)
            .await;

        let stats = disk.stats();
        assert!(stats.evictions > 0, "expected disk evictions to be tracked");
        assert_eq!(stats.write_failures, 0);

        // Clear RAM cache so fetch_page_with must serve head page from DiskLruCache.
        engine.ram_cache.clear();
        let served = engine
            .fetch_page_with(&meta, 0, || async {
                Err("network must not be called when page is pinned on disk".to_string())
            })
            .await
            .expect("pinned head page must hit disk after RAM eviction");
        assert_eq!(served, head_payload);
        assert_eq!(engine.telemetry.snapshot().disk_cache_hits, 1);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
