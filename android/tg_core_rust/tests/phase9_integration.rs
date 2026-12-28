//! Phase 9 — Automated Integration & Stress Tests (Mock / Host Environment).
//!
//! Covers multi-session HTTP policy isolation, rapid repeated seek stress,
//! stale generation/sequence rejection, pause/resume & warm-cache reuse across
//! player recreation, and feature-gate reversibility.
//! Does NOT replace physical Android TV or live Telegram network testing.

use bytes::Bytes;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use tg_core::cache::{PageKey, CHUNK_PAGE_SIZE};
use tg_core::server::{build_app_state, build_router};
use tg_core::stream::{FetchPriority, MediaStreamMeta};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

async fn send_raw_http(port: u16, raw_req: &str) -> String {
    let mut stream = tokio::net::TcpStream::connect(("127.0.0.1", port))
        .await
        .expect("connect localhost");
    stream.write_all(raw_req.as_bytes()).await.unwrap();
    let mut buf = Vec::new();
    stream.read_to_end(&mut buf).await.unwrap();
    String::from_utf8_lossy(&buf).to_string()
}

fn post_policy(token: &str, body: &str) -> String {
    format!(
        "POST /v1/playback/policy HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Core-Token: {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    )
}

#[tokio::test]
async fn test_phase9_multi_session_seek_stress_and_stale_rejection() {
    let base = std::env::temp_dir().join(format!(
        "tg_core_p9_multi_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let token = "phase9_test_token".to_string();
    let state = build_app_state(
        base.join("files"),
        base.join("cache"),
        32,
        token.clone(),
        [0x88u8; 32],
    )
    .unwrap();
    state.stream_engine.set_adaptive_scheduler_enabled(true);
    for _ in 0..8 {
        state
            .telemetry
            .record_chunk_success_for_slot(Some(0), 2, CHUNK_PAGE_SIZE, 60, Some(5));
    }

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    state.bound_port.store(port, Ordering::Relaxed);
    let router = build_router(Arc::clone(&state));
    let srv = tokio::spawn(async move {
        let _ = axum::serve(listener, router).await;
    });

    // Session B plays steadily while Session A performs 50 rapid seeks.
    let b1 = r#"{"playback_session_id":"sess-B","playback_generation":1,"sequence_number":1,"playback_position_ms":1000,"buffered_position_ms":20000,"buffer_ahead_ms":19000,"playback_speed":1.0,"playback_state":"NORMAL","is_playing":true,"is_loading":true,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":10}"#;
    let r_b1 = send_raw_http(port, &post_policy(&token, b1)).await;
    assert!(r_b1.starts_with("HTTP/1.1 200"));

    for gen in 1..=50u64 {
        let body = format!(
            r#"{{"playback_session_id":"sess-A","playback_generation":{gen},"sequence_number":1,"playback_position_ms":{},"buffered_position_ms":{},"buffer_ahead_ms":0,"playback_speed":1.0,"playback_state":"SEEKING","is_playing":false,"is_loading":true,"is_buffering":true,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":{}}}"#,
            gen * 10_000,
            gen * 10_000,
            100 + gen
        );
        let resp = send_raw_http(port, &post_policy(&token, &body)).await;
        assert!(resp.starts_with("HTTP/1.1 200"));
        assert!(resp.contains("\"effective_mode\":\"SEEKING\""));
    }

    // Stale generation from Session A is rejected cleanly.
    let stale_a = r#"{"playback_session_id":"sess-A","playback_generation":49,"sequence_number":99,"playback_position_ms":5000,"buffered_position_ms":15000,"buffer_ahead_ms":10000,"playback_speed":1.0,"playback_state":"NORMAL","is_playing":true,"is_loading":false,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":900}"#;
    let r_stale = send_raw_http(port, &post_policy(&token, stale_a)).await;
    assert!(r_stale.starts_with("HTTP/1.1 409"));
    assert!(r_stale.contains("STALE_GENERATION"));

    // Session B continues uninterrupted on its own generation/sequence.
    let b2 = r#"{"playback_session_id":"sess-B","playback_generation":1,"sequence_number":2,"playback_position_ms":25000,"buffered_position_ms":45000,"buffer_ahead_ms":20000,"playback_speed":1.0,"playback_state":"NORMAL","is_playing":true,"is_loading":true,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":1000}"#;
    let r_b2 = send_raw_http(port, &post_policy(&token, b2)).await;
    assert!(r_b2.starts_with("HTTP/1.1 200"));
    assert!(r_b2.contains("\"playback_session_id\":\"sess-B\""));
    assert!(r_b2.contains("\"playback_generation\":1"));

    // Zero leaked scheduler permits.
    assert_eq!(state.stream_engine.adaptive_scheduler.active_global(), 0);

    // Pausing Session A must NOT suppress Session B once Session A stops seeking.
    let a_pause = r#"{"playback_session_id":"sess-A","playback_generation":51,"sequence_number":1,"playback_position_ms":500000,"buffered_position_ms":520000,"buffer_ahead_ms":20000,"playback_speed":1.0,"playback_state":"PAUSED","is_playing":false,"is_loading":false,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":1100}"#;
    let r_ap = send_raw_http(port, &post_policy(&token, a_pause)).await;
    assert!(r_ap.starts_with("HTTP/1.1 200"));
    assert!(
        state
            .stream_engine
            .adaptive_scheduler
            .effective_prefetch_depth()
            > 0,
        "paused Session A must not keep Session B prefetch depth pinned at 0"
    );

    srv.abort();
    let _ = std::fs::remove_dir_all(&base);
}

#[tokio::test]
async fn test_phase9_warm_cache_reuse_across_player_recreation_and_gate_toggle() {
    let base = std::env::temp_dir().join(format!(
        "tg_core_p9_warm_{}_{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let state = build_app_state(
        base.join("files"),
        base.join("cache"),
        32,
        "phase9_warm_token".to_string(),
        [0x99u8; 32],
    )
    .unwrap();
    let meta = MediaStreamMeta {
        chat_id: 9001,
        message_id: 42,
        dc_id: 2,
        doc_id: 900_042,
        access_hash: 1,
        file_reference: vec![1, 2, 3],
        size_bytes: (CHUNK_PAGE_SIZE as u64) * 3,
        mime_type: "video/x-matroska".to_string(),
        filename: "movie.mkv".to_string(),
        is_photo: false,
        photo_thumb_size: String::new(),
    };
    let page0 = Bytes::from(vec![0xABu8; CHUNK_PAGE_SIZE]);
    state.ram_cache.insert(
        PageKey {
            dc_id: meta.dc_id,
            doc_id: meta.doc_id,
            offset: 0,
        },
        page0.clone(),
    );
    state
        .disk_cache
        .put_chunk(meta.dc_id, meta.doc_id, 0, &page0);

    // Toggle adaptive scheduler on/off across simulated player recreations.
    for cycle in 0..5 {
        state
            .stream_engine
            .set_adaptive_scheduler_enabled(cycle % 2 == 0);
        let got = state
            .stream_engine
            .fetch_page_with(&meta, 0, || async {
                panic!("warm cache hit must not invoke network fetcher")
            })
            .await
            .expect("warm cache hit");
        assert_eq!(got.len(), CHUNK_PAGE_SIZE);
        let p = state
            .stream_engine
            .adaptive_scheduler
            .acquire(FetchPriority::P0, meta.dc_id, 0)
            .await;
        drop(p);
    }

    assert_eq!(state.stream_engine.adaptive_scheduler.active_global(), 0);
    // Simulate process/RAM cache clear: durable disk cache still serves page 0.
    state.ram_cache.clear();
    let from_disk = state
        .stream_engine
        .fetch_page_with(&meta, 0, || async {
            panic!("disk cache hit must not invoke network fetcher")
        })
        .await
        .expect("disk cache hit after RAM clear");
    assert_eq!(from_disk, page0);

    let _ = std::fs::remove_dir_all(&base);
}
