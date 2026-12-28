//! Phase 13 — Resume-First Cache & Identity Integration Tests (Host/Mock).
//!
//! Verifies mid-file resume hits warm disk cache directly without fetching
//! earlier pages from offset 0, preserves valid cached pages across
//! file-reference refresh, and respects account-scoped CacheIdentity.

use bytes::Bytes;
use std::sync::Arc;
use tg_core::cache::{CacheIdentity, DiskLruCache, PageKey, RamRingCache, CHUNK_PAGE_SIZE};
use tg_core::safety::AntiBanPacer;
use tg_core::stream::{MediaStreamMeta, StreamEngine};
use tg_core::telemetry::TelemetryStore;

#[tokio::test]
async fn test_phase13_resume_mid_file_cold_ram_warm_disk_skips_beginning() {
    let dir = std::env::temp_dir().join(format!(
        "tg_core_p13_resume_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let ram = Arc::new(RamRingCache::new(4 * 1024 * 1024));
    let disk = Arc::new(DiskLruCache::new(&dir, 8).expect("disk cache"));
    let pacer = Arc::new(AntiBanPacer::new(10.0, 20.0, 16.0));
    let telemetry = Arc::new(TelemetryStore::new());
    let engine = StreamEngine::with_limits_and_telemetry(ram, disk, pacer, telemetry, 4, 4);

    let resume_page_offset = (CHUNK_PAGE_SIZE as i64) * 5;
    let resume_bytes = Bytes::from(vec![0x7Eu8; CHUNK_PAGE_SIZE]);
    let meta = MediaStreamMeta {
        chat_id: 100,
        message_id: 42,
        dc_id: 2,
        doc_id: 13_000_042,
        access_hash: 1,
        file_reference: vec![1, 2, 3],
        size_bytes: (CHUNK_PAGE_SIZE as u64) * 10,
        mime_type: "video/x-matroska".to_string(),
        filename: "movie.mkv".to_string(),
        is_photo: false,
        photo_thumb_size: String::new(),
    };

    // Only the resume-target page is cached on disk (RAM is completely cold).
    engine
        .disk_cache
        .put_chunk(meta.dc_id, meta.doc_id, resume_page_offset, &resume_bytes);

    let id_before_refresh = CacheIdentity::new(0, meta.dc_id, meta.doc_id, meta.size_bytes);
    let mut refreshed_meta = meta.clone();
    refreshed_meta.file_reference = vec![9, 8, 7]; // simulated expired ref refresh
    let id_after_refresh = CacheIdentity::new(
        0,
        refreshed_meta.dc_id,
        refreshed_meta.doc_id,
        refreshed_meta.size_bytes,
    );
    assert!(id_before_refresh.matches_identity(&id_after_refresh));
    assert!(id_after_refresh.matches_page(&PageKey {
        dc_id: meta.dc_id,
        doc_id: meta.doc_id,
        offset: resume_page_offset,
    }));

    // Resume reads directly from resume_page_offset on warm disk cache with zero network fetches.
    let got = engine
        .fetch_page_with(&refreshed_meta, resume_page_offset, || async {
            panic!("resume must reuse warm disk cache page and never fetch from offset 0")
        })
        .await
        .expect("resume page from warm disk cache");
    assert_eq!(got, resume_bytes);
    assert!(engine
        .ram_cache
        .get(&PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: 0,
        })
        .is_none());

    let _ = std::fs::remove_dir_all(&dir);
}
