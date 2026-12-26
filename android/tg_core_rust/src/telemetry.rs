use serde::Serialize;
use std::collections::{BTreeMap, VecDeque};
use std::sync::atomic::{AtomicI64, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

const MAX_RECENT_ERRORS: usize = 20;
const MAX_ERROR_MSG_LEN: usize = 160;
pub const MAX_CONTEXT_INFO_LOGS: usize = 30;
pub const MAX_ERROR_LOGS: usize = 50;
const MAX_LOG_MSG_LEN: usize = 512;
const MAX_STACK_LEN: usize = 2048;

const BLOCKED_META_KEYS: &[&str] = &[
    "token",
    "bot_token",
    "access_token",
    "refresh_token",
    "auth",
    "authorization",
    "bearer",
    "cookie",
    "set-cookie",
    "secret",
    "password",
    "api_key",
    "api_hash",
    "session",
    "session_string",
    "phone",
    "phone_number",
    "email",
    "chat_id",
    "user_id",
    "peer_id",
    "from_id",
    "sender_id",
    "account_id",
    "owner_id",
    "channel_id",
    "path",
    "file_path",
    "url",
];

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct TelemetryContextInfo {
    pub ts_ms: u64,
    pub component: String,
    pub message: String,
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct TelemetryLogEntry {
    pub ts_ms: u64,
    pub level: String,
    pub component: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error_code: Option<String>,
    pub message: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub stack: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub meta: Option<BTreeMap<String, serde_json::Value>>,
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
pub struct TelemetryLogsSnapshot {
    pub install_id: String,
    pub platform: &'static str,
    pub app_version: String,
    pub logs: Vec<TelemetryLogEntry>,
    pub context_info: Vec<TelemetryContextInfo>,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct DcTelemetry {
    pub dc_id: i32,
    pub chunks_served: u64,
    pub bytes_delivered: u64,
    pub total_latency_ms: u64,
    pub avg_latency_ms: f64,
    pub last_latency_ms: u64,
    pub timeouts: u64,
    pub retries: u64,
    pub errors: u64,
    pub runner_drops: u64,
    pub runner_recoveries: u64,
    pub dc_disconnects: u64,
    pub flood_waits: u64,
    pub last_flood_wait_secs: u64,
}

impl DcTelemetry {
    fn recompute_avg(&mut self) {
        self.avg_latency_ms = if self.chunks_served > 0 {
            ((self.total_latency_ms as f64) / (self.chunks_served as f64) * 10.0).round() / 10.0
        } else {
            0.0
        };
    }
}

#[derive(Clone, Debug, Serialize)]
pub struct TelemetryEvent {
    pub ts_ms: u64,
    pub dc_id: i32,
    pub kind: String,
    pub message: String,
}

#[derive(Clone, Debug, Serialize)]
pub struct TelemetryMetrics {
    pub uptime_secs: u64,
    pub chunks_served: u64,
    pub bytes_delivered: u64,
    pub bytes_delivered_mb: f64,
    pub avg_latency_ms: f64,
    pub last_latency_ms: u64,
    pub timeouts: u64,
    pub retries: u64,
    pub errors: u64,
    pub runner_drops: u64,
    pub runner_recoveries: u64,
    pub dc_disconnects: u64,
    pub flood_waits: u64,
    pub last_flood_wait_secs: u64,
    pub ram_cache_hits: u64,
    pub disk_cache_hits: u64,
    pub singleflight_hits: u64,
    pub cache_misses: u64,
    pub cache_hit_ratio: f64,
    pub active_streams: usize,
    pub per_dc: Vec<DcTelemetry>,
    pub recent_errors: Vec<TelemetryEvent>,
}

pub struct ActiveStreamGuard {
    active_streams: Arc<AtomicUsize>,
}

impl Drop for ActiveStreamGuard {
    fn drop(&mut self) {
        let prev = self.active_streams.load(Ordering::Relaxed);
        if prev > 0 {
            let _ = self.active_streams.fetch_sub(1, Ordering::Relaxed);
        }
    }
}

#[derive(Default)]
struct MutableTelemetry {
    per_dc: BTreeMap<i32, DcTelemetry>,
    recent_errors: VecDeque<TelemetryEvent>,
    context_info: VecDeque<TelemetryContextInfo>,
    logs: VecDeque<TelemetryLogEntry>,
}

pub struct TelemetryStore {
    started_at: Instant,
    chunks_served: AtomicU64,
    bytes_delivered: AtomicU64,
    total_latency_ms: AtomicU64,
    last_latency_ms: AtomicU64,
    timeouts: AtomicU64,
    retries: AtomicU64,
    errors: AtomicU64,
    runner_drops: AtomicU64,
    runner_recoveries: AtomicU64,
    dc_disconnects: AtomicU64,
    flood_waits: AtomicU64,
    last_flood_wait_secs: AtomicI64,
    ram_cache_hits: AtomicU64,
    disk_cache_hits: AtomicU64,
    singleflight_hits: AtomicU64,
    cache_misses: AtomicU64,
    active_streams: Arc<AtomicUsize>,
    inner: Mutex<MutableTelemetry>,
}

impl Default for TelemetryStore {
    fn default() -> Self {
        Self::new()
    }
}

fn now_unix_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn is_token_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_' || b == b'-'
}

fn is_url_stop(b: u8) -> bool {
    b.is_ascii_whitespace() || matches!(b, b'"' | b'\'' | b'<' | b'>' | b')' | b']' | b'}' | b',')
}

fn is_path_stop(b: u8) -> bool {
    b.is_ascii_whitespace()
        || matches!(
            b,
            b'"' | b'\'' | b'<' | b'>' | b')' | b']' | b'}' | b',' | b';'
        )
}

fn is_email_local_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'%' | b'+' | b'-')
}

fn is_email_domain_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'.' || b == b'-'
}

fn redact_bearer_tokens(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if i + 7 <= bytes.len()
            && bytes[i..i + 7].eq_ignore_ascii_case(b"bearer ")
            && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric())
        {
            let mut j = i + 7;
            while j < bytes.len() && bytes[j] == b' ' {
                j += 1;
            }
            let tok_start = j;
            while j < bytes.len()
                && !bytes[j].is_ascii_whitespace()
                && !matches!(bytes[j], b'"' | b'\'' | b',' | b';' | b')' | b']')
            {
                j += 1;
            }
            if j > tok_start {
                out.push_str(&input[i..tok_start]);
                out.push_str("[REDACTED]");
                i = j;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_jwt_tokens(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if i + 3 < bytes.len()
            && &bytes[i..i + 3] == b"eyJ"
            && (i == 0 || !is_token_char(bytes[i - 1]))
        {
            let mut j = i;
            while j < bytes.len() && (is_token_char(bytes[j]) || bytes[j] == b'.') {
                j += 1;
            }
            let candidate = &input[i..j];
            let mut parts = candidate.split('.');
            let p1 = parts.next().unwrap_or("");
            let p2 = parts.next().unwrap_or("");
            let p3 = parts.next().unwrap_or("");
            if p1.len() >= 8 && p2.len() >= 8 && p3.len() >= 8 && parts.next().is_none() {
                out.push_str("[REDACTED_JWT]");
                i = j;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_bot_tokens(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i].is_ascii_digit() && (i == 0 || !bytes[i - 1].is_ascii_digit()) {
            let mut d = i;
            while d < bytes.len() && bytes[d].is_ascii_digit() {
                d += 1;
            }
            let digit_len = d - i;
            if (7..=12).contains(&digit_len) && d < bytes.len() && bytes[d] == b':' {
                let mut t = d + 1;
                while t < bytes.len() && is_token_char(bytes[t]) {
                    t += 1;
                }
                if t - (d + 1) >= 30 {
                    out.push_str("[REDACTED_BOT_TOKEN]");
                    i = t;
                    continue;
                }
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_url_queries(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        let is_https = i + 8 <= bytes.len() && bytes[i..i + 8].eq_ignore_ascii_case(b"https://");
        let is_http = i + 7 <= bytes.len() && bytes[i..i + 7].eq_ignore_ascii_case(b"http://");
        if is_https || is_http {
            let mut j = i + if is_https { 8 } else { 7 };
            let mut query_pos = None;
            while j < bytes.len() && !is_url_stop(bytes[j]) {
                if bytes[j] == b'?' && query_pos.is_none() {
                    query_pos = Some(j);
                }
                j += 1;
            }
            if let Some(q) = query_pos {
                out.push_str(&input[i..q + 1]);
                out.push_str("[REDACTED]");
                i = j;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_emails(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if is_email_local_char(bytes[i]) {
            let start = i;
            let mut j = i;
            while j < bytes.len() && is_email_local_char(bytes[j]) {
                j += 1;
            }
            if j > start && j < bytes.len() && bytes[j] == b'@' {
                let d_start = j + 1;
                let mut k = d_start;
                while k < bytes.len() && is_email_domain_char(bytes[k]) {
                    k += 1;
                }
                while k > d_start && bytes[k - 1] == b'.' {
                    k -= 1;
                }
                let domain = &input[d_start..k];
                let has_valid_tld = domain
                    .rsplit_once('.')
                    .map(|(host, tld)| {
                        !host.is_empty()
                            && tld.len() >= 2
                            && tld.bytes().all(|b| b.is_ascii_alphabetic())
                    })
                    .unwrap_or(false);
                if has_valid_tld {
                    out.push_str("[REDACTED_EMAIL]");
                    i = k;
                    continue;
                }
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_phone_numbers(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'+'
            && i + 1 < bytes.len()
            && bytes[i + 1].is_ascii_digit()
            && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric())
        {
            let mut j = i + 1;
            let mut digits = 0usize;
            let mut last_digit_end = j;
            while j < bytes.len() {
                let b = bytes[j];
                if b.is_ascii_digit() {
                    digits += 1;
                    last_digit_end = j + 1;
                    j += 1;
                } else if matches!(b, b' ' | b'-' | b'(' | b')' | b'.') {
                    j += 1;
                } else {
                    break;
                }
            }
            if (8..=16).contains(&digits) {
                out.push_str("[REDACTED_PHONE]");
                i = last_digit_end;
                continue;
            }
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_absolute_paths(input: &str) -> String {
    const UNIX_PREFIXES: &[&str] = &[
        "/home/",
        "/Users/",
        "/root/",
        "/data/",
        "/storage/",
        "/var/",
        "/tmp/",
        "/etc/",
        "/opt/",
        "/mnt/",
        "/media/",
        "/sdcard/",
    ];
    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        let prev_ok = i == 0
            || (!bytes[i - 1].is_ascii_alphanumeric()
                && bytes[i - 1] != b':'
                && bytes[i - 1] != b'/');
        if prev_ok && bytes[i] == b'/' {
            let rest = &input[i..];
            if UNIX_PREFIXES.iter().any(|p| rest.starts_with(p)) {
                let mut j = i;
                while j < bytes.len() && !is_path_stop(bytes[j]) {
                    j += 1;
                }
                out.push_str("[REDACTED_PATH]");
                i = j;
                continue;
            }
        }
        if prev_ok
            && i + 3 <= bytes.len()
            && bytes[i].is_ascii_alphabetic()
            && bytes[i + 1] == b':'
            && (bytes[i + 2] == b'\\' || bytes[i + 2] == b'/')
        {
            let mut j = i + 3;
            while j < bytes.len() && !is_path_stop(bytes[j]) {
                j += 1;
            }
            out.push_str("[REDACTED_PATH]");
            i = j;
            continue;
        }
        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn redact_contextual_ids_and_secrets(input: &str) -> String {
    const ID_KEYS: &[&str] = &[
        "chat_id",
        "chatid",
        "user_id",
        "userid",
        "peer_id",
        "peerid",
        "from_id",
        "sender_id",
        "account_id",
        "owner_id",
        "channel_id",
        "tg_id",
        "chat",
        "user",
        "peer",
    ];
    const SECRET_KEYS: &[&str] = &[
        "api_hash",
        "api_key",
        "session_string",
        "password",
        "secret",
        "access_token",
        "refresh_token",
        "bot_token",
        "token",
        "phone_number",
        "phone",
    ];

    let bytes = input.as_bytes();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    while i < bytes.len() {
        let prev_ok = i == 0 || (!bytes[i - 1].is_ascii_alphanumeric() && bytes[i - 1] != b'_');

        if prev_ok
            && i + 4 < bytes.len()
            && &bytes[i..i + 4] == b"-100"
            && bytes[i + 4].is_ascii_digit()
        {
            let mut j = i + 4;
            while j < bytes.len() && bytes[j].is_ascii_digit() {
                j += 1;
            }
            if j - (i + 4) >= 7 {
                out.push_str("[REDACTED_ID]");
                i = j;
                continue;
            }
        }

        if prev_ok && bytes[i].is_ascii_alphabetic() {
            let rest = &input[i..];

            if let Some(key) = ID_KEYS.iter().find(|k| {
                rest.len() > k.len()
                    && rest.as_bytes()[..k.len()].eq_ignore_ascii_case(k.as_bytes())
                    && !rest.as_bytes()[k.len()].is_ascii_alphanumeric()
                    && rest.as_bytes()[k.len()] != b'_'
            }) {
                let mut j = i + key.len();
                if j < bytes.len() && matches!(bytes[j], b'"' | b'\'') {
                    j += 1;
                }
                while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j < bytes.len() && matches!(bytes[j], b'=' | b':') {
                    j += 1;
                    while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                        j += 1;
                    }
                    let val_start = j;
                    let quoted = j < bytes.len() && matches!(bytes[j], b'"' | b'\'');
                    if quoted {
                        j += 1;
                    }
                    let num_start = j;
                    if j < bytes.len() && bytes[j] == b'-' {
                        j += 1;
                    }
                    let d_start = j;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    let digits = j - d_start;
                    if digits >= 5 {
                        if quoted && j < bytes.len() && bytes[j] == bytes[val_start] {
                            j += 1;
                        }
                        out.push_str(&input[i..num_start]);
                        out.push_str("[REDACTED_ID]");
                        if quoted && j > num_start && bytes[j - 1] == bytes[val_start] {
                            out.push(bytes[val_start] as char);
                        }
                        i = j;
                        continue;
                    }
                } else {
                    let num_start = j;
                    if j < bytes.len() && bytes[j] == b'-' {
                        j += 1;
                    }
                    let d_start = j;
                    while j < bytes.len() && bytes[j].is_ascii_digit() {
                        j += 1;
                    }
                    if j - d_start >= 6 {
                        out.push_str(&input[i..num_start]);
                        out.push_str("[REDACTED_ID]");
                        i = j;
                        continue;
                    }
                }
            }

            if let Some(key) = SECRET_KEYS.iter().find(|k| {
                rest.len() > k.len()
                    && rest.as_bytes()[..k.len()].eq_ignore_ascii_case(k.as_bytes())
                    && !rest.as_bytes()[k.len()].is_ascii_alphanumeric()
                    && rest.as_bytes()[k.len()] != b'_'
            }) {
                let mut j = i + key.len();
                if j < bytes.len() && matches!(bytes[j], b'"' | b'\'') {
                    j += 1;
                }
                while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j < bytes.len() && matches!(bytes[j], b'=' | b':') {
                    j += 1;
                    while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                        j += 1;
                    }
                    let val_start = j;
                    let quoted = j < bytes.len() && matches!(bytes[j], b'"' | b'\'');
                    if quoted {
                        j += 1;
                        let inner_start = j;
                        while j < bytes.len() && bytes[j] != bytes[val_start] {
                            j += 1;
                        }
                        if j > inner_start && &input[inner_start..j] != "[REDACTED]" {
                            out.push_str(&input[i..inner_start]);
                            out.push_str("[REDACTED]");
                            if j < bytes.len() {
                                out.push(bytes[j] as char);
                                j += 1;
                            }
                            i = j;
                            continue;
                        }
                    } else {
                        while j < bytes.len()
                            && !bytes[j].is_ascii_whitespace()
                            && !matches!(bytes[j], b',' | b';' | b')' | b']' | b'}' | b'&')
                        {
                            j += 1;
                        }
                        if j > val_start && !input[val_start..j].starts_with("[REDACTED") {
                            out.push_str(&input[i..val_start]);
                            out.push_str("[REDACTED]");
                            i = j;
                            continue;
                        }
                    }
                }
            }
        }

        let ch = input[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

/// Strictly redacts tokens, JWTs, Telegram bot tokens, URL query strings,
/// emails, phone numbers, absolute file paths, and chat/user numeric IDs.
pub fn scrub_text(raw: &str) -> String {
    let s = redact_bearer_tokens(raw);
    let s = redact_jwt_tokens(&s);
    let s = redact_url_queries(&s);
    let s = redact_bot_tokens(&s);
    let s = redact_emails(&s);
    let s = redact_phone_numbers(&s);
    let s = redact_absolute_paths(&s);
    redact_contextual_ids_and_secrets(&s)
}

fn truncate_clean(raw: &str, max_len: usize, preserve_newlines: bool) -> String {
    let scrubbed = scrub_text(raw);
    let cleaned: String = scrubbed
        .chars()
        .map(|c| {
            if c.is_control() && !(preserve_newlines && c == '\n') {
                ' '
            } else {
                c
            }
        })
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.len() <= max_len {
        trimmed.to_string()
    } else {
        let mut end = max_len;
        while !trimmed.is_char_boundary(end) && end > 0 {
            end -= 1;
        }
        format!("{}...", &trimmed[..end])
    }
}

fn scrub_meta(meta: BTreeMap<String, serde_json::Value>) -> BTreeMap<String, serde_json::Value> {
    let mut clean = BTreeMap::new();
    for (k, v) in meta {
        let kl = k.to_ascii_lowercase();
        if BLOCKED_META_KEYS
            .iter()
            .any(|blocked| kl == *blocked || kl.contains(blocked))
        {
            continue;
        }
        let scrubbed_v = match v {
            serde_json::Value::String(s) => {
                serde_json::Value::String(truncate_clean(&s, 160, false))
            }
            other => other,
        };
        clean.insert(k, scrubbed_v);
    }
    clean
}

fn normalize_log_level(level: &str) -> &'static str {
    match level.trim().to_ascii_lowercase().as_str() {
        "warn" | "warning" => "warn",
        "crash" | "fatal" | "panic" => "crash",
        _ => "error",
    }
}

/// Keeps recent error strings short, redacted, and free of control chars/newlines.
fn sanitize_error_message(raw: &str) -> String {
    truncate_clean(raw, MAX_ERROR_MSG_LEN, false)
}

impl TelemetryStore {
    pub fn new() -> Self {
        Self {
            started_at: Instant::now(),
            chunks_served: AtomicU64::new(0),
            bytes_delivered: AtomicU64::new(0),
            total_latency_ms: AtomicU64::new(0),
            last_latency_ms: AtomicU64::new(0),
            timeouts: AtomicU64::new(0),
            retries: AtomicU64::new(0),
            errors: AtomicU64::new(0),
            runner_drops: AtomicU64::new(0),
            runner_recoveries: AtomicU64::new(0),
            dc_disconnects: AtomicU64::new(0),
            flood_waits: AtomicU64::new(0),
            last_flood_wait_secs: AtomicI64::new(0),
            ram_cache_hits: AtomicU64::new(0),
            disk_cache_hits: AtomicU64::new(0),
            singleflight_hits: AtomicU64::new(0),
            cache_misses: AtomicU64::new(0),
            active_streams: Arc::new(AtomicUsize::new(0)),
            inner: Mutex::new(MutableTelemetry::default()),
        }
    }

    pub fn track_active_stream(&self) -> ActiveStreamGuard {
        self.active_streams.fetch_add(1, Ordering::Relaxed);
        ActiveStreamGuard {
            active_streams: Arc::clone(&self.active_streams),
        }
    }

    pub fn record_ram_hit(&self) {
        self.ram_cache_hits.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_disk_hit(&self) {
        self.disk_cache_hits.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_singleflight_hit(&self) {
        self.singleflight_hits.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_cache_miss(&self) {
        self.cache_misses.fetch_add(1, Ordering::Relaxed);
    }

    pub fn record_chunk_success(&self, dc_id: i32, bytes: usize, latency_ms: u64) {
        let bytes_u64 = bytes as u64;
        self.chunks_served.fetch_add(1, Ordering::Relaxed);
        self.bytes_delivered.fetch_add(bytes_u64, Ordering::Relaxed);
        self.total_latency_ms
            .fetch_add(latency_ms, Ordering::Relaxed);
        self.last_latency_ms.store(latency_ms, Ordering::Relaxed);

        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.chunks_served += 1;
        entry.bytes_delivered += bytes_u64;
        entry.total_latency_ms += latency_ms;
        entry.last_latency_ms = latency_ms;
        entry.recompute_avg();
    }

    pub fn record_retry(&self, dc_id: i32) {
        self.retries.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.retries += 1;
    }

    pub fn record_timeout(&self, dc_id: i32, message: &str) {
        self.timeouts.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.timeouts += 1;
        Self::push_event(&mut inner.recent_errors, dc_id, "timeout", message);
    }

    pub fn record_dc_disconnect(&self, dc_id: i32) {
        self.dc_disconnects.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.dc_disconnects += 1;
    }

    pub fn record_runner_drop(&self, dc_id: i32, message: &str) {
        self.runner_drops.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.runner_drops += 1;
        Self::push_event(&mut inner.recent_errors, dc_id, "runner_dropped", message);
    }

    pub fn record_runner_recovery(&self, dc_id: i32, message: &str) {
        self.runner_recoveries.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.runner_recoveries += 1;
        Self::push_event(&mut inner.recent_errors, dc_id, "runner_recovery", message);
    }

    pub fn record_flood_wait(&self, dc_id: i32, wait_secs: u64) {
        self.flood_waits.fetch_add(1, Ordering::Relaxed);
        self.last_flood_wait_secs
            .store(wait_secs.min(i64::MAX as u64) as i64, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.flood_waits += 1;
        entry.last_flood_wait_secs = wait_secs;
        Self::push_event(
            &mut inner.recent_errors,
            dc_id,
            "flood_wait",
            &format!("FLOOD_WAIT_{wait_secs}"),
        );
    }

    pub fn record_error(&self, dc_id: i32, kind: &str, message: &str) {
        self.errors.fetch_add(1, Ordering::Relaxed);
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let entry = inner.per_dc.entry(dc_id).or_insert_with(|| DcTelemetry {
            dc_id,
            ..DcTelemetry::default()
        });
        entry.errors += 1;
        Self::push_event(&mut inner.recent_errors, dc_id, kind, message);
    }

    fn push_event(buf: &mut VecDeque<TelemetryEvent>, dc_id: i32, kind: &str, message: &str) {
        while buf.len() >= MAX_RECENT_ERRORS {
            buf.pop_front();
        }
        buf.push_back(TelemetryEvent {
            ts_ms: now_unix_ms(),
            dc_id,
            kind: kind.to_string(),
            message: sanitize_error_message(message),
        });
    }

    pub fn record_info(&self, component: &str, message: &str) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        while inner.context_info.len() >= MAX_CONTEXT_INFO_LOGS {
            inner.context_info.pop_front();
        }
        inner.context_info.push_back(TelemetryContextInfo {
            ts_ms: now_unix_ms(),
            component: truncate_clean(component, 64, false),
            message: truncate_clean(message, MAX_LOG_MSG_LEN, false),
        });
    }

    pub fn record_log(
        &self,
        level: &str,
        component: &str,
        error_code: Option<&str>,
        message: &str,
        stack: Option<&str>,
        meta: Option<BTreeMap<String, serde_json::Value>>,
    ) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        while inner.logs.len() >= MAX_ERROR_LOGS {
            inner.logs.pop_front();
        }
        let clean_meta = meta.map(scrub_meta).filter(|m| !m.is_empty());
        inner.logs.push_back(TelemetryLogEntry {
            ts_ms: now_unix_ms(),
            level: normalize_log_level(level).to_string(),
            component: truncate_clean(component, 64, false),
            error_code: error_code
                .map(|c| truncate_clean(c, 64, false))
                .filter(|c| !c.is_empty()),
            message: truncate_clean(message, MAX_LOG_MSG_LEN, false),
            stack: stack
                .map(|s| truncate_clean(s, MAX_STACK_LEN, true))
                .filter(|s| !s.is_empty()),
            meta: clean_meta,
        });
    }

    pub fn record_warn(
        &self,
        component: &str,
        error_code: Option<&str>,
        message: &str,
        meta: Option<BTreeMap<String, serde_json::Value>>,
    ) {
        self.record_log("warn", component, error_code, message, None, meta);
    }

    pub fn record_crash(
        &self,
        component: &str,
        error_code: Option<&str>,
        message: &str,
        stack: Option<&str>,
        meta: Option<BTreeMap<String, serde_json::Value>>,
    ) {
        self.record_log("crash", component, error_code, message, stack, meta);
    }

    pub fn logs_snapshot(&self, install_id: &str, app_version: &str) -> TelemetryLogsSnapshot {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryLogsSnapshot {
            install_id: install_id.to_string(),
            platform: "rust",
            app_version: app_version.to_string(),
            logs: inner.logs.iter().cloned().collect(),
            context_info: inner.context_info.iter().cloned().collect(),
        }
    }

    pub fn drain_logs_snapshot(
        &self,
        install_id: &str,
        app_version: &str,
    ) -> TelemetryLogsSnapshot {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryLogsSnapshot {
            install_id: install_id.to_string(),
            platform: "rust",
            app_version: app_version.to_string(),
            logs: inner.logs.drain(..).collect(),
            context_info: inner.context_info.iter().cloned().collect(),
        }
    }

    pub fn snapshot(&self) -> TelemetryMetrics {
        let chunks = self.chunks_served.load(Ordering::Relaxed);
        let bytes = self.bytes_delivered.load(Ordering::Relaxed);
        let total_lat = self.total_latency_ms.load(Ordering::Relaxed);
        let avg_latency_ms = if chunks > 0 {
            ((total_lat as f64) / (chunks as f64) * 10.0).round() / 10.0
        } else {
            0.0
        };
        let bytes_delivered_mb = ((bytes as f64) / (1024.0 * 1024.0) * 100.0).round() / 100.0;

        let ram_cache_hits = self.ram_cache_hits.load(Ordering::Relaxed);
        let disk_cache_hits = self.disk_cache_hits.load(Ordering::Relaxed);
        let singleflight_hits = self.singleflight_hits.load(Ordering::Relaxed);
        let cache_misses = self.cache_misses.load(Ordering::Relaxed);
        let total_lookups = ram_cache_hits
            .saturating_add(disk_cache_hits)
            .saturating_add(cache_misses);
        let cache_hit_ratio = if total_lookups > 0 {
            (((ram_cache_hits.saturating_add(disk_cache_hits)) as f64) / (total_lookups as f64)
                * 1000.0)
                .round()
                / 1000.0
        } else {
            0.0
        };

        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryMetrics {
            uptime_secs: self.started_at.elapsed().as_secs(),
            chunks_served: chunks,
            bytes_delivered: bytes,
            bytes_delivered_mb,
            avg_latency_ms,
            last_latency_ms: self.last_latency_ms.load(Ordering::Relaxed),
            timeouts: self.timeouts.load(Ordering::Relaxed),
            retries: self.retries.load(Ordering::Relaxed),
            errors: self.errors.load(Ordering::Relaxed),
            runner_drops: self.runner_drops.load(Ordering::Relaxed),
            runner_recoveries: self.runner_recoveries.load(Ordering::Relaxed),
            dc_disconnects: self.dc_disconnects.load(Ordering::Relaxed),
            flood_waits: self.flood_waits.load(Ordering::Relaxed),
            last_flood_wait_secs: self.last_flood_wait_secs.load(Ordering::Relaxed).max(0) as u64,
            ram_cache_hits,
            disk_cache_hits,
            singleflight_hits,
            cache_misses,
            cache_hit_ratio,
            active_streams: self.active_streams.load(Ordering::Relaxed),
            per_dc: inner.per_dc.values().cloned().collect(),
            recent_errors: inner.recent_errors.iter().cloned().collect(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_telemetry_counters_per_dc_and_ring_buffer() {
        let store = TelemetryStore::new();
        {
            let _g = store.track_active_stream();
            assert_eq!(store.snapshot().active_streams, 1);
            store.record_ram_hit();
            store.record_disk_hit();
            store.record_singleflight_hit();
            store.record_cache_miss();
            store.record_chunk_success(1, 524_288, 2_000);
            store.record_chunk_success(4, 524_288, 400);
            store.record_timeout(1, "GetFile timeout on slot 0");
            store.record_dc_disconnect(1);
            store.record_flood_wait(1, 12);
            store.record_runner_drop(1, "SenderPoolRunner was dropped during retry at send");
            store.record_runner_recovery(1, "slot=0 express=true lanes=1");
            store.record_retry(1);
        }
        for i in 0..25 {
            store.record_error(1, "rpc", &format!("err-{i}\nline2"));
        }

        let snap = store.snapshot();
        assert_eq!(snap.active_streams, 0);
        assert_eq!(snap.chunks_served, 2);
        assert_eq!(snap.bytes_delivered, 1_048_576);
        assert_eq!(snap.avg_latency_ms, 1200.0);
        assert_eq!(snap.last_latency_ms, 400);
        assert_eq!(snap.ram_cache_hits, 1);
        assert_eq!(snap.disk_cache_hits, 1);
        assert_eq!(snap.singleflight_hits, 1);
        assert_eq!(snap.cache_misses, 1);
        assert!((snap.cache_hit_ratio - 0.667).abs() < 1e-6);
        assert_eq!(snap.timeouts, 1);
        assert_eq!(snap.dc_disconnects, 1);
        assert_eq!(snap.flood_waits, 1);
        assert_eq!(snap.last_flood_wait_secs, 12);
        assert_eq!(snap.runner_drops, 1);
        assert_eq!(snap.runner_recoveries, 1);
        assert_eq!(snap.retries, 1);
        assert_eq!(snap.errors, 25);
        assert_eq!(snap.per_dc.len(), 2);
        assert_eq!(snap.per_dc[0].dc_id, 1);
        assert_eq!(snap.per_dc[0].runner_drops, 1);
        assert_eq!(snap.per_dc[0].runner_recoveries, 1);
        assert_eq!(snap.per_dc[0].avg_latency_ms, 2000.0);
        assert_eq!(snap.per_dc[1].dc_id, 4);
        assert_eq!(snap.per_dc[1].runner_drops, 0);
        assert_eq!(snap.per_dc[1].runner_recoveries, 0);
        assert_eq!(snap.per_dc[1].avg_latency_ms, 400.0);
        assert_eq!(snap.recent_errors.len(), MAX_RECENT_ERRORS);
        assert!(!snap.recent_errors.last().unwrap().message.contains('\n'));
    }

    #[test]
    fn test_scrub_text_redacts_secrets_and_pii() {
        let raw = concat!(
            "auth Bearer secretToken123.xyz ",
            "jwt=", "eyJhbGciOiJIUzI1NiJ9", ".", "eyJzdWIiOiIxMjM0NTY3ODkwIn0", ".", "dozjgNryP4J3jVmNHl0w ",
            "bot https://api.telegram.org/bot1234567890:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw/getMe?timeout=30 ",
            "mail alice.dev+tag@example.org ",
            "call +1 (555) 234-5678 ",
            "unix /home/nandha/app/session.dat ",
            "android /data/user/0/com.tgpowersuite.app/files/tg.session ",
            "win C:\\Users\\Alice\\tg\\config.json ",
            "chat_id=-1001234567890 ",
            "\"user_id\": 987654321 ",
            "url=https://stream.example.com/v1/file?token=abc&sig=999"
        );
        let scrubbed = scrub_text(raw);

        assert!(!scrubbed.contains("secretToken123"));
        assert!(!scrubbed.contains("eyJhbGciOiJIUzI1NiJ9"));
        assert!(!scrubbed.contains("1234567890:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw"));
        assert!(!scrubbed.contains("timeout=30"));
        assert!(!scrubbed.contains("alice.dev+tag@example.org"));
        assert!(!scrubbed.contains("555) 234-5678"));
        assert!(!scrubbed.contains("/home/nandha"));
        assert!(!scrubbed.contains("/data/user/0"));
        assert!(!scrubbed.contains("C:\\Users\\Alice"));
        assert!(!scrubbed.contains("-1001234567890"));
        assert!(!scrubbed.contains("987654321"));
        assert!(!scrubbed.contains("token=abc"));
        assert!(!scrubbed.contains("sig=999"));

        assert!(scrubbed.contains("Bearer [REDACTED]"));
        assert!(scrubbed.contains("[REDACTED_JWT]"));
        assert!(scrubbed.contains("[REDACTED_BOT_TOKEN]"));
        assert!(scrubbed.contains("[REDACTED_EMAIL]"));
        assert!(scrubbed.contains("[REDACTED_PHONE]"));
        assert!(scrubbed.contains("[REDACTED_PATH]"));
        assert!(scrubbed.contains("[REDACTED_ID]"));
        assert!(scrubbed.contains("?[REDACTED]"));
    }

    #[test]
    fn test_log_ring_buffer_eviction_and_snapshot_shape() {
        let store = TelemetryStore::new();
        for i in 0..40 {
            store.record_info("stream", &format!("info-{i}"));
        }
        for i in 0..60 {
            let mut meta = BTreeMap::new();
            meta.insert("dc_id".to_string(), serde_json::json!(1));
            meta.insert("token".to_string(), serde_json::json!("drop-me"));
            store.record_log(
                "error",
                "stream",
                Some("E_RPC"),
                &format!("err-{i}"),
                None,
                Some(meta),
            );
        }

        let snap = store.logs_snapshot("android-install-1", "0.1.0");
        assert_eq!(snap.context_info.len(), MAX_CONTEXT_INFO_LOGS);
        assert_eq!(snap.context_info.first().unwrap().message, "info-10");
        assert_eq!(snap.context_info.last().unwrap().message, "info-39");

        assert_eq!(snap.logs.len(), MAX_ERROR_LOGS);
        assert_eq!(snap.logs.first().unwrap().message, "err-10");
        assert_eq!(snap.logs.last().unwrap().message, "err-59");

        let value = serde_json::to_value(&snap).expect("serialize logs snapshot");
        assert_eq!(value["install_id"], "android-install-1");
        assert_eq!(value["platform"], "rust");
        assert_eq!(value["app_version"], "0.1.0");
        assert_eq!(value["logs"][0]["level"], "error");
        assert_eq!(value["logs"][0]["error_code"], "E_RPC");
        assert_eq!(value["logs"][0]["meta"]["dc_id"], 1);
        assert!(value["logs"][0]["meta"].get("token").is_none());
        assert!(value["context_info"][0]["ts_ms"].is_u64());

        let drained = store.drain_logs_snapshot("android-install-1", "0.1.0");
        assert_eq!(drained.logs.len(), MAX_ERROR_LOGS);
        assert_eq!(
            store.logs_snapshot("android-install-1", "0.1.0").logs.len(),
            0
        );
        assert_eq!(
            store
                .logs_snapshot("android-install-1", "0.1.0")
                .context_info
                .len(),
            MAX_CONTEXT_INFO_LOGS
        );
    }
}
