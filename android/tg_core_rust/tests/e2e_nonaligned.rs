//! E2E: real HTTP /stream/ephemeral with warm deterministic pages.
//! Verifies Content-Length == actual body length and exact byte equality
//! for aligned, non-aligned, small-probe, and >1 MiB cross-boundary ranges.
use bytes::Bytes;
use std::sync::Arc;
use tg_core::cache::{PageKey, CHUNK_PAGE_SIZE};
use tg_core::server::{build_app_state, build_router};
use tg_core::stream::MediaStreamMeta;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

fn make_source(total: usize) -> Vec<u8> {
    (0..total).map(|i| ((i * 29 + 11) % 251) as u8).collect()
}

async fn send_range_request(
    port: u16,
    chat_id: i64,
    msg_id: i64,
    token: &str,
    range_header: Option<&str>,
) -> (String, Option<usize>, Option<String>, Vec<u8>) {
    let range_line = range_header
        .map(|r| format!("Range: {r}\r\n"))
        .unwrap_or_default();
    let req = format!(
        "GET /stream/ephemeral/{chat_id}/{msg_id}/t.mp4?st={token}&session_id=s&generation_id=1 HTTP/1.1\r\nHost: 127.0.0.1\r\n{range_line}Connection: close\r\n\r\n"
    );
    let mut stream = tokio::net::TcpStream::connect(("127.0.0.1", port))
        .await
        .unwrap();
    stream.write_all(req.as_bytes()).await.unwrap();
    let mut raw = Vec::new();
    stream.read_to_end(&mut raw).await.unwrap();
    let split_pos = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .expect("HTTP header terminator");
    let header_str = String::from_utf8_lossy(&raw[..split_pos]).to_string();
    let body = raw[split_pos + 4..].to_vec();
    let status = header_str.lines().next().unwrap_or("").to_string();
    let content_length = header_str.lines().find_map(|l| {
        let lower = l.to_lowercase();
        lower
            .strip_prefix("content-length:")
            .and_then(|v| v.trim().parse::<usize>().ok())
    });
    let content_range = header_str.lines().find_map(|l| {
        let lower = l.to_lowercase();
        lower
            .strip_prefix("content-range:")
            .map(|v| v.trim().to_string())
    });
    (status, content_length, content_range, body)
}

#[tokio::test]
async fn e2e_range_responses_are_byte_exact() {
    let base = std::env::temp_dir().join(format!("e2e_range_{}", std::process::id()));
    let state = build_app_state(
        base.join("files"),
        base.join("cache"),
        32,
        "tok".into(),
        [0x88u8; 32],
    )
    .unwrap();
    let state_for_srv = Arc::clone(&state);
    let p = CHUNK_PAGE_SIZE;
    let total_pages = 8usize;
    let src = make_source(p * total_pages);
    let meta = MediaStreamMeta {
        chat_id: 1,
        message_id: 2,
        doc_id: 42,
        dc_id: 1,
        access_hash: 1,
        file_reference: vec![],
        size_bytes: src.len() as u64,
        mime_type: "video/mp4".into(),
        filename: "t.mp4".into(),
        is_photo: false,
        photo_thumb_size: String::new(),
    };
    state.stream_engine.put_media_meta(meta.clone()).await;
    for page_idx in 0..total_pages {
        let byte_off = (page_idx * p) as i64;
        let slice = &src[page_idx * p..(page_idx + 1) * p];
        state.ram_cache.insert(
            PageKey {
                dc_id: meta.dc_id,
                doc_id: meta.doc_id,
                offset: byte_off,
            },
            Bytes::copy_from_slice(slice),
        );
        state
            .disk_cache
            .put_chunk(meta.dc_id, meta.doc_id, byte_off, slice);
    }

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    state
        .bound_port
        .store(port, std::sync::atomic::Ordering::Relaxed);
    let srv = tokio::spawn(async move {
        let _ = axum::serve(listener, build_router(state_for_srv)).await;
    });
    let st = state
        .mint_ephemeral_stream_token(meta.chat_id, meta.message_id)
        .unwrap();

    // Case 1: Full 200 OK response (non-small-probe path, > 1 MiB)
    let (status, cl, _, body) = send_range_request(port, 1, 2, &st, None).await;
    assert!(status.contains("200"), "expected 200, got {status}");
    assert_eq!(cl, Some(src.len()));
    assert_eq!(body.len(), src.len());
    assert_eq!(body, src);

    // Case 2: Non-aligned open-ended range (> 1 MiB, hits !is_small_probe + cross-boundary)
    let start = 123_456usize;
    let range_hdr = format!("bytes={start}-");
    let (status, cl, cr, body) = send_range_request(port, 1, 2, &st, Some(&range_hdr)).await;
    assert!(status.contains("206"), "expected 206, got {status}");
    assert_eq!(cl, Some(src.len() - start));
    assert_eq!(
        cr.as_deref(),
        Some(format!("bytes {start}-{}/{}", src.len() - 1, src.len()).as_str())
    );
    assert_eq!(body.len(), src.len() - start);
    assert_eq!(body, src[start..]);

    // Case 3: Small probe crossing a 512 KiB boundary
    let cb_start = p - 10_000;
    let cb_end = p + 342_204 - 10_001;
    let range_hdr = format!("bytes={cb_start}-{cb_end}");
    let (status, cl, _, body) = send_range_request(port, 1, 2, &st, Some(&range_hdr)).await;
    assert!(status.contains("206"), "expected 206, got {status}");
    assert_eq!(cl, Some(cb_end - cb_start + 1));
    assert_eq!(body.len(), cb_end - cb_start + 1);
    assert_eq!(body, src[cb_start..=cb_end]);

    srv.abort();
    let _ = std::fs::remove_dir_all(&base);
}
