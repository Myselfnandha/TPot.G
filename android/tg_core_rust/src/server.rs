use axum::body::Body;
use axum::extract::{Path as AxumPath, Query, Request, State};
use axum::http::{header, HeaderMap, Method, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use base64::engine::general_purpose::{STANDARD as BASE64_STD, URL_SAFE_NO_PAD};
use base64::Engine;
use bytes::Bytes;
use grammers_client::client::PasswordToken;
use grammers_client::media::{Downloadable, Media, PhotoSize};
use grammers_client::message::InputMessage;
use grammers_client::peer::Peer;
use grammers_client::{Client, SignInError};
use grammers_mtsender::SenderPool;
use grammers_session::types::PeerRef;
use grammers_session::Session;
use grammers_tl_types as tl;
use percent_encoding::{utf8_percent_encode, AsciiSet, CONTROLS};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::Arc;
use subtle::ConstantTimeEq;
use tokio::sync::RwLock;

use crate::cache::{DiskLruCache, RamRingCache, CHUNK_PAGE_SIZE};
use crate::policy::{
    AdaptivePlaybackPolicy, AdaptivePolicyRecommendation, MediaConsumptionEstimator,
    PlaybackBufferSnapshot, PlaybackState, PolicyConfidence,
};
use crate::range::{parse_http_range, RangeOutcome};
use crate::safety::{extract_flood_wait_secs, AntiBanPacer};
use crate::session::{
    make_connection_params, session_file_path, zeroize_bytes, AccountProfile, MultiAccountPool,
    PendingLogin, MAX_SLOTS,
};
use crate::stream::{extract_stream_meta_from_message, MediaStreamMeta, StreamEngine};
use crate::telemetry::{ActiveStreamGuard, ActiveStreamInfo, TelemetryMetrics, TelemetryStore};
use crate::upload::{random_hex_id, UploadEngine};

const FILENAME_ENCODE_SET: &AsciiSet = &CONTROLS
    .add(b' ')
    .add(b'"')
    .add(b'#')
    .add(b'%')
    .add(b'/')
    .add(b'?')
    .add(b'\\')
    .add(b'<')
    .add(b'>')
    .add(b'[')
    .add(b']')
    .add(b'{')
    .add(b'}')
    .add(b'|')
    .add(b'^')
    .add(b'`');

const EPHEMERAL_STREAM_TOKEN_TTL: std::time::Duration = std::time::Duration::from_secs(30 * 60);
const MAX_EPHEMERAL_STREAM_TOKENS: usize = 256;

/// Phase 2: initial Telegram read for startup. Small enough to return the first
/// slice promptly, while a full 512 KB page is still prefetched behind it.
const CHUNK_STARTUP_CHUNK_BYTES: usize = 128 * 1024;

#[derive(Clone, Debug)]
pub struct EphemeralStreamToken {
    pub chat_id: i64,
    pub message_id: i32,
    pub expires_at: std::time::Instant,
}

#[derive(Clone)]
pub struct ApiConfig {
    pub api_id: i32,
    pub api_hash: String,
}

pub const MAX_PLAYBACK_SESSIONS: usize = 16;

pub struct SessionCoordinatorState {
    pub last_generation: u64,
    pub last_sequence: u64,
    pub last_buffer: PlaybackBufferSnapshot,
    pub consumption: MediaConsumptionEstimator,
    pub policy: AdaptivePlaybackPolicy,
    pub last_recommendation: Option<AdaptivePolicyRecommendation>,
    pub last_updated: std::time::Instant,
}

impl Default for SessionCoordinatorState {
    fn default() -> Self {
        Self {
            last_generation: 0,
            last_sequence: 0,
            last_buffer: PlaybackBufferSnapshot::default(),
            consumption: MediaConsumptionEstimator::default(),
            policy: AdaptivePlaybackPolicy::default(),
            last_recommendation: None,
            last_updated: std::time::Instant::now(),
        }
    }
}

pub struct AppState {
    pub files_dir: PathBuf,
    pub auth_token: String,
    pub stream_token: String,
    pub ephemeral_stream_tokens: std::sync::Mutex<HashMap<String, EphemeralStreamToken>>,
    pub playback_sessions: std::sync::Mutex<HashMap<String, SessionCoordinatorState>>,
    pub bound_port: AtomicU16,
    pub api_config: RwLock<Option<ApiConfig>>,
    pub pool: Arc<MultiAccountPool>,
    pub pacer: Arc<AntiBanPacer>,
    pub ram_cache: Arc<RamRingCache>,
    pub disk_cache: Arc<DiskLruCache>,
    pub telemetry: Arc<TelemetryStore>,
    pub stream_engine: Arc<StreamEngine>,
    pub upload_engine: Arc<UploadEngine>,
    pub meta_rpc_semaphore: Arc<tokio::sync::Semaphore>,
}

impl AppState {
    /// Mints a short-lived, single-stream query token (`?st=<token>`) scoped strictly
    /// to `(chat_id, message_id)` so external/native players that ignore custom headers
    /// can stream without receiving the master `X-Core-Token` or process-wide `stream_token`.
    pub fn mint_ephemeral_stream_token(
        &self,
        chat_id: i64,
        message_id: i32,
    ) -> Result<String, String> {
        let token = random_hex_id(16)?;
        let now = std::time::Instant::now();
        let mut map = self
            .ephemeral_stream_tokens
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        map.retain(|_, entry| entry.expires_at > now);
        if map.len() >= MAX_EPHEMERAL_STREAM_TOKENS {
            if let Some(oldest_key) = map
                .iter()
                .min_by_key(|(_, entry)| entry.expires_at)
                .map(|(k, _)| k.clone())
            {
                map.remove(&oldest_key);
            }
        }
        map.insert(
            token.clone(),
            EphemeralStreamToken {
                chat_id,
                message_id,
                expires_at: now + EPHEMERAL_STREAM_TOKEN_TTL,
            },
        );
        Ok(token)
    }

    pub fn validate_ephemeral_stream_token(
        &self,
        provided: &str,
        chat_id: i64,
        message_id: i32,
    ) -> bool {
        if provided.is_empty() {
            return false;
        }
        let now = std::time::Instant::now();
        let mut map = self
            .ephemeral_stream_tokens
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        map.retain(|_, entry| entry.expires_at > now);
        map.iter().any(|(stored, entry)| {
            entry.chat_id == chat_id
                && entry.message_id == message_id
                && constant_time_token_match(stored, provided)
        })
    }
}

pub type ApiError = (StatusCode, HeaderMap, Json<serde_json::Value>);

fn api_err(status: StatusCode, code: &str, message: impl Into<String>) -> ApiError {
    (
        status,
        HeaderMap::new(),
        Json(serde_json::json!({
            "error": code,
            "message": message.into(),
        })),
    )
}

fn api_flood_wait_err(secs: u64, message: impl Into<String>) -> ApiError {
    let wait_secs = secs.max(1);
    let mut headers = HeaderMap::new();
    if let Ok(v) = header::HeaderValue::from_str(&wait_secs.to_string()) {
        headers.insert(header::RETRY_AFTER, v);
    }
    (
        StatusCode::TOO_MANY_REQUESTS,
        headers,
        Json(serde_json::json!({
            "error": "FLOOD_WAIT",
            "retry_after_secs": wait_secs,
            "message": message.into(),
        })),
    )
}

async fn check_slot_cooldown_for_http(state: &AppState, slot: usize) -> Result<(), ApiError> {
    if let Some(rem) = state.pacer.cooldown_remaining_secs(slot).await {
        return Err(api_flood_wait_err(
            rem,
            format!("FLOOD_WAIT_{rem}: slot {slot} cooling down"),
        ));
    }
    Ok(())
}

async fn map_mtproto_err(state: &AppState, slot: usize, code: &str, err_str: String) -> ApiError {
    if let Some(secs) = extract_flood_wait_secs(&err_str) {
        state.pacer.report_flood_wait(slot, secs).await;
        state.telemetry.record_flood_wait(0, secs);
        return api_flood_wait_err(secs, format!("FLOOD_WAIT_{secs}: {err_str}"));
    }
    api_err(StatusCode::BAD_GATEWAY, code, err_str)
}

pub fn constant_time_token_match(expected: &str, provided: &str) -> bool {
    if expected.is_empty() || provided.len() != expected.len() {
        return false;
    }
    bool::from(provided.as_bytes().ct_eq(expected.as_bytes()))
}

async fn auth_middleware(
    State(state): State<Arc<AppState>>,
    req: Request,
    next: Next,
) -> Result<Response, StatusCode> {
    let provided = req
        .headers()
        .get("X-Core-Token")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if constant_time_token_match(&state.auth_token, provided) {
        Ok(next.run(req).await)
    } else {
        Err(StatusCode::UNAUTHORIZED)
    }
}

pub fn build_app_state(
    files_dir: PathBuf,
    cache_dir: PathBuf,
    cache_max_mb: u64,
    auth_token: String,
    mut session_key: [u8; 32],
) -> Result<Arc<AppState>, String> {
    if let Err(e) = std::fs::create_dir_all(&files_dir) {
        zeroize_bytes(&mut session_key);
        return Err(format!("create filesDir {files_dir:?}: {e}"));
    }
    if let Err(e) = std::fs::create_dir_all(files_dir.join("sessions")) {
        zeroize_bytes(&mut session_key);
        return Err(format!("create sessions dir: {e}"));
    }
    crate::session::cleanup_stale_session_tmp_files(&files_dir);

    let ram_cache = Arc::new(RamRingCache::new(crate::cache::DEFAULT_RAM_CACHE_BYTES));
    let disk_cache = match DiskLruCache::new(&cache_dir, cache_max_mb) {
        Ok(dc) => Arc::new(dc),
        Err(e) => {
            zeroize_bytes(&mut session_key);
            return Err(e);
        }
    };
    let pacer = Arc::new(AntiBanPacer::new(24.0, 48.0, 32.0));
    let telemetry = Arc::new(TelemetryStore::new());
    let stream_engine = Arc::new(StreamEngine::new_with_telemetry(
        Arc::clone(&ram_cache),
        Arc::clone(&disk_cache),
        Arc::clone(&pacer),
        Arc::clone(&telemetry),
    ));
    let upload_engine = Arc::new(UploadEngine::new(Arc::clone(&pacer), 8));
    let stream_token = match random_hex_id(24) {
        Ok(tok) => tok,
        Err(e) => {
            zeroize_bytes(&mut session_key);
            return Err(e);
        }
    };
    let pool = Arc::new(MultiAccountPool::new(session_key));
    zeroize_bytes(&mut session_key);

    Ok(Arc::new(AppState {
        files_dir,
        auth_token,
        stream_token,
        ephemeral_stream_tokens: std::sync::Mutex::new(HashMap::new()),
        playback_sessions: std::sync::Mutex::new(HashMap::new()),
        bound_port: AtomicU16::new(0),
        api_config: RwLock::new(None),
        pool,
        pacer,
        ram_cache,
        disk_cache,
        telemetry,
        stream_engine,
        upload_engine,
        meta_rpc_semaphore: Arc::new(tokio::sync::Semaphore::new(4)),
    }))
}

const EXPRESS_PREWARM_DC: i32 = 4;

pub fn build_router(state: Arc<AppState>) -> Router {
    let v1 = Router::new()
        .route("/health", get(health_handler))
        .route("/telemetry", get(telemetry_handler))
        .route("/active_streams", get(active_streams_handler))
        .route("/config/api", post(config_api_handler))
        .route("/accounts", get(accounts_handler))
        .route("/accounts/restore", post(restore_account_handler))
        .route("/auth/send-code", post(send_code_handler))
        .route("/auth/sign-in", post(sign_in_handler))
        .route("/auth/2fa", post(two_fa_handler))
        .route("/auth/qr/start", post(qr_start_handler))
        .route("/auth/qr/poll", post(qr_poll_handler))
        .route("/auth/logout", post(logout_handler))
        .route("/dialogs", get(dialogs_handler))
        .route("/dialogs/{chatId}/topics", get(forum_topics_handler))
        .route("/chats/{chatId}/messages", get(messages_handler))
        .route("/chats/{chatId}/send", post(send_message_handler))
        .route("/thumb/{chatId}/{messageId}", get(thumb_handler))
        .route("/chat_photo/{chatId}", get(chat_photo_handler))
        .route("/stream/url", post(stream_url_handler))
        .route("/playback/policy", post(playback_policy_handler))
        .route("/upload/start", post(upload_start_handler))
        .route("/upload/cancel", post(upload_cancel_handler))
        .route("/tasks", get(tasks_list_handler))
        .route("/tasks/{taskId}", get(task_get_handler))
        .route("/cache/config", post(cache_config_handler))
        .route("/cache/clear", post(cache_clear_handler))
        .route_layer(middleware::from_fn_with_state(
            Arc::clone(&state),
            auth_middleware,
        ));

    Router::new()
        .nest("/v1", v1)
        .route(
            "/stream/{streamToken}/{chatId}/{messageId}/{filename}",
            get(stream_proxy_handler),
        )
        .with_state(state)
}

#[derive(Serialize)]
struct HealthResponse {
    status: &'static str,
    port: u16,
    active_accounts: usize,
    ram_cache_bytes: u64,
    disk_cache_bytes: u64,
    disk_cache_max_mb: u64,
    throughput_mbs: f64,
    api_configured: bool,
}

async fn health_handler(State(state): State<Arc<AppState>>) -> Json<HealthResponse> {
    let active_accounts = state.pool.active_account_count().await;
    let api_configured = state.api_config.read().await.is_some();
    Json(HealthResponse {
        status: "ok",
        port: state.bound_port.load(Ordering::Relaxed),
        active_accounts,
        ram_cache_bytes: state.ram_cache.current_bytes(),
        disk_cache_bytes: state.disk_cache.current_bytes(),
        disk_cache_max_mb: state.disk_cache.max_mb(),
        throughput_mbs: state.pacer.get_throughput_mbs(),
        api_configured,
    })
}

#[derive(Serialize)]
struct TelemetryResponse {
    status: &'static str,
    port: u16,
    active_accounts: usize,
    runners_alive: usize,
    total_runners: usize,
    ram_cache_bytes: u64,
    disk_cache_bytes: u64,
    disk_cache_max_mb: u64,
    throughput_mbs: f64,
    api_configured: bool,
    #[serde(flatten)]
    metrics: TelemetryMetrics,
}

async fn telemetry_handler(State(state): State<Arc<AppState>>) -> Json<TelemetryResponse> {
    let active_accounts = state.pool.active_account_count().await;
    let (runners_alive, total_runners) = state.pool.runner_health_counts().await;
    let api_configured = state.api_config.read().await.is_some();
    Json(TelemetryResponse {
        status: "ok",
        port: state.bound_port.load(Ordering::Relaxed),
        active_accounts,
        runners_alive,
        total_runners,
        ram_cache_bytes: state.ram_cache.current_bytes(),
        disk_cache_bytes: state.disk_cache.current_bytes(),
        disk_cache_max_mb: state.disk_cache.max_mb(),
        throughput_mbs: state.pacer.get_throughput_mbs(),
        api_configured,
        metrics: state.telemetry.snapshot(),
    })
}

#[derive(Serialize)]
struct ActiveStreamsResponse {
    streams: Vec<ActiveStreamInfo>,
}

async fn active_streams_handler(
    State(state): State<Arc<AppState>>,
) -> Json<ActiveStreamsResponse> {
    Json(ActiveStreamsResponse {
        streams: state.telemetry.active_streams_list(),
    })
}

#[derive(Deserialize)]
struct ConfigApiRequest {
    api_id: i32,
    api_hash: String,
}

async fn config_api_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<ConfigApiRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let hash = req.api_hash.trim().to_string();
    if req.api_id <= 0 || hash.is_empty() {
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "INVALID_API_CONFIG",
            "api_id must be positive and api_hash cannot be empty",
        ));
    }
    *state.api_config.write().await = Some(ApiConfig {
        api_id: req.api_id,
        api_hash: hash,
    });
    Ok(Json(serde_json::json!({
        "success": true,
        "api_id": req.api_id,
    })))
}

async fn require_api_config(state: &AppState) -> Result<ApiConfig, ApiError> {
    state.api_config.read().await.clone().ok_or_else(|| {
        api_err(
            StatusCode::BAD_REQUEST,
            "API_NOT_CONFIGURED",
            "Call POST /v1/config/api first",
        )
    })
}

fn validate_slot(slot: usize) -> Result<usize, ApiError> {
    if slot >= MAX_SLOTS {
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "INVALID_SLOT",
            format!("slot must be within 0..{}", MAX_SLOTS - 1),
        ));
    }
    Ok(slot)
}

async fn fetch_account_profile(client: &Client) -> Result<AccountProfile, String> {
    let me = tokio::time::timeout(std::time::Duration::from_secs(12), client.get_me())
        .await
        .map_err(|_| "get_me timed out".to_string())?
        .map_err(|e| format!("get_me failed: {e}"))?;
    let user_id = me.id().bare_id().unwrap_or(0);
    let name = {
        let full = me.full_name();
        if full.trim().is_empty() {
            me.username().unwrap_or("Telegram User").to_string()
        } else {
            full
        }
    };
    let is_premium = match &me.raw {
        tl::enums::User::User(u) => u.premium,
        tl::enums::User::Empty(_) => false,
    };
    Ok(AccountProfile {
        user_id,
        name,
        username: me.username().map(|s| s.to_string()),
        phone: me.phone().map(|s| s.to_string()),
        is_premium,
    })
}

async fn accounts_handler(State(state): State<Arc<AppState>>) -> Json<serde_json::Value> {
    let accounts = state.pool.list_summaries(&state.files_dir).await;
    Json(serde_json::json!({ "accounts": accounts }))
}

#[derive(Deserialize)]
struct SlotRequest {
    slot: usize,
}

async fn restore_account_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<SlotRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot = validate_slot(req.slot)?;
    let cfg = require_api_config(&state).await?;
    let path = session_file_path(&state.files_dir, slot);
    if !path.exists() {
        return Err(api_err(
            StatusCode::NOT_FOUND,
            "NO_SAVED_SESSION",
            format!("No saved session for slot {slot}"),
        ));
    }

    let pool_for_open = Arc::clone(&state.pool);
    let files_dir_for_open = state.files_dir.clone();
    let session = Arc::new(
        tokio::task::spawn_blocking(move || {
            pool_for_open.open_slot_session(&files_dir_for_open, slot)
        })
        .await
        .map_err(|e| {
            api_err(
                StatusCode::INTERNAL_SERVER_ERROR,
                "SESSION_READ_ERROR",
                e.to_string(),
            )
        })?
        .map_err(|e| {
            api_err(
                StatusCode::INTERNAL_SERVER_ERROR,
                "SESSION_READ_ERROR",
                e.to_string(),
            )
        })?,
    );
    if !session.has_home_auth_key() {
        return Err(api_err(
            StatusCode::UNAUTHORIZED,
            "SESSION_EMPTY",
            format!("Saved session for slot {slot} has no auth key"),
        ));
    }

    let entry = state
        .pool
        .spawn_multi_lane_slot(slot, Arc::clone(&session), cfg.api_id, None, false)
        .await;

    let (express_client, _) = entry.express_client_and_handle();
    let authorized = tokio::time::timeout(
        std::time::Duration::from_secs(15),
        express_client.is_authorized(),
    )
    .await
    .map_err(|_| {
        api_err(
            StatusCode::GATEWAY_TIMEOUT,
            "RESTORE_TIMEOUT",
            "Timed out verifying Telegram session",
        )
    })?
    .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "TELEGRAM_ERROR", e.to_string()))?;

    if !authorized {
        state.pool.remove_slot(slot).await;
        return Err(api_err(
            StatusCode::UNAUTHORIZED,
            "SESSION_UNAUTHORIZED",
            format!("Session for slot {slot} is no longer authorized"),
        ));
    }

    let profile = fetch_account_profile(&express_client)
        .await
        .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "PROFILE_ERROR", e))?;
    entry.authorized.store(true, Ordering::Release);
    *entry.profile.write().await = Some(profile.clone());
    state.stream_engine.clear_authed_dcs_for_slot(slot).await;
    if slot == 0 {
        state.stream_engine.spawn_dc_prewarm(
            Arc::clone(&state.pool),
            slot,
            EXPRESS_PREWARM_DC,
        );
    }

    Ok(Json(serde_json::json!({
        "success": true,
        "slot": slot,
        "authorized": true,
        "user_id": profile.user_id,
        "name": profile.name,
        "username": profile.username,
        "phone": profile.phone,
        "is_premium": profile.is_premium,
    })))
}

#[derive(Deserialize)]
struct SendCodeRequest {
    slot: usize,
    phone: String,
}

async fn send_code_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<SendCodeRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot = validate_slot(req.slot)?;
    let cfg = require_api_config(&state).await?;
    let phone = req.phone.trim().to_string();
    if phone.is_empty() {
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "INVALID_PHONE",
            "Phone number required",
        ));
    }

    let session = Arc::new(
        state
            .pool
            .new_staged_slot_session(&state.files_dir, slot)
            .map_err(|e| api_err(StatusCode::BAD_REQUEST, "INVALID_SLOT", e.to_string()))?,
    );
    let sender_pool =
        SenderPool::with_configuration(Arc::clone(&session), cfg.api_id, make_connection_params());
    let handle = sender_pool.handle;
    let join = tokio::spawn(sender_pool.runner.run());
    let client = Client::new(handle);

    let login_res = tokio::time::timeout(
        std::time::Duration::from_secs(20),
        client.request_login_code(&phone, &cfg.api_hash),
    )
    .await;

    let login_token = match login_res {
        Ok(Ok(tok)) => tok,
        Ok(Err(e)) => {
            client.disconnect();
            join.abort();
            let err_str = format!("{e:?}");
            if let Some(secs) = extract_flood_wait_secs(&err_str) {
                return Err(api_flood_wait_err(
                    secs,
                    format!("Please wait {secs} seconds before requesting code"),
                ));
            }
            return Err(api_err(
                StatusCode::BAD_REQUEST,
                "SEND_CODE_FAILED",
                format!("{e}"),
            ));
        }
        Err(_) => {
            client.disconnect();
            join.abort();
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "SEND_CODE_TIMEOUT",
                "Timed out requesting login code from Telegram",
            ));
        }
    };

    let token_id = random_hex_id(16).map_err(|e| {
        client.disconnect();
        join.abort();
        api_err(StatusCode::INTERNAL_SERVER_ERROR, "CSPRNG_ERROR", e)
    })?;
    state
        .pool
        .insert_pending_login(
            token_id.clone(),
            PendingLogin {
                slot,
                session,
                client,
                runner_abort: join.abort_handle(),
                login_token: Some(login_token),
                password_token: None,
            },
        )
        .await;

    Ok(Json(serde_json::json!({ "login_token_id": token_id })))
}

#[derive(Deserialize)]
struct SignInRequest {
    slot: usize,
    #[allow(dead_code)]
    phone: Option<String>,
    code: String,
    login_token_id: String,
}

async fn finalize_login_slot(
    state: &AppState,
    slot: usize,
    api_id: i32,
    pending: PendingLogin,
) -> Result<AccountProfile, ApiError> {
    let session = Arc::clone(&pending.session);
    session.enable_and_save_async().await.map_err(|e| {
        api_err(
            StatusCode::INTERNAL_SERVER_ERROR,
            "SESSION_SAVE_ERROR",
            e.to_string(),
        )
    })?;

    let profile = fetch_account_profile(&pending.client)
        .await
        .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "PROFILE_ERROR", e))?;

    // tear down single-lane auth pool before spinning up the multi-lane turbo pool
    pending.abort();

    let entry = state
        .pool
        .spawn_multi_lane_slot(slot, session, api_id, Some(profile.clone()), true)
        .await;
    *entry.profile.write().await = Some(profile.clone());
    state.stream_engine.clear_authed_dcs_for_slot(slot).await;
    if slot == 0 {
        state.stream_engine.spawn_dc_prewarm(
            Arc::clone(&state.pool),
            slot,
            EXPRESS_PREWARM_DC,
        );
    }
    Ok(profile)
}

async fn sign_in_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<SignInRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot = validate_slot(req.slot)?;
    let cfg = require_api_config(&state).await?;
    let mut pending = state
        .pool
        .take_pending_login(&req.login_token_id)
        .await
        .ok_or_else(|| {
            api_err(
                StatusCode::NOT_FOUND,
                "LOGIN_TOKEN_NOT_FOUND",
                "Invalid or expired login_token_id",
            )
        })?;

    if pending.slot != slot {
        state
            .pool
            .restore_pending_login(req.login_token_id, pending)
            .await;
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "SLOT_MISMATCH",
            "login_token_id belongs to another slot",
        ));
    }

    let Some(login_token) = pending.login_token.take() else {
        state
            .pool
            .restore_pending_login(req.login_token_id, pending)
            .await;
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "PASSWORD_REQUIRED",
            "Account already awaiting 2FA password via /v1/auth/2fa",
        ));
    };

    let res = tokio::time::timeout(
        std::time::Duration::from_secs(20),
        pending.client.sign_in(&login_token, req.code.trim()),
    )
    .await;

    match res {
        Ok(Ok(_user)) => {
            let profile = finalize_login_slot(&state, slot, cfg.api_id, pending).await?;
            Ok(Json(serde_json::json!({
                "status": "authorized",
                "user_id": profile.user_id,
                "name": profile.name,
                "username": profile.username,
                "phone": profile.phone,
                "is_premium": profile.is_premium,
            })))
        }
        Ok(Err(SignInError::PasswordRequired(pw_token))) => {
            let hint = pw_token.hint().map(|s| s.to_string());
            pending.password_token = Some(pw_token);
            state
                .pool
                .restore_pending_login(req.login_token_id, pending)
                .await;
            Ok(Json(serde_json::json!({
                "status": "password_required",
                "hint": hint,
            })))
        }
        Ok(Err(SignInError::InvalidCode)) => {
            pending.login_token = Some(login_token);
            state
                .pool
                .restore_pending_login(req.login_token_id, pending)
                .await;
            Err(api_err(
                StatusCode::BAD_REQUEST,
                "INVALID_CODE",
                "Invalid verification code",
            ))
        }
        Ok(Err(SignInError::SignUpRequired)) => {
            pending.abort();
            Err(api_err(
                StatusCode::BAD_REQUEST,
                "SIGN_UP_REQUIRED",
                "This phone number is not registered on Telegram; sign up via official Telegram app first",
            ))
        }
        Ok(Err(SignInError::InvalidPassword(pw_token))) => {
            pending.password_token = Some(pw_token);
            state
                .pool
                .restore_pending_login(req.login_token_id, pending)
                .await;
            Err(api_err(
                StatusCode::BAD_REQUEST,
                "INVALID_PASSWORD",
                "Invalid password",
            ))
        }
        Ok(Err(SignInError::Other(e))) => {
            pending.login_token = Some(login_token);
            state
                .pool
                .restore_pending_login(req.login_token_id, pending)
                .await;
            Err(api_err(
                StatusCode::BAD_GATEWAY,
                "SIGN_IN_ERROR",
                format!("{e}"),
            ))
        }
        Err(_) => {
            pending.login_token = Some(login_token);
            state
                .pool
                .restore_pending_login(req.login_token_id, pending)
                .await;
            Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "SIGN_IN_TIMEOUT",
                "Sign-in timed out",
            ))
        }
    }
}

/// Fetches fresh SRP 2FA parameters so `auth.checkPassword` does not fail with a stale `SRP_ID_INVALID`.
async fn fetch_password_token(
    client: &Client,
    err_code: &'static str,
    timeout_code: &'static str,
) -> Result<PasswordToken, ApiError> {
    let pw_res = tokio::time::timeout(
        std::time::Duration::from_secs(15),
        client.invoke(&tl::functions::account::GetPassword {}),
    )
    .await;
    let password: tl::types::account::Password = match pw_res {
        Ok(Ok(p)) => p.into(),
        Ok(Err(e)) => {
            return Err(api_err(
                StatusCode::BAD_GATEWAY,
                err_code,
                format!("Failed to fetch 2FA parameters: {e}"),
            ));
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                timeout_code,
                "Timed out fetching 2FA parameters",
            ));
        }
    };
    Ok(PasswordToken::new(password))
}

#[derive(Deserialize)]
struct TwoFaRequest {
    slot: usize,
    password: String,
    login_token_id: String,
}

async fn two_fa_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<TwoFaRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot = validate_slot(req.slot)?;
    let cfg = require_api_config(&state).await?;
    let mut pending = state
        .pool
        .take_pending_login(&req.login_token_id)
        .await
        .ok_or_else(|| {
            api_err(
                StatusCode::NOT_FOUND,
                "LOGIN_TOKEN_NOT_FOUND",
                "Invalid or expired login_token_id",
            )
        })?;

    if pending.slot != slot {
        state
            .pool
            .restore_pending_login(req.login_token_id, pending)
            .await;
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "SLOT_MISMATCH",
            "login_token_id belongs to another slot",
        ));
    }

    let Some(stale_token) = pending.password_token.take() else {
        state
            .pool
            .restore_pending_login(req.login_token_id, pending)
            .await;
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "NO_PASSWORD_TOKEN",
            "2FA was not requested for this login_token_id",
        ));
    };

    let mut pw_token =
        match fetch_password_token(&pending.client, "TWO_FA_ERROR", "TWO_FA_TIMEOUT").await {
            Ok(token) => token,
            Err(err) => {
                pending.password_token = Some(stale_token);
                state
                    .pool
                    .restore_pending_login(req.login_token_id, pending)
                    .await;
                return Err(err);
            }
        };

    let mut retried_srp = false;
    loop {
        let res = tokio::time::timeout(
            std::time::Duration::from_secs(20),
            pending
                .client
                .check_password(pw_token, req.password.as_bytes()),
        )
        .await;

        match res {
            Ok(Ok(_user)) => {
                let profile = finalize_login_slot(&state, slot, cfg.api_id, pending).await?;
                return Ok(Json(serde_json::json!({
                    "status": "authorized",
                    "user_id": profile.user_id,
                    "name": profile.name,
                    "username": profile.username,
                    "phone": profile.phone,
                    "is_premium": profile.is_premium,
                })));
            }
            Ok(Err(SignInError::InvalidPassword(new_token))) => {
                pending.password_token = Some(new_token);
                state
                    .pool
                    .restore_pending_login(req.login_token_id, pending)
                    .await;
                return Err(api_err(
                    StatusCode::BAD_REQUEST,
                    "INVALID_PASSWORD",
                    "Incorrect 2FA password",
                ));
            }
            Ok(Err(SignInError::Other(ref err))) if !retried_srp && err.is("SRP_ID_INVALID") => {
                retried_srp = true;
                pw_token =
                    match fetch_password_token(&pending.client, "TWO_FA_ERROR", "TWO_FA_TIMEOUT")
                        .await
                    {
                        Ok(token) => token,
                        Err(e) => {
                            pending.abort();
                            return Err(e);
                        }
                    };
            }
            Ok(Err(e)) => {
                pending.abort();
                return Err(api_err(
                    StatusCode::BAD_GATEWAY,
                    "TWO_FA_ERROR",
                    format!("{e}"),
                ));
            }
            Err(_) => {
                pending.abort();
                return Err(api_err(
                    StatusCode::GATEWAY_TIMEOUT,
                    "TWO_FA_TIMEOUT",
                    "2FA verification timed out",
                ));
            }
        }
    }
}

#[derive(Deserialize)]
struct QrPollRequest {
    slot: usize,
    login_token_id: String,
}

fn encode_qr_login_url(token: &[u8]) -> String {
    format!("tg://login?token={}", URL_SAFE_NO_PAD.encode(token))
}

async fn process_qr_login_outcome(
    state: &AppState,
    slot: usize,
    api_id: i32,
    login_token_id: String,
    mut pending: PendingLogin,
    res: Result<
        Result<tl::enums::auth::LoginToken, grammers_mtsender::InvocationError>,
        tokio::time::error::Elapsed,
    >,
) -> Result<Json<serde_json::Value>, ApiError> {
    let res = match res {
        Ok(Ok(tl::enums::auth::LoginToken::MigrateTo(m))) => {
            let session = Arc::clone(&pending.session);
            pending.abort();
            if let Err(e) = session.set_home_dc_id(m.dc_id).await {
                return Err(api_err(
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "SESSION_DC_ERROR",
                    e.to_string(),
                ));
            }
            let sender_pool = SenderPool::with_configuration(
                Arc::clone(&session),
                api_id,
                make_connection_params(),
            );
            let handle = sender_pool.handle;
            let join = tokio::spawn(sender_pool.runner.run());
            let client = Client::new(handle);
            pending = PendingLogin {
                slot,
                session,
                client: client.clone(),
                runner_abort: join.abort_handle(),
                login_token: None,
                password_token: None,
            };
            tokio::time::timeout(
                std::time::Duration::from_secs(20),
                client.invoke(&tl::functions::auth::ImportLoginToken { token: m.token }),
            )
            .await
        }
        other => other,
    };

    match res {
        Ok(Ok(tl::enums::auth::LoginToken::Token(tok))) => {
            let url = encode_qr_login_url(&tok.token);
            let expires = tok.expires;
            state
                .pool
                .restore_pending_login(login_token_id.clone(), pending)
                .await;
            Ok(Json(serde_json::json!({
                "status": "pending",
                "login_token_id": login_token_id,
                "url": url,
                "expires": expires,
            })))
        }
        Ok(Ok(tl::enums::auth::LoginToken::MigrateTo(_))) => {
            pending.abort();
            Err(api_err(
                StatusCode::BAD_GATEWAY,
                "QR_MIGRATION_ERROR",
                "Unexpected nested DC migration during QR login",
            ))
        }
        Ok(Ok(tl::enums::auth::LoginToken::Success(_))) => {
            let profile = finalize_login_slot(state, slot, api_id, pending).await?;
            Ok(Json(serde_json::json!({
                "status": "authorized",
                "user_id": profile.user_id,
                "name": profile.name,
                "username": profile.username,
                "phone": profile.phone,
                "is_premium": profile.is_premium,
            })))
        }
        Ok(Err(err)) if err.is("SESSION_PASSWORD_NEEDED") => {
            let pw_token =
                match fetch_password_token(&pending.client, "QR_2FA_ERROR", "QR_2FA_TIMEOUT").await
                {
                    Ok(token) => token,
                    Err(e) => {
                        pending.abort();
                        return Err(e);
                    }
                };
            let hint = pw_token.hint().map(|s| s.to_string());
            pending.password_token = Some(pw_token);
            state
                .pool
                .restore_pending_login(login_token_id.clone(), pending)
                .await;
            Ok(Json(serde_json::json!({
                "status": "2fa_required",
                "login_token_id": login_token_id,
                "hint": hint,
            })))
        }
        Ok(Err(err)) if err.is("AUTH_TOKEN_EXPIRED") || err.is("AUTH_TOKEN_INVALID") => {
            pending.abort();
            Ok(Json(serde_json::json!({
                "status": "expired",
            })))
        }
        Ok(Err(err)) => {
            let err_str = format!("{err:?}");
            state
                .pool
                .restore_pending_login(login_token_id, pending)
                .await;
            if let Some(secs) = extract_flood_wait_secs(&err_str) {
                return Err(api_flood_wait_err(
                    secs,
                    format!("Please wait {secs} seconds before retrying QR login"),
                ));
            }
            Err(api_err(
                StatusCode::BAD_GATEWAY,
                "QR_LOGIN_ERROR",
                format!("{err}"),
            ))
        }
        Err(_) => {
            state
                .pool
                .restore_pending_login(login_token_id, pending)
                .await;
            Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "QR_LOGIN_TIMEOUT",
                "Timed out communicating with Telegram for QR login",
            ))
        }
    }
}

async fn qr_start_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<SlotRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot = validate_slot(req.slot)?;
    let cfg = require_api_config(&state).await?;

    let session = Arc::new(
        state
            .pool
            .new_staged_slot_session(&state.files_dir, slot)
            .map_err(|e| api_err(StatusCode::BAD_REQUEST, "INVALID_SLOT", e.to_string()))?,
    );
    let sender_pool =
        SenderPool::with_configuration(Arc::clone(&session), cfg.api_id, make_connection_params());
    let handle = sender_pool.handle;
    let join = tokio::spawn(sender_pool.runner.run());
    let client = Client::new(handle);

    let export_req = tl::functions::auth::ExportLoginToken {
        api_id: cfg.api_id,
        api_hash: cfg.api_hash.clone(),
        except_ids: vec![],
    };
    let res = tokio::time::timeout(
        std::time::Duration::from_secs(20),
        client.invoke(&export_req),
    )
    .await;

    let login_token_id = random_hex_id(16).map_err(|e| {
        client.disconnect();
        join.abort();
        api_err(StatusCode::INTERNAL_SERVER_ERROR, "CSPRNG_ERROR", e)
    })?;
    let pending = PendingLogin {
        slot,
        session,
        client,
        runner_abort: join.abort_handle(),
        login_token: None,
        password_token: None,
    };

    let outcome = process_qr_login_outcome(
        &state,
        slot,
        cfg.api_id,
        login_token_id.clone(),
        pending,
        res,
    )
    .await;

    if outcome.is_err() {
        if let Some(orphan) = state.pool.take_pending_login(&login_token_id).await {
            orphan.abort();
        }
    }
    outcome
}

async fn qr_poll_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<QrPollRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot = validate_slot(req.slot)?;
    let cfg = require_api_config(&state).await?;
    let pending = state
        .pool
        .take_pending_login(&req.login_token_id)
        .await
        .ok_or_else(|| {
            api_err(
                StatusCode::NOT_FOUND,
                "LOGIN_TOKEN_NOT_FOUND",
                "Invalid or expired login_token_id",
            )
        })?;

    if pending.slot != slot {
        state
            .pool
            .restore_pending_login(req.login_token_id, pending)
            .await;
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "SLOT_MISMATCH",
            "login_token_id belongs to another slot",
        ));
    }

    if let Some(ref pw_token) = pending.password_token {
        let hint = pw_token.hint().map(|s| s.to_string());
        state
            .pool
            .restore_pending_login(req.login_token_id.clone(), pending)
            .await;
        return Ok(Json(serde_json::json!({
            "status": "2fa_required",
            "login_token_id": req.login_token_id,
            "hint": hint,
        })));
    }

    let export_req = tl::functions::auth::ExportLoginToken {
        api_id: cfg.api_id,
        api_hash: cfg.api_hash.clone(),
        except_ids: vec![],
    };
    let res = tokio::time::timeout(
        std::time::Duration::from_secs(20),
        pending.client.invoke(&export_req),
    )
    .await;

    process_qr_login_outcome(&state, slot, cfg.api_id, req.login_token_id, pending, res).await
}

async fn logout_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<SlotRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot = validate_slot(req.slot)?;
    if let Some(entry) = state.pool.get_slot(slot).await {
        let (express_client, _) = entry.express_client_and_handle();
        let _ = tokio::time::timeout(std::time::Duration::from_secs(5), express_client.sign_out())
            .await;
    }
    state.pool.remove_slot(slot).await;
    state.stream_engine.clear_authed_dcs_for_slot(slot).await;
    let path = session_file_path(&state.files_dir, slot);
    if path.exists() {
        let _ = std::fs::remove_file(&path);
    }
    Ok(Json(serde_json::json!({ "success": true })))
}

#[derive(Deserialize)]
struct DialogsQuery {
    limit: Option<usize>,
    query: Option<String>,
}

#[derive(Serialize)]
struct DialogDto {
    chat_id: i64,
    title: String,
    username: Option<String>,
    kind: &'static str,
    unread_count: i32,
    is_forum: bool,
}

const MTPROTO_RPC_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(15);
const MTPROTO_STREAM_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(20);

async fn dialogs_handler(
    State(state): State<Arc<AppState>>,
    Query(q): Query<DialogsQuery>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let slot0 = state.pool.primary_slot().await.ok_or_else(|| {
        api_err(
            StatusCode::SERVICE_UNAVAILABLE,
            "NO_PRIMARY_ACCOUNT",
            "Slot 0 primary account not connected",
        )
    })?;
    let (client, _) = slot0.express_client_and_handle();
    let self_user_id = slot0.self_user_id().await;

    let limit = q.query_limit();
    let filter_q = q
        .query
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.to_lowercase());

    check_slot_cooldown_for_http(&state, 0).await?;
    let mut iter = if filter_q.is_some() {
        client.iter_dialogs()
    } else {
        client.iter_dialogs().limit(limit)
    };
    let mut dialogs = Vec::new();
    let dialogs_deadline = tokio::time::Instant::now() + MTPROTO_STREAM_TIMEOUT;

    while let Some(dialog) = match tokio::time::timeout_at(dialogs_deadline, iter.next()).await {
        Ok(Ok(d)) => d,
        Ok(Err(e)) => {
            return Err(map_mtproto_err(&state, 0, "DIALOGS_FAILED", e.to_string()).await);
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "DIALOGS_TIMEOUT",
                "Timed out fetching dialogs",
            ));
        }
    } {
        let Some(chat_id) = dialog.peer_id().bot_api_dialog_id() else {
            continue;
        };
        let peer = dialog.peer();
        let is_self = match peer {
            Peer::User(u) => u.is_self() || self_user_id == Some(chat_id),
            _ => false,
        };
        let title = match peer {
            Peer::User(u) => {
                if is_self {
                    "Saved Messages".to_string()
                } else {
                    let full = u.full_name();
                    if full.trim().is_empty() {
                        u.username().unwrap_or("User").to_string()
                    } else {
                        full
                    }
                }
            }
            _ => peer.name().unwrap_or("Chat").to_string(),
        };
        let username = peer.username().map(|s| s.to_string());
        let kind = match peer {
            Peer::User(u) => {
                if is_self {
                    "saved_messages"
                } else if u.is_bot() {
                    "bot"
                } else {
                    "user"
                }
            }
            Peer::Group(_) => "group",
            Peer::Channel(_) | Peer::Community(_) => "channel",
        };
        let unread_count = match &dialog.raw {
            tl::enums::Dialog::Dialog(d) => d.unread_count,
            _ => 0,
        };
        let is_forum = match peer {
            Peer::Group(g) => matches!(&g.raw, tl::enums::Chat::Channel(c) if c.forum),
            Peer::Channel(c) => c.raw.forum,
            _ => false,
        };

        if let Some(ref needle) = filter_q {
            let title_match = title.to_lowercase().contains(needle);
            let user_match = username
                .as_deref()
                .map(|u| u.to_lowercase().contains(needle))
                .unwrap_or(false);
            if !title_match && !user_match {
                continue;
            }
        }

        dialogs.push(DialogDto {
            chat_id,
            title,
            username,
            kind,
            unread_count,
            is_forum,
        });
        if dialogs.len() >= limit {
            break;
        }
    }

    Ok(Json(serde_json::json!({ "dialogs": dialogs })))
}

impl DialogsQuery {
    fn query_limit(&self) -> usize {
        self.limit.unwrap_or(100).clamp(1, 500)
    }
}

async fn resolve_peer_ref(
    state: &AppState,
    chat_id: i64,
) -> Result<(Arc<crate::session::SlotEntry>, PeerRef), ApiError> {
    let slot0 = state.pool.primary_slot().await.ok_or_else(|| {
        api_err(
            StatusCode::SERVICE_UNAVAILABLE,
            "NO_PRIMARY_ACCOUNT",
            "Slot 0 primary account not connected",
        )
    })?;
    let peer_ref = slot0
        .resolve_peer_ref_with_dialogs(chat_id)
        .await
        .map_err(|e| {
            let status = if e.starts_with("Invalid chat_id:") {
                StatusCode::BAD_REQUEST
            } else {
                StatusCode::BAD_GATEWAY
            };
            let code = if status == StatusCode::BAD_REQUEST {
                "INVALID_CHAT_ID"
            } else {
                "RESOLVE_PEER_FAILED"
            };
            api_err(status, code, e)
        })?;
    Ok((slot0, peer_ref))
}

#[derive(Deserialize)]
struct ForumTopicsQuery {
    limit: Option<i32>,
}

#[derive(Serialize)]
struct ForumTopicDto {
    id: i32,
    title: String,
    icon_color: Option<i32>,
    icon_emoji_id: Option<i64>,
    unread_count: i32,
    last_date: i64,
    closed: bool,
    pinned: bool,
}

async fn forum_topics_handler(
    State(state): State<Arc<AppState>>,
    AxumPath(chat_id): AxumPath<i64>,
    Query(q): Query<ForumTopicsQuery>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let (slot0, peer_ref) = resolve_peer_ref(&state, chat_id).await?;
    let limit = q.limit.unwrap_or(100).clamp(1, 100);
    let req = tl::functions::messages::GetForumTopics {
        peer: peer_ref.into(),
        q: None,
        offset_date: 0,
        offset_id: 0,
        offset_topic: 0,
        limit,
    };
    check_slot_cooldown_for_http(&state, 0).await?;
    let (express_client, _) = slot0.express_client_and_handle();
    let res = match tokio::time::timeout(MTPROTO_RPC_TIMEOUT, express_client.invoke(&req)).await {
        Ok(Ok(r)) => r,
        Ok(Err(e)) => match &e {
            grammers_mtsender::InvocationError::Rpc(rpc) if rpc.is("CHANNEL_FORUM_MISSING") => {
                return Err(api_err(
                    StatusCode::BAD_REQUEST,
                    "NOT_A_FORUM",
                    e.to_string(),
                ));
            }
            grammers_mtsender::InvocationError::Rpc(rpc)
                if rpc.is("CHAT_ID_INVALID")
                    || rpc.is("CHANNEL_INVALID")
                    || rpc.is("PEER_ID_INVALID") =>
            {
                return Err(api_err(
                    StatusCode::BAD_REQUEST,
                    "INVALID_PEER",
                    e.to_string(),
                ));
            }
            _ => {
                return Err(map_mtproto_err(&state, 0, "TOPICS_FAILED", e.to_string()).await);
            }
        },
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "TOPICS_TIMEOUT",
                "Timed out fetching forum topics",
            ));
        }
    };

    let tl::enums::messages::ForumTopics::Topics(ft) = res;
    let mut msg_dates: HashMap<i32, i64> = HashMap::new();
    for m in ft.messages {
        match m {
            tl::enums::Message::Message(msg) => {
                msg_dates.insert(msg.id, msg.date as i64);
            }
            tl::enums::Message::Service(msg) => {
                msg_dates.insert(msg.id, msg.date as i64);
            }
            tl::enums::Message::Empty(_) => {}
        }
    }

    let mut seen_topic_ids: HashSet<i32> = HashSet::new();
    let topics: Vec<ForumTopicDto> = ft
        .topics
        .into_iter()
        .filter_map(|t| match t {
            tl::enums::ForumTopic::Topic(topic) => {
                if !seen_topic_ids.insert(topic.id) {
                    return None;
                }
                let last_date = msg_dates
                    .get(&topic.top_message)
                    .copied()
                    .unwrap_or(topic.date as i64);
                Some(ForumTopicDto {
                    id: topic.id,
                    title: topic.title,
                    icon_color: Some(topic.icon_color),
                    icon_emoji_id: topic.icon_emoji_id,
                    unread_count: topic.unread_count,
                    last_date,
                    closed: topic.closed,
                    pinned: topic.pinned,
                })
            }
            tl::enums::ForumTopic::Deleted(_) => None,
        })
        .collect();

    Ok(Json(serde_json::json!({ "topics": topics })))
}

#[derive(Deserialize)]
struct MessagesQuery {
    limit: Option<usize>,
    offset_id: Option<i32>,
    filter: Option<String>,
    q: Option<String>,
    topic_id: Option<i32>,
}

#[derive(Serialize)]
struct MediaDto {
    kind: &'static str,
    filename: Option<String>,
    mime_type: String,
    size_bytes: u64,
    duration_secs: Option<f64>,
    width: Option<i32>,
    height: Option<i32>,
    dc_id: i32,
    doc_id: i64,
    access_hash: i64,
    file_ref_b64: String,
    has_thumb: bool,
}

#[derive(Serialize)]
struct MessageDto {
    message_id: i32,
    chat_id: i64,
    date: i64,
    sender_name: String,
    text: String,
    links: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    media: Option<MediaDto>,
}

fn is_video_filename(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.ends_with(".mp4")
        || lower.ends_with(".mkv")
        || lower.ends_with(".avi")
        || lower.ends_with(".mov")
        || lower.ends_with(".webm")
        || lower.ends_with(".m4v")
        || lower.ends_with(".ts")
        || lower.ends_with(".flv")
}

fn utf16_slice(text: &str, offset: i32, length: i32) -> Option<String> {
    if offset < 0 || length <= 0 {
        return None;
    }
    let units: Vec<u16> = text.encode_utf16().collect();
    let start = offset as usize;
    let end = start.saturating_add(length as usize).min(units.len());
    if start >= end {
        return None;
    }
    Some(String::from_utf16_lossy(&units[start..end]))
}

fn extract_links(msg: &grammers_client::message::Message) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut links = Vec::new();
    let text = msg.text();

    if let Some(entities) = msg.fmt_entities() {
        for ent in entities {
            match ent {
                tl::enums::MessageEntity::Url(u) => {
                    if let Some(s) = utf16_slice(text, u.offset, u.length) {
                        let trimmed = s.trim().to_string();
                        if !trimmed.is_empty() && seen.insert(trimmed.clone()) {
                            links.push(trimmed);
                        }
                    }
                }
                tl::enums::MessageEntity::TextUrl(u) => {
                    let trimmed = u.url.trim().to_string();
                    if !trimmed.is_empty() && seen.insert(trimmed.clone()) {
                        links.push(trimmed);
                    }
                }
                _ => {}
            }
        }
    }

    if let Some(Media::WebPage(wp)) = msg.media() {
        if let tl::enums::WebPage::Page(page) = &wp.raw.webpage {
            let trimmed = page.url.trim().to_string();
            if !trimmed.is_empty() && seen.insert(trimmed.clone()) {
                links.push(trimmed);
            }
        }
    }

    links
}

fn serialize_media(msg: &grammers_client::message::Message) -> Option<MediaDto> {
    match msg.media()? {
        Media::Document(doc) => {
            let tl::enums::Document::Document(d) = doc.raw.document.as_ref()? else {
                return None;
            };
            let filename = doc.name().map(|s| s.to_string());
            let mime = if d.mime_type.is_empty() {
                "application/octet-stream".to_string()
            } else {
                d.mime_type.clone()
            };
            let kind = if doc.raw.video
                || mime.starts_with("video/")
                || filename.as_deref().map(is_video_filename).unwrap_or(false)
            {
                "video"
            } else if doc.raw.voice {
                "voice"
            } else if mime.starts_with("audio/") {
                "audio"
            } else {
                "document"
            };
            let (width, height) = doc
                .resolution()
                .map(|(w, h)| (Some(w), Some(h)))
                .unwrap_or((None, None));
            let has_thumb = !doc.thumbs().is_empty();
            Some(MediaDto {
                kind,
                filename,
                mime_type: mime,
                size_bytes: d.size.max(0) as u64,
                duration_secs: doc.duration(),
                width,
                height,
                dc_id: d.dc_id,
                doc_id: d.id,
                access_hash: d.access_hash,
                file_ref_b64: BASE64_STD.encode(&d.file_reference),
                has_thumb,
            })
        }
        Media::Sticker(st) => {
            let tl::enums::Document::Document(d) = st.document.raw.document.as_ref()? else {
                return None;
            };
            let (width, height) = st
                .document
                .resolution()
                .map(|(w, h)| (Some(w), Some(h)))
                .unwrap_or((None, None));
            Some(MediaDto {
                kind: "sticker",
                filename: st.document.name().map(|s| s.to_string()),
                mime_type: if d.mime_type.is_empty() {
                    "image/webp".to_string()
                } else {
                    d.mime_type.clone()
                },
                size_bytes: d.size.max(0) as u64,
                duration_secs: None,
                width,
                height,
                dc_id: d.dc_id,
                doc_id: d.id,
                access_hash: d.access_hash,
                file_ref_b64: BASE64_STD.encode(&d.file_reference),
                has_thumb: !st.document.thumbs().is_empty(),
            })
        }
        Media::Photo(photo) => {
            let tl::enums::Photo::Photo(p) = photo.raw.photo.as_ref()? else {
                return None;
            };
            let thumbs = photo.thumbs();
            let (mut width, mut height) = (None, None);
            let mut max_size = 0u64;
            for t in &thumbs {
                let sz = t.size() as u64;
                if sz >= max_size {
                    max_size = sz;
                    match t {
                        PhotoSize::Size(s) => {
                            width = Some(s.width);
                            height = Some(s.height);
                        }
                        PhotoSize::Cached(c) => {
                            width = Some(c.width);
                            height = Some(c.height);
                        }
                        PhotoSize::Progressive(pr) => {
                            width = Some(pr.width);
                            height = Some(pr.height);
                        }
                        _ => {}
                    }
                }
            }
            Some(MediaDto {
                kind: "photo",
                filename: Some(format!("photo_{}.jpg", p.id)),
                mime_type: "image/jpeg".to_string(),
                size_bytes: max_size,
                duration_secs: None,
                width,
                height,
                dc_id: p.dc_id,
                doc_id: p.id,
                access_hash: p.access_hash,
                file_ref_b64: BASE64_STD.encode(&p.file_reference),
                has_thumb: !thumbs.is_empty(),
            })
        }
        _ => None,
    }
}

fn serialize_message(chat_id: i64, msg: &grammers_client::message::Message) -> MessageDto {
    let sender_name = if let Some(sender) = msg.sender() {
        match sender {
            Peer::User(u) => {
                let full = u.full_name();
                if full.trim().is_empty() {
                    u.username().unwrap_or("User").to_string()
                } else {
                    full
                }
            }
            other => other.name().unwrap_or("Channel").to_string(),
        }
    } else if let Some(author) = msg.post_author() {
        author.to_string()
    } else if let Some(peer) = msg.peer() {
        peer.name().unwrap_or("Channel").to_string()
    } else {
        String::new()
    };

    MessageDto {
        message_id: msg.id(),
        chat_id,
        date: msg.date().as_second(),
        sender_name,
        text: msg.text().to_string(),
        links: extract_links(msg),
        media: serialize_media(msg),
    }
}

fn unpack_raw_messages(
    res: tl::enums::messages::Messages,
) -> (
    Vec<tl::enums::Message>,
    Vec<tl::enums::User>,
    Vec<tl::enums::Chat>,
) {
    match res {
        tl::enums::messages::Messages::Messages(m) => (m.messages, m.users, m.chats),
        tl::enums::messages::Messages::Slice(m) => (m.messages, m.users, m.chats),
        tl::enums::messages::Messages::ChannelMessages(m) => (m.messages, m.users, m.chats),
        tl::enums::messages::Messages::NotModified(_) => (Vec::new(), Vec::new(), Vec::new()),
    }
}

fn build_name_maps(
    users: Vec<tl::enums::User>,
    chats: Vec<tl::enums::Chat>,
) -> (HashMap<i64, String>, HashMap<i64, String>) {
    let mut user_names = HashMap::new();
    for u in users {
        if let tl::enums::User::User(user) = u {
            let full = match (&user.first_name, &user.last_name) {
                (Some(f), Some(l)) if !l.trim().is_empty() => format!("{} {}", f.trim(), l.trim()),
                (Some(f), _) => f.trim().to_string(),
                (None, Some(l)) => l.trim().to_string(),
                (None, None) => String::new(),
            };
            let name = if full.is_empty() {
                user.username.unwrap_or_else(|| "User".to_string())
            } else {
                full
            };
            user_names.insert(user.id, name);
        }
    }
    let mut chat_names = HashMap::new();
    for c in chats {
        match c {
            tl::enums::Chat::Chat(ch) => {
                chat_names.insert(ch.id, ch.title);
            }
            tl::enums::Chat::Channel(ch) => {
                chat_names.insert(ch.id, ch.title);
            }
            tl::enums::Chat::Forbidden(ch) => {
                chat_names.insert(ch.id, ch.title);
            }
            tl::enums::Chat::ChannelForbidden(ch) => {
                chat_names.insert(ch.id, ch.title);
            }
            tl::enums::Chat::Empty(_) => {}
            _ => {}
        }
    }
    (user_names, chat_names)
}

fn extract_raw_links(
    text: &str,
    entities: Option<&[tl::enums::MessageEntity]>,
    media: Option<&tl::enums::MessageMedia>,
) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut links = Vec::new();
    if let Some(ents) = entities {
        for ent in ents {
            match ent {
                tl::enums::MessageEntity::Url(u) => {
                    if let Some(s) = utf16_slice(text, u.offset, u.length) {
                        let trimmed = s.trim().to_string();
                        if !trimmed.is_empty() && seen.insert(trimmed.clone()) {
                            links.push(trimmed);
                        }
                    }
                }
                tl::enums::MessageEntity::TextUrl(u) => {
                    let trimmed = u.url.trim().to_string();
                    if !trimmed.is_empty() && seen.insert(trimmed.clone()) {
                        links.push(trimmed);
                    }
                }
                _ => {}
            }
        }
    }
    if let Some(tl::enums::MessageMedia::WebPage(wp)) = media {
        if let tl::enums::WebPage::Page(page) = &wp.webpage {
            let trimmed = page.url.trim().to_string();
            if !trimmed.is_empty() && seen.insert(trimmed.clone()) {
                links.push(trimmed);
            }
        }
    }
    links
}

fn serialize_raw_media(media: &tl::enums::MessageMedia) -> Option<MediaDto> {
    match media {
        tl::enums::MessageMedia::Document(doc) => {
            let tl::enums::Document::Document(d) = doc.document.as_ref()? else {
                return None;
            };
            let mut filename: Option<String> = None;
            let mut duration_secs: Option<f64> = None;
            let mut width: Option<i32> = None;
            let mut height: Option<i32> = None;
            let mut is_sticker = false;
            let mut is_voice = doc.voice;
            for attr in &d.attributes {
                match attr {
                    tl::enums::DocumentAttribute::Filename(a) => {
                        filename = Some(a.file_name.clone());
                    }
                    tl::enums::DocumentAttribute::Video(a) => {
                        duration_secs = Some(a.duration);
                        width = Some(a.w);
                        height = Some(a.h);
                    }
                    tl::enums::DocumentAttribute::Audio(a) => {
                        duration_secs = Some(a.duration as f64);
                        if a.voice {
                            is_voice = true;
                        }
                    }
                    tl::enums::DocumentAttribute::ImageSize(a) => {
                        if width.is_none() {
                            width = Some(a.w);
                            height = Some(a.h);
                        }
                    }
                    tl::enums::DocumentAttribute::Sticker(_) => {
                        is_sticker = true;
                    }
                    _ => {}
                }
            }
            let mime = if d.mime_type.is_empty() {
                if is_sticker {
                    "image/webp".to_string()
                } else {
                    "application/octet-stream".to_string()
                }
            } else {
                d.mime_type.clone()
            };
            let kind = if is_sticker {
                "sticker"
            } else if doc.video
                || mime.starts_with("video/")
                || filename.as_deref().map(is_video_filename).unwrap_or(false)
            {
                "video"
            } else if is_voice {
                "voice"
            } else if mime.starts_with("audio/") {
                "audio"
            } else {
                "document"
            };
            let has_thumb = d.thumbs.as_ref().map(|t| !t.is_empty()).unwrap_or(false);
            Some(MediaDto {
                kind,
                filename,
                mime_type: mime,
                size_bytes: d.size.max(0) as u64,
                duration_secs,
                width,
                height,
                dc_id: d.dc_id,
                doc_id: d.id,
                access_hash: d.access_hash,
                file_ref_b64: BASE64_STD.encode(&d.file_reference),
                has_thumb,
            })
        }
        tl::enums::MessageMedia::Photo(photo) => {
            let tl::enums::Photo::Photo(p) = photo.photo.as_ref()? else {
                return None;
            };
            let mut width = None;
            let mut height = None;
            let mut max_size = 0u64;
            for t in &p.sizes {
                let (sz, w, h) = match t {
                    tl::enums::PhotoSize::Size(s) => (s.size.max(0) as u64, Some(s.w), Some(s.h)),
                    tl::enums::PhotoSize::PhotoCachedSize(c) => {
                        (c.bytes.len() as u64, Some(c.w), Some(c.h))
                    }
                    tl::enums::PhotoSize::Progressive(pr) => {
                        let m = pr.sizes.iter().copied().max().unwrap_or(0).max(0) as u64;
                        (m, Some(pr.w), Some(pr.h))
                    }
                    _ => (0, None, None),
                };
                if sz >= max_size {
                    max_size = sz;
                    if w.is_some() {
                        width = w;
                        height = h;
                    }
                }
            }
            Some(MediaDto {
                kind: "photo",
                filename: Some(format!("photo_{}.jpg", p.id)),
                mime_type: "image/jpeg".to_string(),
                size_bytes: max_size,
                duration_secs: None,
                width,
                height,
                dc_id: p.dc_id,
                doc_id: p.id,
                access_hash: p.access_hash,
                file_ref_b64: BASE64_STD.encode(&p.file_reference),
                has_thumb: !p.sizes.is_empty(),
            })
        }
        _ => None,
    }
}

fn serialize_raw_message(
    chat_id: i64,
    msg: &tl::enums::Message,
    user_names: &HashMap<i64, String>,
    chat_names: &HashMap<i64, String>,
) -> Option<MessageDto> {
    let tl::enums::Message::Message(m) = msg else {
        return None;
    };
    let sender_name = match &m.from_id {
        Some(tl::enums::Peer::User(u)) => user_names.get(&u.user_id).cloned(),
        Some(tl::enums::Peer::Chat(c)) => chat_names.get(&c.chat_id).cloned(),
        Some(tl::enums::Peer::Channel(c)) => chat_names.get(&c.channel_id).cloned(),
        None => None,
    }
    .or_else(|| m.post_author.clone())
    .or_else(|| match &m.peer_id {
        tl::enums::Peer::User(u) => user_names.get(&u.user_id).cloned(),
        tl::enums::Peer::Chat(c) => chat_names.get(&c.chat_id).cloned(),
        tl::enums::Peer::Channel(c) => chat_names.get(&c.channel_id).cloned(),
    })
    .unwrap_or_default();

    Some(MessageDto {
        message_id: m.id,
        chat_id,
        date: m.date as i64,
        sender_name,
        text: m.message.clone(),
        links: extract_raw_links(&m.message, m.entities.as_deref(), m.media.as_ref()),
        media: m.media.as_ref().and_then(serialize_raw_media),
    })
}

#[allow(clippy::too_many_arguments)]
async fn fetch_topic_search(
    state: &AppState,
    client: &Client,
    peer_ref: PeerRef,
    topic_id: i32,
    query_str: &str,
    filter: tl::enums::MessagesFilter,
    offset_id: i32,
    limit: usize,
) -> Result<
    (
        Vec<tl::enums::Message>,
        HashMap<i64, String>,
        HashMap<i64, String>,
    ),
    ApiError,
> {
    check_slot_cooldown_for_http(state, 0).await?;
    let req = tl::functions::messages::Search {
        peer: peer_ref.into(),
        q: query_str.to_string(),
        from_id: None,
        saved_peer_id: None,
        saved_reaction: None,
        top_msg_id: Some(topic_id),
        filter,
        min_date: 0,
        max_date: 0,
        offset_id,
        add_offset: 0,
        limit: limit as i32,
        max_id: 0,
        min_id: 0,
        hash: 0,
    };
    let res = match client.invoke(&req).await {
        Ok(r) => r,
        Err(e) => {
            return Err(map_mtproto_err(state, 0, "MESSAGES_FAILED", e.to_string()).await);
        }
    };
    let (messages, users, chats) = unpack_raw_messages(res);
    let (user_names, chat_names) = build_name_maps(users, chats);
    Ok((messages, user_names, chat_names))
}

async fn messages_handler(
    State(state): State<Arc<AppState>>,
    AxumPath(chat_id): AxumPath<i64>,
    Query(q): Query<MessagesQuery>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let (slot0, peer_ref) = resolve_peer_ref(&state, chat_id).await?;
    check_slot_cooldown_for_http(&state, 0).await?;
    let (client, _) = slot0.express_client_and_handle();
    let limit = q.limit.unwrap_or(40).clamp(1, 100);
    let offset_id = q.offset_id.unwrap_or(0);
    let filter_str = q
        .filter
        .as_deref()
        .unwrap_or("all")
        .trim()
        .to_ascii_lowercase();
    let query_str = q.q.as_deref().unwrap_or("").trim().to_string();
    let topic_id = q.topic_id.filter(|&id| id > 0);

    let mut collected: Vec<MessageDto> = Vec::new();
    let mut seen_ids: HashSet<i32> = HashSet::new();

    if let Some(tid) = topic_id {
        if filter_str == "video" {
            let (v_msgs, v_users, v_chats) = fetch_topic_search(
                &state,
                &client,
                peer_ref,
                tid,
                &query_str,
                tl::enums::MessagesFilter::InputMessagesFilterVideo,
                offset_id,
                limit,
            )
            .await?;
            for m in &v_msgs {
                if let Some(dto) = serialize_raw_message(chat_id, m, &v_users, &v_chats) {
                    if dto.media.is_some() && seen_ids.insert(dto.message_id) {
                        collected.push(dto);
                    }
                }
            }
            let (d_msgs, d_users, d_chats) = fetch_topic_search(
                &state,
                &client,
                peer_ref,
                tid,
                &query_str,
                tl::enums::MessagesFilter::InputMessagesFilterDocument,
                offset_id,
                limit,
            )
            .await?;
            for m in &d_msgs {
                if let Some(dto) = serialize_raw_message(chat_id, m, &d_users, &d_chats) {
                    if dto
                        .media
                        .as_ref()
                        .map(|md| md.kind == "video")
                        .unwrap_or(false)
                        && seen_ids.insert(dto.message_id)
                    {
                        collected.push(dto);
                    }
                }
            }
            collected.sort_by_key(|b| std::cmp::Reverse(b.message_id));
            collected.truncate(limit);
        } else if filter_str == "media" {
            let (m_msgs, m_users, m_chats) = fetch_topic_search(
                &state,
                &client,
                peer_ref,
                tid,
                &query_str,
                tl::enums::MessagesFilter::InputMessagesFilterPhotoVideo,
                offset_id,
                limit,
            )
            .await?;
            for m in &m_msgs {
                if let Some(dto) = serialize_raw_message(chat_id, m, &m_users, &m_chats) {
                    if dto.media.is_some() && seen_ids.insert(dto.message_id) {
                        collected.push(dto);
                    }
                }
            }
            let (d_msgs, d_users, d_chats) = fetch_topic_search(
                &state,
                &client,
                peer_ref,
                tid,
                &query_str,
                tl::enums::MessagesFilter::InputMessagesFilterDocument,
                offset_id,
                limit,
            )
            .await?;
            for m in &d_msgs {
                if let Some(dto) = serialize_raw_message(chat_id, m, &d_users, &d_chats) {
                    if dto.media.is_some() && seen_ids.insert(dto.message_id) {
                        collected.push(dto);
                    }
                }
            }
            collected.sort_by_key(|b| std::cmp::Reverse(b.message_id));
            collected.truncate(limit);
        } else if !query_str.is_empty() || tid == 1 {
            let (s_msgs, s_users, s_chats) = fetch_topic_search(
                &state,
                &client,
                peer_ref,
                tid,
                &query_str,
                tl::enums::MessagesFilter::InputMessagesFilterEmpty,
                offset_id,
                limit,
            )
            .await?;
            for m in &s_msgs {
                if let Some(dto) = serialize_raw_message(chat_id, m, &s_users, &s_chats) {
                    if seen_ids.insert(dto.message_id) {
                        collected.push(dto);
                    }
                }
            }
        } else {
            let req = tl::functions::messages::GetReplies {
                peer: peer_ref.into(),
                msg_id: tid,
                offset_id,
                offset_date: 0,
                add_offset: 0,
                limit: limit as i32,
                max_id: 0,
                min_id: 0,
                hash: 0,
            };
            let res = match client.invoke(&req).await {
                Ok(r) => r,
                Err(e) => {
                    return Err(map_mtproto_err(&state, 0, "MESSAGES_FAILED", e.to_string()).await);
                }
            };
            let (r_msgs, r_users, r_chats) = unpack_raw_messages(res);
            let (user_names, chat_names) = build_name_maps(r_users, r_chats);
            for m in &r_msgs {
                if let Some(dto) = serialize_raw_message(chat_id, m, &user_names, &chat_names) {
                    if seen_ids.insert(dto.message_id) {
                        collected.push(dto);
                    }
                }
            }
        }
        return Ok(Json(serde_json::json!({ "messages": collected })));
    }

    if filter_str == "video" {
        let mut v_iter = client
            .search_messages(peer_ref)
            .filter(tl::enums::MessagesFilter::InputMessagesFilterVideo)
            .offset_id(offset_id)
            .limit(limit);
        if !query_str.is_empty() {
            v_iter = v_iter.query(&query_str);
        }
        let mut d_iter = client
            .search_messages(peer_ref)
            .filter(tl::enums::MessagesFilter::InputMessagesFilterDocument)
            .offset_id(offset_id)
            .limit(limit);
        if !query_str.is_empty() {
            d_iter = d_iter.query(&query_str);
        }

        while let Some(m) = v_iter
            .next()
            .await
            .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "MESSAGES_FAILED", e.to_string()))?
        {
            if seen_ids.insert(m.id()) {
                let dto = serialize_message(chat_id, &m);
                if dto.media.is_some() {
                    collected.push(dto);
                }
            }
        }
        while let Some(m) = d_iter
            .next()
            .await
            .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "MESSAGES_FAILED", e.to_string()))?
        {
            if seen_ids.insert(m.id()) {
                let dto = serialize_message(chat_id, &m);
                if dto
                    .media
                    .as_ref()
                    .map(|md| md.kind == "video")
                    .unwrap_or(false)
                {
                    collected.push(dto);
                }
            }
        }
        collected.sort_by_key(|b| std::cmp::Reverse(b.message_id));
        collected.truncate(limit);
    } else if filter_str == "media" {
        let mut m_iter = client
            .search_messages(peer_ref)
            .filter(tl::enums::MessagesFilter::InputMessagesFilterPhotoVideo)
            .offset_id(offset_id)
            .limit(limit);
        if !query_str.is_empty() {
            m_iter = m_iter.query(&query_str);
        }
        let mut d_iter = client
            .search_messages(peer_ref)
            .filter(tl::enums::MessagesFilter::InputMessagesFilterDocument)
            .offset_id(offset_id)
            .limit(limit);
        if !query_str.is_empty() {
            d_iter = d_iter.query(&query_str);
        }

        while let Some(m) = m_iter
            .next()
            .await
            .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "MESSAGES_FAILED", e.to_string()))?
        {
            if seen_ids.insert(m.id()) {
                let dto = serialize_message(chat_id, &m);
                if dto.media.is_some() {
                    collected.push(dto);
                }
            }
        }
        while let Some(m) = d_iter
            .next()
            .await
            .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "MESSAGES_FAILED", e.to_string()))?
        {
            if seen_ids.insert(m.id()) {
                let dto = serialize_message(chat_id, &m);
                if dto.media.is_some() {
                    collected.push(dto);
                }
            }
        }
        collected.sort_by_key(|b| std::cmp::Reverse(b.message_id));
        collected.truncate(limit);
    } else if !query_str.is_empty() {
        let mut s_iter = client
            .search_messages(peer_ref)
            .query(&query_str)
            .offset_id(offset_id)
            .limit(limit);
        while let Some(m) = s_iter
            .next()
            .await
            .map_err(|e| api_err(StatusCode::BAD_GATEWAY, "MESSAGES_FAILED", e.to_string()))?
        {
            if seen_ids.insert(m.id()) {
                collected.push(serialize_message(chat_id, &m));
            }
        }
    } else {
        let mut m_iter = client
            .iter_messages(peer_ref)
            .offset_id(offset_id)
            .limit(limit);
        while let Some(m) = match m_iter.next().await {
            Ok(v) => v,
            Err(e) => {
                return Err(map_mtproto_err(&state, 0, "MESSAGES_FAILED", e.to_string()).await);
            }
        } {
            if seen_ids.insert(m.id()) {
                collected.push(serialize_message(chat_id, &m));
            }
        }
    }

    Ok(Json(serde_json::json!({ "messages": collected })))
}

#[derive(Deserialize)]
struct SendMessageRequest {
    text: String,
    reply_to: Option<i32>,
}

async fn send_message_handler(
    State(state): State<Arc<AppState>>,
    AxumPath(chat_id): AxumPath<i64>,
    Json(req): Json<SendMessageRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    if req.text.trim().is_empty() {
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "EMPTY_MESSAGE",
            "Message text cannot be empty",
        ));
    }
    let (slot0, peer_ref) = resolve_peer_ref(&state, chat_id).await?;
    check_slot_cooldown_for_http(&state, 0).await?;
    let mut input = InputMessage::new().text(req.text);
    if let Some(reply_id) = req.reply_to {
        input = input.reply_to(Some(reply_id));
    }
    let (express_client, _) = slot0.express_client_and_handle();
    let sent = match tokio::time::timeout(
        MTPROTO_RPC_TIMEOUT,
        express_client.send_message(peer_ref, input),
    )
    .await
    {
        Ok(Ok(s)) => s,
        Ok(Err(e)) => {
            return Err(map_mtproto_err(&state, 0, "SEND_FAILED", e.to_string()).await);
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "SEND_TIMEOUT",
                "Timed out sending message",
            ));
        }
    };

    Ok(Json(serde_json::json!({
        "success": true,
        "message_id": sent.id(),
    })))
}

fn detect_thumb_mime(bytes: &[u8]) -> &'static str {
    if bytes.starts_with(b"RIFF") && bytes.get(8..12) == Some(b"WEBP") {
        "image/webp"
    } else if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        "image/png"
    } else if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        "image/gif"
    } else {
        "image/jpeg"
    }
}

async fn download_photo_size_bytes(
    client: &Client,
    thumb: &PhotoSize,
) -> Result<Option<Vec<u8>>, String> {
    if let Some(data) = thumb.to_data() {
        if !data.is_empty() {
            return Ok(Some(data));
        }
    }
    if thumb.to_raw_input_location().is_some() {
        let mut dl = client.iter_download(thumb);
        let mut out = Vec::new();
        let deadline = tokio::time::Instant::now() + MTPROTO_STREAM_TIMEOUT;
        loop {
            match tokio::time::timeout_at(deadline, dl.next()).await {
                Ok(Ok(Some(chunk))) => {
                    out.extend_from_slice(&chunk);
                    if out.len() > 2 * 1024 * 1024 {
                        break;
                    }
                }
                Ok(Ok(None)) => break,
                Ok(Err(e)) => return Err(format!("thumb download failed: {e}")),
                Err(_) => return Err("thumb download timed out".to_string()),
            }
        }
        if !out.is_empty() {
            return Ok(Some(out));
        }
    }
    Ok(None)
}

async fn thumb_handler(
    State(state): State<Arc<AppState>>,
    AxumPath((chat_id, message_id)): AxumPath<(i64, i32)>,
) -> Result<Response, ApiError> {
    if let Some(cached) = state.disk_cache.get_thumb_async(chat_id, message_id).await {
        let mime = detect_thumb_mime(&cached);
        return Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, mime)
            .header(header::CONTENT_LENGTH, cached.len().to_string())
            .header(header::CACHE_CONTROL, "max-age=86400")
            .body(Body::from(cached))
            .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "RESP_ERR", e.to_string()));
    }

    let _meta_permit = state
        .meta_rpc_semaphore
        .acquire()
        .await
        .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "SEM_ERR", e.to_string()))?;
    let (slot0, peer_ref) = resolve_peer_ref(&state, chat_id).await?;
    check_slot_cooldown_for_http(&state, 0).await?;
    let (express_client, _) = slot0.express_client_and_handle();
    let peer_ref = crate::session::normalize_peer_ref_for_messages(chat_id, peer_ref);
    let msgs = match tokio::time::timeout(
        MTPROTO_RPC_TIMEOUT,
        express_client.get_messages_by_id(peer_ref, &[message_id]),
    )
    .await
    {
        Ok(Ok(m)) => m,
        Ok(Err(e)) => {
            return Err(map_mtproto_err(&state, 0, "THUMB_FETCH_FAILED", e.to_string()).await);
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "THUMB_FETCH_TIMEOUT",
                "Timed out fetching message for thumbnail",
            ));
        }
    };
    let msg = msgs.into_iter().flatten().next().ok_or_else(|| {
        api_err(
            StatusCode::NOT_FOUND,
            "MESSAGE_NOT_FOUND",
            "Message not found",
        )
    })?;

    let thumbs: Vec<PhotoSize> = match msg.media() {
        Some(Media::Photo(p)) => p.thumbs(),
        Some(Media::Document(d)) => d.thumbs(),
        Some(Media::Sticker(s)) => s.document.thumbs(),
        _ => Vec::new(),
    };
    if thumbs.is_empty() {
        return Err(api_err(
            StatusCode::NOT_FOUND,
            "NO_THUMBNAIL",
            "No thumbnail available",
        ));
    }

    let mut downloadable: Vec<(usize, &PhotoSize)> = thumbs
        .iter()
        .enumerate()
        .filter(|(_, t)| {
            matches!(
                t,
                PhotoSize::Size(_) | PhotoSize::Progressive(_) | PhotoSize::Cached(_)
            )
        })
        .collect();
    downloadable.sort_by_key(|(_, t)| t.size());

    let preferred_idx = downloadable
        .iter()
        .position(|(_, t)| {
            let pt = t.photo_type();
            pt == "m" || pt == "x"
        })
        .or_else(|| downloadable.len().checked_sub(1));

    let mut ordered_candidates: Vec<&PhotoSize> = Vec::with_capacity(downloadable.len());
    if let Some(p_idx) = preferred_idx {
        ordered_candidates.push(downloadable[p_idx].1);
        for (i, (_, t)) in downloadable.iter().enumerate().rev() {
            if i != p_idx {
                ordered_candidates.push(*t);
            }
        }
    }

    let mut thumb_bytes = None;
    let mut last_dl_err: Option<String> = None;
    for candidate in ordered_candidates {
        match download_photo_size_bytes(&express_client, candidate).await {
            Ok(Some(bytes)) => {
                thumb_bytes = Some(bytes);
                break;
            }
            Ok(None) => {}
            Err(e) => {
                if let Some(secs) = extract_flood_wait_secs(&e) {
                    state.pacer.report_flood_wait(0, secs).await;
                    state.telemetry.record_flood_wait(0, secs);
                    return Err(api_flood_wait_err(secs, format!("FLOOD_WAIT_{secs}: {e}")));
                }
                last_dl_err = Some(e);
            }
        }
    }
    if thumb_bytes.is_none() {
        for t in &thumbs {
            if let Some(data) = t.to_data() {
                if !data.is_empty() {
                    thumb_bytes = Some(data);
                    break;
                }
            }
        }
    }

    let bytes = thumb_bytes.ok_or_else(|| {
        let msg = last_dl_err.unwrap_or_else(|| "Failed to load thumbnail".to_string());
        api_err(StatusCode::NOT_FOUND, "THUMB_UNAVAILABLE", msg)
    })?;
    state
        .disk_cache
        .put_thumb_async(chat_id, message_id, Bytes::from(bytes.clone()))
        .await;
    let mime = detect_thumb_mime(&bytes);

    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, mime)
        .header(header::CONTENT_LENGTH, bytes.len().to_string())
        .header(header::CACHE_CONTROL, "max-age=86400")
        .body(Body::from(bytes))
        .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "RESP_ERR", e.to_string()))
}

async fn chat_photo_handler(
    State(state): State<Arc<AppState>>,
    AxumPath(chat_id): AxumPath<i64>,
) -> Result<Response, ApiError> {
    if let Some(cached) = state.disk_cache.get_thumb_async(chat_id, 0).await {
        return Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, "image/jpeg")
            .header(header::CONTENT_LENGTH, cached.len().to_string())
            .header(header::CACHE_CONTROL, "max-age=86400")
            .body(Body::from(cached))
            .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "RESP_ERR", e.to_string()));
    }

    let _meta_permit = state
        .meta_rpc_semaphore
        .acquire()
        .await
        .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "SEM_ERR", e.to_string()))?;
    let (slot0, peer_ref) = resolve_peer_ref(&state, chat_id).await?;
    check_slot_cooldown_for_http(&state, 0).await?;
    let (express_client, _) = slot0.express_client_and_handle();
    let peer = match tokio::time::timeout(
        MTPROTO_RPC_TIMEOUT,
        express_client.resolve_peer(peer_ref),
    )
    .await
    {
        Ok(Ok(p)) => p,
        Ok(Err(e)) => {
            return Err(map_mtproto_err(&state, 0, "PEER_RESOLVE_FAILED", e.to_string()).await);
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "PEER_RESOLVE_TIMEOUT",
                "Timed out resolving peer",
            ));
        }
    };

    let chat_photo = match tokio::time::timeout(MTPROTO_RPC_TIMEOUT, peer.photo(false)).await {
        Ok(Ok(Some(p))) => p,
        Ok(Ok(None)) => {
            return Err(api_err(
                StatusCode::NOT_FOUND,
                "NO_CHAT_PHOTO",
                "Chat has no profile photo",
            ));
        }
        Ok(Err(e)) => {
            return Err(map_mtproto_err(&state, 0, "PHOTO_META_FAILED", e.to_string()).await);
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "PHOTO_META_TIMEOUT",
                "Timed out fetching chat photo metadata",
            ));
        }
    };

    let mut dl = express_client.iter_download(&chat_photo);
    let mut bytes = Vec::new();
    let deadline = tokio::time::Instant::now() + MTPROTO_STREAM_TIMEOUT;
    while let Some(chunk) = match tokio::time::timeout_at(deadline, dl.next()).await {
        Ok(Ok(c)) => c,
        Ok(Err(e)) => {
            return Err(map_mtproto_err(&state, 0, "PHOTO_DOWNLOAD_FAILED", e.to_string()).await);
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "PHOTO_DOWNLOAD_TIMEOUT",
                "Timed out downloading chat photo",
            ));
        }
    } {
        bytes.extend_from_slice(&chunk);
        if bytes.len() > 2 * 1024 * 1024 {
            break;
        }
    }
    if bytes.is_empty() {
        return Err(api_err(
            StatusCode::NOT_FOUND,
            "NO_CHAT_PHOTO",
            "Empty chat photo",
        ));
    }
    state
        .disk_cache
        .put_thumb_async(chat_id, 0, Bytes::from(bytes.clone()))
        .await;

    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "image/jpeg")
        .header(header::CONTENT_LENGTH, bytes.len().to_string())
        .header(header::CACHE_CONTROL, "max-age=86400")
        .body(Body::from(bytes))
        .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "RESP_ERR", e.to_string()))
}

#[derive(Deserialize)]
struct StreamUrlRequest {
    chat_id: i64,
    message_id: i32,
    filename: Option<String>,
    /// Phase 3: playback session ID to correlate all requests within a playback session.
    session_id: Option<String>,
    /// Phase 3: playback generation - incremented on every seek/resume to invalidate obsolete reads.
    generation_id: Option<u64>,
}

async fn ensure_media_meta(
    state: &AppState,
    chat_id: i64,
    message_id: i32,
    override_filename: Option<&str>,
) -> Result<MediaStreamMeta, ApiError> {
    if let Some(mut existing) = state
        .stream_engine
        .get_media_meta(chat_id, message_id)
        .await
    {
        if let Some(name) = override_filename.filter(|s| !s.trim().is_empty()) {
            existing.filename = name.to_string();
        }
        return Ok(existing);
    }

    let _meta_permit = state
        .meta_rpc_semaphore
        .acquire()
        .await
        .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "SEM_ERR", e.to_string()))?;
    let (slot0, peer_ref) = resolve_peer_ref(state, chat_id).await?;
    check_slot_cooldown_for_http(state, 0).await?;
    let peer_ref = crate::session::normalize_peer_ref_for_messages(chat_id, peer_ref);
    let (express_client, _) = slot0.express_client_and_handle();
    let msgs = match tokio::time::timeout(
        MTPROTO_RPC_TIMEOUT,
        express_client.get_messages_by_id(peer_ref, &[message_id]),
    )
    .await
    {
        Ok(Ok(m)) => m,
        Ok(Err(e)) => {
            return Err(map_mtproto_err(state, 0, "MESSAGE_FETCH_FAILED", e.to_string()).await);
        }
        Err(_) => {
            return Err(api_err(
                StatusCode::GATEWAY_TIMEOUT,
                "MESSAGE_FETCH_TIMEOUT",
                "Timed out fetching message metadata",
            ));
        }
    };
    let msg = msgs.into_iter().flatten().next().ok_or_else(|| {
        api_err(
            StatusCode::NOT_FOUND,
            "MESSAGE_NOT_FOUND",
            "Message not found",
        )
    })?;

    let meta =
        extract_stream_meta_from_message(chat_id, &msg, override_filename).ok_or_else(|| {
            api_err(
                StatusCode::BAD_REQUEST,
                "NO_STREAMABLE_MEDIA",
                "Message contains no streamable media",
            )
        })?;
    state.stream_engine.put_media_meta(meta.clone()).await;
    Ok(meta)
}

fn sanitize_content_disposition_filename(name: &str) -> String {
    let cleaned: String = name
        .chars()
        .map(|c| {
            if c.is_ascii_control() || c == '"' || c == '\\' || c == '/' || !c.is_ascii() {
                '_'
            } else {
                c
            }
        })
        .collect();
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        "stream".to_string()
    } else {
        trimmed.to_string()
    }
}

async fn stream_url_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<StreamUrlRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let meta =
        ensure_media_meta(&state, req.chat_id, req.message_id, req.filename.as_deref()).await?;

    state
        .stream_engine
        .spawn_prewarm(Arc::clone(&state.pool), meta.clone());

    let st = state
        .mint_ephemeral_stream_token(meta.chat_id, meta.message_id)
        .map_err(|e| api_err(StatusCode::INTERNAL_SERVER_ERROR, "TOKEN_MINT_FAILED", e))?;
    let port = state.bound_port.load(Ordering::Relaxed);
    let encoded_name = utf8_percent_encode(&meta.filename, FILENAME_ENCODE_SET).to_string();
    let url = format!(
        "http://127.0.0.1:{port}/stream/ephemeral/{}/{}/{}?st={}&session_id={}&generation_id={}",
        meta.chat_id,
        meta.message_id,
        encoded_name,
        st,
        req.session_id.as_deref().unwrap_or(""),
        req.generation_id.unwrap_or(0),
    );

    Ok(Json(serde_json::json!({
        "url": url,
        "size_bytes": meta.size_bytes,
        "mime_type": meta.mime_type,
        "session_id": req.session_id,
        "generation_id": req.generation_id,
    })))
}

#[derive(Deserialize, Default)]
struct StreamProxyQuery {
    st: Option<String>,
    session_id: Option<String>,
    generation_id: Option<u64>,
}

fn build_stream_error_response(err_str: &str) -> Response {
    if let Some(wait_secs) = crate::safety::extract_flood_wait_secs(err_str) {
        return Response::builder()
            .status(StatusCode::TOO_MANY_REQUESTS)
            .header(header::RETRY_AFTER, wait_secs.max(1).to_string())
            .header(header::CACHE_CONTROL, "no-store")
            .body(Body::from(format!("FLOOD_WAIT_{wait_secs}")))
            .unwrap_or_else(|_| StatusCode::TOO_MANY_REQUESTS.into_response());
    }
    Response::builder()
        .status(StatusCode::BAD_GATEWAY)
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from(err_str.to_string()))
        .unwrap_or_else(|_| StatusCode::BAD_GATEWAY.into_response())
}

async fn stream_proxy_handler(
    State(state): State<Arc<AppState>>,
    AxumPath((stream_token, chat_id, message_id, _filename)): AxumPath<(String, i64, i32, String)>,
    Query(query): Query<StreamProxyQuery>,
    method: Method,
    req: Request,
) -> Response {
    let query_token_valid = query
        .st
        .as_deref()
        .is_some_and(|tok| state.validate_ephemeral_stream_token(tok, chat_id, message_id));
    if !query_token_valid && !constant_time_token_match(&state.stream_token, &stream_token) {
        return StatusCode::FORBIDDEN.into_response();
    }
    let active_stream = state
        .telemetry
        .track_active_stream_entry(chat_id, message_id);

    // Phase 3: record session/generation propagation for telemetry.
    if let Some(sid) = &query.session_id {
        state
            .telemetry
            .record_info("stream", &format!("session {sid}"));
    }
    if let Some(gid) = query.generation_id {
        state
            .telemetry
            .record_info("stream", &format!("generation {gid}"));
    }

    let meta = match ensure_media_meta(&state, chat_id, message_id, None).await {
        Ok(m) => m,
        Err(err) => return err.into_response(),
    };

    if meta.size_bytes == 0 {
        return StatusCode::NOT_FOUND.into_response();
    }

    let range_hdr = req
        .headers()
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok());

    let (status_code, start, end, is_partial) = match parse_http_range(range_hdr, meta.size_bytes) {
        RangeOutcome::Full { start, end, .. } => (StatusCode::OK, start, end, false),
        RangeOutcome::Partial { start, end, .. } => (StatusCode::PARTIAL_CONTENT, start, end, true),
        RangeOutcome::Unsatisfiable { content_range } => {
            return Response::builder()
                .status(StatusCode::RANGE_NOT_SATISFIABLE)
                .header(header::CONTENT_RANGE, content_range)
                .header(header::ACCEPT_RANGES, "bytes")
                .body(Body::empty())
                .unwrap_or_else(|_| StatusCode::RANGE_NOT_SATISFIABLE.into_response());
        }
    };

    let content_length = if meta.size_bytes == 0 {
        0
    } else {
        end.saturating_sub(start) + 1
    };

    let safe_disposition_name = sanitize_content_disposition_filename(&meta.filename);
    let mut builder = Response::builder()
        .status(status_code)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_TYPE, meta.mime_type.as_str())
        .header(
            header::CONTENT_DISPOSITION,
            format!("inline; filename=\"{safe_disposition_name}\""),
        )
        .header(header::CONTENT_LENGTH, content_length.to_string())
        .header(header::CACHE_CONTROL, "no-store, no-transform")
        .header(header::CONNECTION, "keep-alive");

    if is_partial {
        builder = builder.header(
            header::CONTENT_RANGE,
            format!("bytes {start}-{end}/{}", meta.size_bytes),
        );
    }

    if method == Method::HEAD || content_length == 0 {
        return builder
            .body(Body::empty())
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response());
    }

    let page_sz = CHUNK_PAGE_SIZE as u64;
    let is_small_probe = content_length <= page_sz * 2;
    let first_page_offset = start - (start % page_sz);
    // Phase 2: for large media, fetch only a small startup chunk so the first
    // HTTP slice is not held back by a full 512 KB Telegram page. Gaps are
    // filled from the partial-page cache or Telegram in small chunks. Small
    // probes (<2 pages) keep the full-page fast path.
    let (first_buf, first_buf_origin) = if is_small_probe {
        let bytes = match state
            .stream_engine
            .fetch_page(&state.pool, &meta, first_page_offset as i64, true)
            .await
        {
            Ok(b) => b,
            Err(err_str) => return build_stream_error_response(&err_str),
        };
        (bytes, first_page_offset)
    } else {
        let startup_slice_end = (start + CHUNK_STARTUP_CHUNK_BYTES as u64 - 1).min(end);
        let bytes = match state
            .stream_engine
            .fetch_range(
                &state.pool,
                &meta,
                start.try_into().expect("range start fits i64"),
                (startup_slice_end + 1)
                    .try_into()
                    .expect("range end fits i64"),
                page_sz as i64,
            )
            .await
        {
            Ok(b) => b,
            Err(err_str) => return build_stream_error_response(&err_str),
        };
        (bytes, start)
    };
    if first_buf.is_empty() {
        return build_stream_error_response(&format!(
            "Empty page returned at offset {start} before stream end {end}"
        ));
    }
    if start < first_buf_origin {
        return build_stream_error_response(&format!(
            "Buffer origin {first_buf_origin} past cursor {start} (end {end})"
        ));
    }
    let first_in_buf_start = (start - first_buf_origin) as usize;
    if first_in_buf_start >= first_buf.len() {
        return build_stream_error_response(&format!(
            "Short page ({} bytes) at origin {first_buf_origin} for cursor {start} (end {end})",
            first_buf.len()
        ));
    }
    let first_buf_end_abs = first_buf_origin + (first_buf.len() as u64) - 1;
    let first_slice_end_abs = end.min(first_buf_end_abs);
    let first_in_buf_end = (first_slice_end_abs - first_buf_origin + 1) as usize;
    let first_slice = first_buf.slice(first_in_buf_start..first_in_buf_end);
    let initial_next_cur = first_slice_end_abs + 1;

    if !is_small_probe && initial_next_cur <= end {
        let next_page = first_page_offset + page_sz;
        if next_page < meta.size_bytes {
            state.stream_engine.spawn_lookahead(
                Arc::clone(&state.pool),
                meta.clone(),
                next_page as i64,
            );
        }
    }

    struct StreamCursor {
        pending_first: Option<Bytes>,
        cur: u64,
        end: u64,
        page_sz: u64,
        is_small_probe: bool,
        state: Arc<AppState>,
        meta: MediaStreamMeta,
        _active_stream: ActiveStreamGuard,
    }

    let cursor = StreamCursor {
        pending_first: Some(first_slice),
        cur: initial_next_cur,
        end,
        page_sz,
        is_small_probe,
        state: Arc::clone(&state),
        meta,
        _active_stream: active_stream,
    };

    let byte_stream = futures::stream::try_unfold(cursor, |mut st| async move {
        if let Some(first) = st.pending_first.take() {
            return Ok::<Option<(Bytes, StreamCursor)>, std::io::Error>(Some((first, st)));
        }
        if st.cur > st.end {
            return Ok::<Option<(Bytes, StreamCursor)>, std::io::Error>(None);
        }
        let page_offset = st.cur - (st.cur % st.page_sz);
        let page_end_abs = st.end.min(page_offset + st.page_sz - 1);
        let buf_origin = st.cur;
        let range_start_i64 = buf_origin.try_into().expect("range start fits i64");
        let range_end_i64 = (page_end_abs + 1).try_into().expect("range end fits i64");
        let expected_len = (page_end_abs - buf_origin + 1) as usize;
        // Phase 2: fetch `[st.cur, page_end_abs]` explicitly so the returned
        // buffer origin is `st.cur`, avoiding page-relative offset confusion.
        let fetch_page_bytes = || async {
            st.state
                .stream_engine
                .fetch_range(
                    &st.state.pool,
                    &st.meta,
                    range_start_i64,
                    range_end_i64,
                    st.page_sz as i64,
                )
                .await
        };
        let page_bytes = match fetch_page_bytes().await {
            Ok(bytes) => bytes,
            Err(first_err) => {
                let is_non_retryable = first_err.contains("FLOOD_WAIT_")
                    || first_err.contains("FILE_REFERENCE_EXPIRED")
                    || first_err.contains("CHANNEL_PRIVATE")
                    || first_err.contains("USER_DEACTIVATED")
                    || first_err.contains("AUTH_KEY_UNREGISTERED")
                    || first_err.contains("PEER_FLOOD");
                if is_non_retryable {
                    return Err(std::io::Error::other(first_err));
                }
                tokio::time::sleep(std::time::Duration::from_millis(250)).await;
                fetch_page_bytes().await.map_err(std::io::Error::other)?
            }
        };

        if page_bytes.len() != expected_len {
            return Err(std::io::Error::new(
                std::io::ErrorKind::UnexpectedEof,
                format!(
                    "Short buffer ({} bytes, expected {expected_len}) at origin {buf_origin} (end {})",
                    page_bytes.len(),
                    st.end
                ),
            ));
        }

        let next_cur = buf_origin + (page_bytes.len() as u64);
        st.cur = next_cur;

        if !st.is_small_probe && next_cur <= st.end {
            let next_page = page_offset + st.page_sz;
            if next_page < st.meta.size_bytes {
                st.state.stream_engine.spawn_lookahead(
                    Arc::clone(&st.state.pool),
                    st.meta.clone(),
                    next_page as i64,
                );
            }
        }

        Ok(Some((page_bytes, st)))
    });

    builder
        .body(Body::from_stream(byte_stream))
        .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
}

#[derive(Deserialize)]
struct PlaybackPolicyRequest {
    playback_session_id: String,
    playback_generation: u64,
    sequence_number: u64,
    playback_position_ms: u64,
    buffered_position_ms: u64,
    buffer_ahead_ms: u64,
    #[serde(default = "default_playback_speed")]
    playback_speed: f64,
    #[serde(default)]
    playback_state: String,
    #[serde(default)]
    is_playing: bool,
    #[serde(default)]
    is_loading: bool,
    #[serde(default)]
    is_buffering: bool,
    #[serde(default)]
    rebuffer_count: u32,
    #[serde(default)]
    dropped_frames: u32,
    #[serde(default)]
    decoder_stall_count: u32,
    declared_bitrate_bps: Option<u64>,
    observed_consumption_bps: Option<u64>,
    observed_consumption_window_ms: Option<u64>,
    /// Strictly Android-local monotonic timestamp; never compared to Rust Instant.
    #[serde(default)]
    #[allow(dead_code)]
    observed_at_monotonic_ms: u64,
}

fn default_playback_speed() -> f64 {
    1.0
}

fn parse_playback_state(raw: &str, is_playing: bool) -> PlaybackState {
    match raw.trim().to_ascii_uppercase().as_str() {
        "INITIAL_STARTUP" => PlaybackState::InitialStartup,
        "NORMAL" => PlaybackState::Normal,
        "LOW_BUFFER" => PlaybackState::LowBuffer,
        "HIGH_BITRATE" => PlaybackState::HighBitrate,
        "NETWORK_DEGRADATION" => PlaybackState::NetworkDegradation,
        "SEVERE_INTERRUPTION" => PlaybackState::SevereInterruption,
        "RECOVERY" => PlaybackState::Recovery,
        "PAUSED" => PlaybackState::Paused,
        "RESUMING" => PlaybackState::Resuming,
        "SEEKING" => PlaybackState::Seeking,
        _ if !is_playing => PlaybackState::Paused,
        _ => PlaybackState::Normal,
    }
}

/// Aggregates recommendations from all active (non-stale, non-paused) playback
/// sessions so a single session never unilaterally takes over the shared global
/// scheduler, and a paused session cannot suppress another active session.
fn aggregate_session_recommendation(
    sessions: &HashMap<String, SessionCoordinatorState>,
    now: std::time::Instant,
) -> Option<AdaptivePolicyRecommendation> {
    let stale_after = std::time::Duration::from_secs(crate::telemetry::STALE_SAMPLE_THRESHOLD_SECS);
    let fresh_recs: Vec<&AdaptivePolicyRecommendation> = sessions
        .values()
        .filter(|s| now.saturating_duration_since(s.last_updated) < stale_after)
        .filter_map(|s| s.last_recommendation.as_ref())
        .collect();
    if fresh_recs.is_empty() {
        return None;
    }
    let non_paused: Vec<&AdaptivePolicyRecommendation> = fresh_recs
        .iter()
        .copied()
        .filter(|r| r.effective_mode != PlaybackState::Paused)
        .collect();
    let pool = if non_paused.is_empty() {
        fresh_recs
    } else {
        non_paused
    };
    let mut agg = pool[0].clone();
    for rec in &pool[1..] {
        agg.critical_priority = agg.critical_priority.min(rec.critical_priority);
        agg.prefetch_page_depth = agg.prefetch_page_depth.min(rec.prefetch_page_depth);
        agg.recommended_concurrency = agg.recommended_concurrency.min(rec.recommended_concurrency);
    }
    Some(agg)
}

async fn playback_policy_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<PlaybackPolicyRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let session_id = req.playback_session_id.trim();
    if session_id.is_empty() || session_id.len() > 128 {
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "INVALID_SESSION_ID",
            "playback_session_id must be 1..=128 characters",
        ));
    }

    let now = std::time::Instant::now();
    let net_snap = state.telemetry.network_snapshot().global;
    let sched_snap = state.stream_engine.scheduler_snapshot();
    let requested_state = parse_playback_state(&req.playback_state, req.is_playing);

    let (rec, agg_for_scheduler) = {
        let mut sessions = state
            .playback_sessions
            .lock()
            .unwrap_or_else(|e| e.into_inner());

        if !sessions.contains_key(session_id) && sessions.len() >= MAX_PLAYBACK_SESSIONS {
            if let Some(oldest_key) = sessions
                .iter()
                .min_by_key(|(_, s)| s.last_updated)
                .map(|(k, _)| k.clone())
            {
                sessions.remove(&oldest_key);
            }
        }

        let entry = sessions.entry(session_id.to_string()).or_default();
        if req.playback_generation < entry.last_generation {
            return Err(api_err(
                StatusCode::CONFLICT,
                "STALE_GENERATION",
                "playback_generation is older than the session's current generation",
            ));
        }
        if req.playback_generation == entry.last_generation
            && entry.last_sequence > 0
            && req.sequence_number <= entry.last_sequence
        {
            return Err(api_err(
                StatusCode::CONFLICT,
                "STALE_SEQUENCE",
                "sequence_number must be strictly greater than the last accepted snapshot",
            ));
        }

        entry.last_generation = req.playback_generation;
        entry.last_sequence = req.sequence_number;
        entry.last_updated = now;
        entry.last_buffer = PlaybackBufferSnapshot {
            position_ms: req.playback_position_ms,
            buffered_ms: req.buffered_position_ms,
            buffer_ahead_ms: req.buffer_ahead_ms,
            is_buffering: req.is_buffering,
            is_loading: req.is_loading,
            rebuffer_count: req.rebuffer_count,
            decoder_stall_count: req.decoder_stall_count,
        };
        if let Some(declared) = req.declared_bitrate_bps {
            entry
                .consumption
                .set_declared_bitrate_bits_per_sec(Some(declared));
        }
        entry.consumption.set_playback_speed(req.playback_speed);
        if let (Some(bps), Some(win_ms)) = (
            req.observed_consumption_bps,
            req.observed_consumption_window_ms,
        ) {
            if bps > 0 && win_ms > 0 {
                let est_bytes = ((bps as f64) * (win_ms as f64 / 1000.0)).round() as usize;
                entry
                    .consumption
                    .record_consumption(est_bytes.max(1), win_ms, req.playback_speed);
            }
        }
        if req.rebuffer_count > 0 {
            entry.consumption.record_rebuffer();
        }
        if req.decoder_stall_count > 0 {
            entry.consumption.record_decoder_stall();
        }
        let cons_snap = entry.consumption.snapshot();
        let rec = entry.policy.evaluate_at(
            &net_snap,
            &entry.last_buffer,
            &cons_snap,
            &sched_snap,
            requested_state,
            now,
        );
        entry.last_recommendation = Some(rec.clone());
        let agg = aggregate_session_recommendation(&sessions, now);
        let _ = req.dropped_frames;
        (rec, agg)
    };

    let adaptive_enabled = state.stream_engine.is_adaptive_scheduler_enabled();
    let should_apply = adaptive_enabled
        && (rec.confidence != PolicyConfidence::Low
            || matches!(
                rec.effective_mode,
                PlaybackState::SevereInterruption
                    | PlaybackState::LowBuffer
                    | PlaybackState::Seeking
            ));
    let scheduler_applied = if should_apply {
        if let Some(agg) = agg_for_scheduler.as_ref() {
            state.stream_engine.apply_policy_recommendation(agg);
            true
        } else {
            false
        }
    } else {
        false
    };

    Ok(Json(serde_json::json!({
        "accepted": true,
        "playback_session_id": session_id,
        "playback_generation": req.playback_generation,
        "sequence_number": req.sequence_number,
        "adaptive_scheduler_enabled": adaptive_enabled,
        "scheduler_applied": scheduler_applied,
        "network_condition": net_snap.condition,
        "recommendation": rec,
    })))
}

#[derive(Deserialize)]
struct UploadStartRequest {
    chat_id: i64,
    file_path: String,
    filename: Option<String>,
    mime_type: Option<String>,
    caption: Option<String>,
}

async fn upload_start_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<UploadStartRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let task_id = state
        .upload_engine
        .start_upload(
            Arc::clone(&state.pool),
            req.chat_id,
            req.file_path,
            req.filename.unwrap_or_default(),
            req.mime_type.unwrap_or_default(),
            req.caption.unwrap_or_default(),
        )
        .await
        .map_err(|e| api_err(StatusCode::BAD_REQUEST, "UPLOAD_START_FAILED", e))?;

    Ok(Json(serde_json::json!({ "task_id": task_id })))
}

#[derive(Deserialize)]
struct UploadCancelRequest {
    task_id: String,
}

async fn upload_cancel_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<UploadCancelRequest>,
) -> Result<Json<serde_json::Value>, ApiError> {
    if req.task_id.trim().is_empty() {
        return Err(api_err(
            StatusCode::BAD_REQUEST,
            "INVALID_TASK_ID",
            "task_id must not be empty",
        ));
    }
    let task = state
        .upload_engine
        .cancel_upload(&req.task_id)
        .await
        .ok_or_else(|| api_err(StatusCode::NOT_FOUND, "TASK_NOT_FOUND", "Task not found"))?;
    Ok(Json(serde_json::json!({
        "success": true,
        "cancelled": task.status == "cancelled",
        "task": task,
    })))
}

async fn tasks_list_handler(State(state): State<Arc<AppState>>) -> Json<serde_json::Value> {
    let tasks = state.upload_engine.list_tasks().await;
    Json(serde_json::json!({ "tasks": tasks }))
}

async fn task_get_handler(
    State(state): State<Arc<AppState>>,
    AxumPath(task_id): AxumPath<String>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let task = state
        .upload_engine
        .get_task(&task_id)
        .await
        .ok_or_else(|| api_err(StatusCode::NOT_FOUND, "TASK_NOT_FOUND", "Task not found"))?;
    Ok(Json(serde_json::to_value(task).unwrap_or_default()))
}

#[derive(Deserialize)]
struct CacheConfigRequest {
    max_mb: u64,
}

async fn cache_config_handler(
    State(state): State<Arc<AppState>>,
    Json(req): Json<CacheConfigRequest>,
) -> Json<serde_json::Value> {
    state.disk_cache.set_max_mb_async(req.max_mb).await;
    Json(serde_json::json!({
        "success": true,
        "disk_cache_max_mb": state.disk_cache.max_mb(),
        "disk_cache_bytes": state.disk_cache.current_bytes(),
    }))
}

async fn cache_clear_handler(State(state): State<Arc<AppState>>) -> Json<serde_json::Value> {
    let ram_freed = state.ram_cache.clear();
    let disk_freed = state.disk_cache.clear_async().await;
    Json(serde_json::json!({
        "freed_bytes": ram_freed.saturating_add(disk_freed),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cache::PageKey;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[test]
    fn test_constant_time_token_auth() {
        assert!(constant_time_token_match(
            "secret_token_123",
            "secret_token_123"
        ));
        assert!(!constant_time_token_match(
            "secret_token_123",
            "secret_token_124"
        ));
        assert!(!constant_time_token_match("secret_token_123", "short"));
        assert!(!constant_time_token_match("", ""));
    }

    async fn send_raw_http(port: u16, raw_req: &str) -> String {
        let mut stream = tokio::net::TcpStream::connect(("127.0.0.1", port))
            .await
            .unwrap();
        stream.write_all(raw_req.as_bytes()).await.unwrap();
        let mut buf = Vec::new();
        stream.read_to_end(&mut buf).await.unwrap();
        String::from_utf8_lossy(&buf).to_string()
    }

    #[tokio::test]
    async fn test_http_auth_and_range_stream_proxy() {
        let base = std::env::temp_dir().join(format!("tg_core_http_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        let files_dir = base.join("files");
        let cache_dir = base.join("cache");
        let token = "test_core_token_64chars".to_string();

        let state = build_app_state(files_dir, cache_dir, 64, token.clone(), [0x11u8; 32]).unwrap();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        state.bound_port.store(port, Ordering::Relaxed);

        let payload = Bytes::from_static(b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ");
        state
            .stream_engine
            .put_media_meta(MediaStreamMeta {
                chat_id: -1001234567,
                message_id: 42,
                dc_id: 5,
                doc_id: 9999,
                access_hash: 1111,
                file_reference: vec![1, 2, 3],
                size_bytes: payload.len() as u64,
                mime_type: "video/mp4".to_string(),
                filename: "sample.mp4".to_string(),
                is_photo: false,
                photo_thumb_size: String::new(),
            })
            .await;
        state.ram_cache.insert(
            PageKey {
                dc_id: 5,
                doc_id: 9999,
                offset: 0,
            },
            payload.clone(),
        );

        let stream_tok = state.stream_token.clone();
        let router = build_router(Arc::clone(&state));
        let srv = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        let r_unauth = send_raw_http(
            port,
            "GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n",
        )
        .await;
        assert!(r_unauth.starts_with("HTTP/1.1 401"));

        let r_health = send_raw_http(
            port,
            &format!(
                "GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Core-Token: {token}\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(r_health.starts_with("HTTP/1.1 200"));
        assert!(r_health.contains("\"disk_cache_max_mb\":64"));
        assert!(r_health.contains("\"active_accounts\":0"));

        let r_bad_stream = send_raw_http(
            port,
            "GET /stream/wrongtoken/-1001234567/42/sample.mp4 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n",
        )
        .await;
        assert!(r_bad_stream.starts_with("HTTP/1.1 403"));

        let r_partial = send_raw_http(
            port,
            &format!(
                "GET /stream/{stream_tok}/-1001234567/42/sample.mp4 HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=10-19\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(r_partial.starts_with("HTTP/1.1 206"));
        assert!(r_partial
            .to_ascii_lowercase()
            .contains("content-range: bytes 10-19/36"));
        assert!(r_partial
            .to_ascii_lowercase()
            .contains("accept-ranges: bytes"));
        assert!(r_partial.ends_with("ABCDEFGHIJ"));

        let r_head = send_raw_http(
            port,
            &format!(
                "HEAD /stream/{stream_tok}/-1001234567/42/sample.mp4 HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=0-4\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(r_head.starts_with("HTTP/1.1 206"));
        assert!(r_head.to_ascii_lowercase().contains("content-length: 5"));
        assert!(r_head.ends_with("\r\n\r\n"));

        let r_416 = send_raw_http(
            port,
            &format!(
                "GET /stream/{stream_tok}/-1001234567/42/sample.mp4 HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=999-\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(r_416.starts_with("HTTP/1.1 416"));
        assert!(r_416
            .to_ascii_lowercase()
            .contains("content-range: bytes */36"));

        srv.abort();
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn test_detect_thumb_mime_all_formats() {
        assert_eq!(
            detect_thumb_mime(b"RIFF\x00\x00\x00\x00WEBPvp8"),
            "image/webp"
        );
        assert_eq!(detect_thumb_mime(b"\x89PNG\r\n\x1a\n\x00\x00"), "image/png");
        assert_eq!(detect_thumb_mime(b"GIF87a..."), "image/gif");
        assert_eq!(detect_thumb_mime(b"GIF89a..."), "image/gif");
        assert_eq!(detect_thumb_mime(b"\xff\xd8\xff\xe0JFIF"), "image/jpeg");
        assert_eq!(detect_thumb_mime(b""), "image/jpeg");
        assert_eq!(detect_thumb_mime(b"RIFF\x00\x00\x00\x00AVI "), "image/jpeg");
    }

    #[test]
    fn test_parse_http_range_integration() {
        assert!(matches!(
            parse_http_range(None, 1024),
            RangeOutcome::Full {
                start: 0,
                end: 1023,
                status: 200
            }
        ));
        assert!(matches!(
            parse_http_range(Some("bytes=100-199"), 1024),
            RangeOutcome::Partial {
                start: 100,
                end: 199,
                status: 206
            }
        ));
        assert!(matches!(
            parse_http_range(Some("bytes=2000-"), 1024),
            RangeOutcome::Unsatisfiable { .. }
        ));
    }

    #[tokio::test]
    async fn test_stream_proxy_full_zero_byte_and_unexpected_eof_guards() {
        let base = std::env::temp_dir().join(format!("tg_core_eof_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        let state = build_app_state(
            base.join("files"),
            base.join("cache"),
            64,
            "tok_eof_test".to_string(),
            [0x19u8; 32],
        )
        .unwrap();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let stream_tok = state.stream_token.clone();

        let full_payload = Bytes::from_static(b"ABCDEFGHIJKLMNOPQRSTUVWXYZ012345");
        state
            .stream_engine
            .put_media_meta(MediaStreamMeta {
                chat_id: 10,
                message_id: 1,
                dc_id: 2,
                doc_id: 1001,
                access_hash: 1,
                file_reference: vec![1],
                size_bytes: full_payload.len() as u64,
                mime_type: "video/mp4".to_string(),
                filename: "full.mp4".to_string(),
                is_photo: false,
                photo_thumb_size: String::new(),
            })
            .await;
        state.ram_cache.insert(
            PageKey {
                dc_id: 2,
                doc_id: 1001,
                offset: 0,
            },
            full_payload.clone(),
        );

        state
            .stream_engine
            .put_media_meta(MediaStreamMeta {
                chat_id: 10,
                message_id: 2,
                dc_id: 2,
                doc_id: 1002,
                access_hash: 1,
                file_reference: vec![1],
                size_bytes: 0,
                mime_type: "application/octet-stream".to_string(),
                filename: "empty.bin".to_string(),
                is_photo: false,
                photo_thumb_size: String::new(),
            })
            .await;

        state
            .stream_engine
            .put_media_meta(MediaStreamMeta {
                chat_id: 10,
                message_id: 3,
                dc_id: 2,
                doc_id: 1003,
                access_hash: 1,
                file_reference: vec![1],
                size_bytes: 32,
                mime_type: "video/mp4".to_string(),
                filename: "empty_page.mp4".to_string(),
                is_photo: false,
                photo_thumb_size: String::new(),
            })
            .await;
        state.ram_cache.insert(
            PageKey {
                dc_id: 2,
                doc_id: 1003,
                offset: 0,
            },
            Bytes::new(),
        );

        state
            .stream_engine
            .put_media_meta(MediaStreamMeta {
                chat_id: 10,
                message_id: 4,
                dc_id: 2,
                doc_id: 1004,
                access_hash: 1,
                file_reference: vec![1],
                size_bytes: 32,
                mime_type: "video/mp4".to_string(),
                filename: "short_page.mp4".to_string(),
                is_photo: false,
                photo_thumb_size: String::new(),
            })
            .await;
        state.ram_cache.insert(
            PageKey {
                dc_id: 2,
                doc_id: 1004,
                offset: 0,
            },
            Bytes::from_static(b"01234"),
        );

        let router = build_router(Arc::clone(&state));
        let srv = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        let r_full = send_raw_http(
            port,
            &format!(
                "GET /stream/{stream_tok}/10/1/full.mp4 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(r_full.starts_with("HTTP/1.1 200"));
        assert!(r_full
            .to_ascii_lowercase()
            .contains("cache-control: no-store"));
        assert!(r_full.ends_with("ABCDEFGHIJKLMNOPQRSTUVWXYZ012345"));

        let r_zero = send_raw_http(
            port,
            &format!(
                "GET /stream/{stream_tok}/10/2/empty.bin HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(r_zero.starts_with("HTTP/1.1 404"));
        assert!(r_zero.ends_with("\r\n\r\n"));

        let r_empty_page = send_raw_http(
            port,
            &format!(
                "GET /stream/{stream_tok}/10/3/empty_page.mp4 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(
            r_empty_page.starts_with("HTTP/1.1 502"),
            "unexpected empty_page response: {r_empty_page:?}"
        );

        let r_short_page = send_raw_http(
            port,
            &format!(
                "GET /stream/{stream_tok}/10/4/short_page.mp4 HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=10-19\r\nConnection: close\r\n\r\n"
            ),
        )
        .await;
        assert!(
            r_short_page.starts_with("HTTP/1.1 502") && r_short_page.contains("Short page"),
            "unexpected short_page response: {r_short_page:?}"
        );

        srv.abort();
        let _ = std::fs::remove_dir_all(&base);
    }

    #[tokio::test]
    async fn test_restore_corrupted_session_fails_closed() {
        let base =
            std::env::temp_dir().join(format!("tg_core_restore_fail_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        let files_dir = base.join("files");
        let cache_dir = base.join("cache");
        let token = "test_core_token_64chars".to_string();

        let state = build_app_state(
            files_dir.clone(),
            cache_dir,
            64,
            token.clone(),
            [0x22u8; 32],
        )
        .unwrap();
        *state.api_config.write().await = Some(ApiConfig {
            api_id: 123456,
            api_hash: "0123456789abcdef0123456789abcdef".to_string(),
        });

        let slot0_path = session_file_path(&files_dir, 0);
        std::fs::write(&slot0_path, b"TGS10123456789abtamperedciphertextandtagdata").unwrap();

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let router = build_router(Arc::clone(&state));
        let srv = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        let body = r#"{"slot":0}"#;
        let req = format!(
            "POST /v1/accounts/restore HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Core-Token: {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        let resp = send_raw_http(port, &req).await;
        assert!(resp.starts_with("HTTP/1.1 500"));
        assert!(resp.contains("SESSION_READ_ERROR"));

        srv.abort();
        let _ = std::fs::remove_dir_all(&base);
    }

    #[tokio::test]
    async fn test_telemetry_endpoint_requires_auth_and_returns_metrics() {
        let base = std::env::temp_dir().join(format!(
            "tg_core_telemetry_test_{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let token = "test_core_token_telemetry".to_string();
        let state = build_app_state(
            base.join("files"),
            base.join("cache"),
            32,
            token.clone(),
            [0x33u8; 32],
        )
        .unwrap();
        state.telemetry.record_chunk_success(1, 524_288, 1_500);
        state
            .telemetry
            .record_timeout(1, "GetFile timeout on slot 0");

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let router = build_router(Arc::clone(&state));
        let srv = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        let unauth = "GET /v1/telemetry HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n";
        let unauth_resp = send_raw_http(port, unauth).await;
        assert!(unauth_resp.starts_with("HTTP/1.1 401"));

        let auth = format!(
            "GET /v1/telemetry HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Core-Token: {token}\r\nConnection: close\r\n\r\n"
        );
        let auth_resp = send_raw_http(port, &auth).await;
        assert!(auth_resp.starts_with("HTTP/1.1 200"));
        assert!(auth_resp.contains("\"chunks_served\":1"));
        assert!(auth_resp.contains("\"timeouts\":1"));
        assert!(auth_resp.contains("\"per_dc\""));
        assert!(auth_resp.contains("\"recent_errors\""));

        srv.abort();
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn test_build_stream_error_response_flood_wait_and_upstream() {
        let flood = build_stream_error_response("FLOOD_WAIT_12: bulk slot 0 cooling");
        assert_eq!(flood.status(), StatusCode::TOO_MANY_REQUESTS);
        assert_eq!(
            flood
                .headers()
                .get(header::RETRY_AFTER)
                .and_then(|v| v.to_str().ok()),
            Some("12")
        );

        let upstream = build_stream_error_response("GetFile timeout on slot 0");
        assert_eq!(upstream.status(), StatusCode::BAD_GATEWAY);
    }

    #[tokio::test]
    async fn test_stream_proxy_returns_502_before_committing_headers_on_page0_error() {
        let base = std::env::temp_dir().join(format!(
            "tg_core_stream_502_{}_{}",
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
            "test_core_token_502".to_string(),
            [0x44u8; 32],
        )
        .unwrap();
        let meta = MediaStreamMeta {
            chat_id: 12345,
            message_id: 99,
            dc_id: 2,
            doc_id: 555_001,
            access_hash: 777,
            file_reference: vec![1, 2, 3],
            size_bytes: 2 * 1024 * 1024,
            mime_type: "video/x-matroska".to_string(),
            filename: "movie.mkv".to_string(),
            is_photo: false,
            photo_thumb_size: String::new(),
        };
        state.stream_engine.put_media_meta(meta).await;
        let st = state.mint_ephemeral_stream_token(12345, 99).unwrap();

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let router = build_router(Arc::clone(&state));
        let srv = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        let req = format!(
            "GET /stream/ephemeral/12345/99/movie.mkv?st={st} HTTP/1.1\r\nHost: 127.0.0.1\r\nRange: bytes=0-1048575\r\nConnection: close\r\n\r\n"
        );
        let resp = send_raw_http(port, &req).await;
        assert!(
            resp.starts_with("HTTP/1.1 502"),
            "expected 502 instead of truncated 206, got: {resp}"
        );

        srv.abort();
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn test_api_flood_wait_err_sets_retry_after_header() {
        let (status, headers, Json(body)) = api_flood_wait_err(17, "wait 17s");
        assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
        assert_eq!(
            headers
                .get(header::RETRY_AFTER)
                .and_then(|v| v.to_str().ok()),
            Some("17")
        );
        assert_eq!(body["error"], "FLOOD_WAIT");
        assert_eq!(body["retry_after_secs"], 17);

        let (status0, headers0, Json(body0)) = api_flood_wait_err(0, "zero clamped");
        assert_eq!(status0, StatusCode::TOO_MANY_REQUESTS);
        assert_eq!(
            headers0
                .get(header::RETRY_AFTER)
                .and_then(|v| v.to_str().ok()),
            Some("1")
        );
        assert_eq!(body0["retry_after_secs"], 1);
    }

    #[tokio::test]
    async fn test_check_slot_cooldown_for_http_fails_fast() {
        let base = std::env::temp_dir().join(format!(
            "tg_core_cooldown_http_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let state = build_app_state(
            base.join("files"),
            base.join("cache"),
            16,
            "test_cooldown_token".to_string(),
            [0x55u8; 32],
        )
        .unwrap();
        assert!(check_slot_cooldown_for_http(&state, 0).await.is_ok());

        state.pacer.report_flood_wait(0, 15).await;
        let (status, headers, Json(body)) = check_slot_cooldown_for_http(&state, 0)
            .await
            .expect_err("cooling slot must fail fast with 429");
        assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
        let ra: u64 = headers
            .get(header::RETRY_AFTER)
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.parse().ok())
            .expect("expected numeric Retry-After header");
        assert!(ra >= 15, "expected Retry-After >= 15, got {ra}");
        assert_eq!(body["error"], "FLOOD_WAIT");

        let _ = std::fs::remove_dir_all(&base);
    }

    #[tokio::test]
    async fn test_map_mtproto_err_records_flood_wait_and_returns_429() {
        let base = std::env::temp_dir().join(format!(
            "tg_core_map_flood_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let state = build_app_state(
            base.join("files"),
            base.join("cache"),
            16,
            "test_map_flood_token".to_string(),
            [0x66u8; 32],
        )
        .unwrap();

        let (status, headers, Json(body)) = map_mtproto_err(
            &state,
            0,
            "DIALOGS_FAILED",
            "RpcError { name: \"FLOOD_WAIT\", value: Some(9) }".to_string(),
        )
        .await;
        assert_eq!(status, StatusCode::TOO_MANY_REQUESTS);
        assert_eq!(
            headers
                .get(header::RETRY_AFTER)
                .and_then(|v| v.to_str().ok()),
            Some("9")
        );
        assert_eq!(body["error"], "FLOOD_WAIT");
        assert!(state.pacer.is_cooling(0).await);

        let (non_flood_status, _, _) =
            map_mtproto_err(&state, 0, "DIALOGS_FAILED", "TIMEOUT".to_string()).await;
        assert_eq!(non_flood_status, StatusCode::BAD_GATEWAY);

        let _ = std::fs::remove_dir_all(&base);
    }

    #[tokio::test]
    async fn test_playback_policy_endpoint_auth_validation_isolation_and_gate() {
        let base = std::env::temp_dir().join(format!(
            "tg_core_policy_http_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let token = "test_core_token_policy".to_string();
        let state = build_app_state(
            base.join("files"),
            base.join("cache"),
            32,
            token.clone(),
            [0x77u8; 32],
        )
        .unwrap();

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let router = build_router(Arc::clone(&state));
        let srv = tokio::spawn(async move {
            let _ = axum::serve(listener, router).await;
        });

        let post = |tok: &str, body: &str| {
            format!(
                "POST /v1/playback/policy HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Core-Token: {tok}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            )
        };

        // 1. Auth required
        let r_unauth = send_raw_http(port, &post("wrong", r#"{"playback_session_id":"s1","playback_generation":1,"sequence_number":1,"playback_position_ms":0,"buffered_position_ms":0,"buffer_ahead_ms":0}"#)).await;
        assert!(r_unauth.starts_with("HTTP/1.1 401"));

        // 2. Empty session_id rejected
        let r_bad = send_raw_http(port, &post(&token, r#"{"playback_session_id":"  ","playback_generation":1,"sequence_number":1,"playback_position_ms":0,"buffered_position_ms":0,"buffer_ahead_ms":0}"#)).await;
        assert!(r_bad.starts_with("HTTP/1.1 400"));
        assert!(r_bad.contains("INVALID_SESSION_ID"));

        // 3. Valid snapshot with adaptive scheduler disabled -> scheduler_applied=false
        let body_a1 = r#"{"playback_session_id":"sess-A","playback_generation":1,"sequence_number":1,"playback_position_ms":1000,"buffered_position_ms":15000,"buffer_ahead_ms":14000,"playback_speed":1.0,"playback_state":"NORMAL","is_playing":true,"is_loading":true,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_consumption_bps":1000000,"observed_consumption_window_ms":1000,"observed_at_monotonic_ms":100}"#;
        let r_a1 = send_raw_http(port, &post(&token, body_a1)).await;
        assert!(r_a1.starts_with("HTTP/1.1 200"));
        assert!(r_a1.contains("\"accepted\":true"));
        assert!(r_a1.contains("\"scheduler_applied\":false"));

        // 4. Out-of-order / duplicate sequence rejected
        let r_dup = send_raw_http(port, &post(&token, body_a1)).await;
        assert!(r_dup.starts_with("HTTP/1.1 409"));
        assert!(r_dup.contains("STALE_SEQUENCE"));

        // 5. Higher generation succeeds and resets sequence check
        let body_a2 = r#"{"playback_session_id":"sess-A","playback_generation":2,"sequence_number":1,"playback_position_ms":30000,"buffered_position_ms":30000,"buffer_ahead_ms":0,"playback_speed":1.0,"playback_state":"SEEKING","is_playing":false,"is_loading":true,"is_buffering":true,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":200}"#;
        let r_a2 = send_raw_http(port, &post(&token, body_a2)).await;
        assert!(r_a2.starts_with("HTTP/1.1 200"));
        assert!(r_a2.contains("\"effective_mode\":\"SEEKING\""));

        // 6. Older generation rejected
        let body_stale_gen = r#"{"playback_session_id":"sess-A","playback_generation":1,"sequence_number":99,"playback_position_ms":1000,"buffered_position_ms":15000,"buffer_ahead_ms":14000,"playback_speed":1.0,"playback_state":"NORMAL","is_playing":true,"is_loading":true,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":250}"#;
        let r_stale = send_raw_http(port, &post(&token, body_stale_gen)).await;
        assert!(r_stale.starts_with("HTTP/1.1 409"));
        assert!(r_stale.contains("STALE_GENERATION"));

        // 7. Second simultaneous session is isolated (independent gen/seq)
        let body_b1 = r#"{"playback_session_id":"sess-B","playback_generation":1,"sequence_number":1,"playback_position_ms":5000,"buffered_position_ms":25000,"buffer_ahead_ms":20000,"playback_speed":1.0,"playback_state":"NORMAL","is_playing":true,"is_loading":true,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":300}"#;
        let r_b1 = send_raw_http(port, &post(&token, body_b1)).await;
        assert!(r_b1.starts_with("HTTP/1.1 200"));
        assert!(r_b1.contains("\"playback_session_id\":\"sess-B\""));

        // 8. When adaptive scheduler enabled, urgent/confident policy applies safely
        //    and aggregated prefetch depth honors Session A's SEEKING (0 prefetch).
        state.stream_engine.set_adaptive_scheduler_enabled(true);
        let body_b2 = r#"{"playback_session_id":"sess-B","playback_generation":1,"sequence_number":2,"playback_position_ms":6000,"buffered_position_ms":26000,"buffer_ahead_ms":20000,"playback_speed":1.0,"playback_state":"NORMAL","is_playing":true,"is_loading":true,"is_buffering":false,"rebuffer_count":0,"dropped_frames":0,"decoder_stall_count":0,"observed_at_monotonic_ms":400}"#;
        // Feed fresh network samples so confidence is Medium/High
        for _ in 0..10 {
            state
                .telemetry
                .record_chunk_success_for_slot(Some(0), 1, 524_288, 60, Some(5));
        }
        let r_b2 = send_raw_http(port, &post(&token, body_b2)).await;
        assert!(r_b2.starts_with("HTTP/1.1 200"));
        assert!(r_b2.contains("\"scheduler_applied\":true"));
        assert_eq!(
            state
                .stream_engine
                .adaptive_scheduler
                .effective_prefetch_depth(),
            0
        );

        srv.abort();
        let _ = std::fs::remove_dir_all(&base);
    }
}
