use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, VecDeque};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

pub const MAX_CONTEXT_INFO_LOGS: usize = 30;
pub const MAX_ERROR_LOGS: usize = 50;
const MAX_MESSAGE_LEN: usize = 512;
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

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct TelemetryContextInfo {
    pub ts_ms: u64,
    pub component: String,
    pub message: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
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

        // Standalone Telegram supergroup/channel IDs (-100 followed by >=7 digits).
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
                // Allow optional closing quote in JSON keys like "user_id": 123456789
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
                    // Space-separated context like "chat 123456789" or "user -1001234567890"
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

fn normalize_level(level: &str) -> &'static str {
    match level.trim().to_ascii_lowercase().as_str() {
        "warn" | "warning" => "warn",
        "crash" | "fatal" | "panic" => "crash",
        _ => "error",
    }
}

#[derive(Default)]
struct MutableLogBuffers {
    context_info: VecDeque<TelemetryContextInfo>,
    logs: VecDeque<TelemetryLogEntry>,
}

pub struct TelemetryLogBuffer {
    inner: Mutex<MutableLogBuffers>,
}

impl Default for TelemetryLogBuffer {
    fn default() -> Self {
        Self::new()
    }
}

impl TelemetryLogBuffer {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(MutableLogBuffers::default()),
        }
    }

    pub fn record_info(&self, component: &str, message: &str) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        while inner.context_info.len() >= MAX_CONTEXT_INFO_LOGS {
            inner.context_info.pop_front();
        }
        inner.context_info.push_back(TelemetryContextInfo {
            ts_ms: now_unix_ms(),
            component: truncate_clean(component, 64, false),
            message: truncate_clean(message, MAX_MESSAGE_LEN, false),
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
            level: normalize_level(level).to_string(),
            component: truncate_clean(component, 64, false),
            error_code: error_code
                .map(|c| truncate_clean(c, 64, false))
                .filter(|c| !c.is_empty()),
            message: truncate_clean(message, MAX_MESSAGE_LEN, false),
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

    pub fn record_error(
        &self,
        component: &str,
        error_code: Option<&str>,
        message: &str,
        stack: Option<&str>,
        meta: Option<BTreeMap<String, serde_json::Value>>,
    ) {
        self.record_log("error", component, error_code, message, stack, meta);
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

    pub fn snapshot(&self, install_id: &str, app_version: &str) -> TelemetryLogsSnapshot {
        let inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryLogsSnapshot {
            install_id: install_id.to_string(),
            platform: "rust",
            app_version: app_version.to_string(),
            logs: inner.logs.iter().cloned().collect(),
            context_info: inner.context_info.iter().cloned().collect(),
        }
    }

    #[allow(dead_code)]
    pub fn drain_snapshot(&self, install_id: &str, app_version: &str) -> TelemetryLogsSnapshot {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        TelemetryLogsSnapshot {
            install_id: install_id.to_string(),
            platform: "rust",
            app_version: app_version.to_string(),
            logs: inner.logs.drain(..).collect(),
            context_info: inner.context_info.iter().cloned().collect(),
        }
    }

    #[allow(dead_code)]
    pub fn info_len(&self) -> usize {
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .context_info
            .len()
    }

    #[allow(dead_code)]
    pub fn logs_len(&self) -> usize {
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .logs
            .len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_scrub_text_redacts_secrets_and_pii() {
        let raw = concat!(
            "auth Bearer secretToken123.xyz ",
            "jwt=", "eyJhbGciOiJIUzI1NiJ9", ".", "eyJzdWIiOiIxMjM0NTY3ODkwIn0", ".", "dozjgNryP4J3jVmNHl0w ",
            "bot https://api.telegram.org/bot1234567890:AAHdqTcvCH1vGWJxfSeofSAs0K5PALDsaw/getMe?timeout=30 ",
            "mail alice.dev+tag@example.org ",
            "call +1 (555) 234-5678 ",
            "unix /home/nandha/app/session.dat ",
            "mac /Users/bob/Library/tg.db ",
            "win C:\\Users\\Alice\\tg\\config.json ",
            "chat_id=-1001234567890 ",
            "\"user_id\": 987654321 ",
            "user 555666777 ",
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
        assert!(!scrubbed.contains("/Users/bob"));
        assert!(!scrubbed.contains("C:\\Users\\Alice"));
        assert!(!scrubbed.contains("-1001234567890"));
        assert!(!scrubbed.contains("987654321"));
        assert!(!scrubbed.contains("555666777"));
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
    fn test_ring_buffer_eviction() {
        let buf = TelemetryLogBuffer::new();
        for i in 0..45 {
            buf.record_info("stream", &format!("info-{i}"));
        }
        for i in 0..65 {
            buf.record_error("stream", Some("E_IO"), &format!("err-{i}"), None, None);
        }

        let snap = buf.snapshot("install-1", "0.1.0");
        assert_eq!(snap.context_info.len(), MAX_CONTEXT_INFO_LOGS);
        assert_eq!(snap.context_info.first().unwrap().message, "info-15");
        assert_eq!(snap.context_info.last().unwrap().message, "info-44");

        assert_eq!(snap.logs.len(), MAX_ERROR_LOGS);
        assert_eq!(snap.logs.first().unwrap().message, "err-15");
        assert_eq!(snap.logs.last().unwrap().message, "err-64");
    }

    #[test]
    fn test_payload_json_shape_and_meta_filtering() {
        let buf = TelemetryLogBuffer::new();
        buf.record_info("session", "connected slot=1");
        let mut meta = BTreeMap::new();
        meta.insert("dc_id".to_string(), serde_json::json!(4));
        meta.insert("token".to_string(), serde_json::json!("super-secret"));
        meta.insert("chat_id".to_string(), serde_json::json!(-1001234567890i64));
        buf.record_warn("stream", Some("FLOOD_WAIT"), "wait 12s", Some(meta));
        buf.record_crash(
            "core",
            Some("PANIC"),
            "boom at /home/alice/src/main.rs",
            Some("thread main panicked at /home/alice/src/main.rs:10"),
            None,
        );

        let snap = buf.snapshot("uuid-1234", "1.2.3");
        let value = serde_json::to_value(&snap).expect("serialize snapshot");

        assert_eq!(value["install_id"], "uuid-1234");
        assert_eq!(value["platform"], "rust");
        assert_eq!(value["app_version"], "1.2.3");

        let logs = value["logs"].as_array().expect("logs array");
        assert_eq!(logs.len(), 2);
        assert_eq!(logs[0]["level"], "warn");
        assert_eq!(logs[0]["component"], "stream");
        assert_eq!(logs[0]["error_code"], "FLOOD_WAIT");
        assert!(logs[0].get("stack").is_none());
        assert_eq!(logs[0]["meta"]["dc_id"], 4);
        assert!(logs[0]["meta"].get("token").is_none());
        assert!(logs[0]["meta"].get("chat_id").is_none());

        assert_eq!(logs[1]["level"], "crash");
        assert!(!logs[1]["message"].as_str().unwrap().contains("/home/alice"));
        assert!(!logs[1]["stack"].as_str().unwrap().contains("/home/alice"));

        let ctx = value["context_info"]
            .as_array()
            .expect("context_info array");
        assert_eq!(ctx.len(), 1);
        assert_eq!(ctx[0]["component"], "session");
        assert_eq!(ctx[0]["message"], "connected slot=1");
        assert!(ctx[0]["ts_ms"].is_u64());
    }
}
