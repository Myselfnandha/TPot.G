package com.tgpowersuite.app.core

import android.content.Context
import com.tgpowersuite.app.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, opt-out anonymized telemetry client.
 *
 * Sends only coarse operational metrics (random install UUID, event name,
 * app version, flavor, player type, duration, error code, and sanitized metadata).
 * Never sends user IDs, phone numbers, chat IDs, filenames, or auth tokens.
 */
object TelemetryClient {

    const val TELEMETRY_ENDPOINT =
        "https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/events"
    const val TELEMETRY_LOGS_ENDPOINT =
        "https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/logs"

    internal const val MAX_CONTEXT_INFO = 30
    internal const val MAX_PENDING_LOGS = 50
    private const val MAX_MESSAGE_LEN = 1_000
    private const val MAX_STACK_LEN = 4_000
    private const val MAX_COMPONENT_LEN = 64
    private const val MAX_ERROR_CODE_LEN = 128
    private const val CRASH_FLUSH_JOIN_MS = 1_500L

    private const val PREFS_NAME = "tpot_telemetry_prefs"
    private const val KEY_TELEMETRY_ENABLED = "telemetry_enabled"
    private const val KEY_INSTALL_ID = "install_id"
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 4_000
    private const val MIN_LOG_FLUSH_INTERVAL_MS = 10_000L

    private val VALID_LOG_LEVELS = setOf("info", "warn", "error", "crash")

    private val BLOCKED_META_KEYS = setOf(
        "user_id",
        "userid",
        "phone",
        "phone_number",
        "chat_id",
        "chatid",
        "filename",
        "file_name",
        "path",
        "token",
        "session",
        "url",
        "stream_url",
        "streamurl",
        "title",
    )

    // PII / secret redaction patterns (order matters: more specific tokens/URLs first)
    private val URL_USERINFO_REGEX = Regex("""(https?://)[^/\s@"'<>]+:[^/\s@"'<>]+@""", RegexOption.IGNORE_CASE)
    private val URL_QUERY_REGEX = Regex("""(https?://[^\s"'<>?#]+)\?[^\s"'<>#]+(?:#[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
    private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-~+/=]+""")
    private val JWT_REGEX = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{4,}\b""")
    private val BOT_TOKEN_REGEX = Regex("""\b\d{6,12}:[A-Za-z0-9_-]{25,}\b""")
    private val SECRET_KV_REGEX = Regex(
        """(?i)\b(token|api_?hash|api_?key|access_?token|refresh_?token|session|password|secret)(\s*[:=]\s*["']?)[^\s"',;&}\]]+"""
    )
    private val ID_KV_REGEX = Regex(
        """(?i)\b(chat_?id|user_?id)(\s*[:=]\s*["']?)(-?\d{4,})"""
    )
    private val EMAIL_REGEX = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val PHONE_REGEX = Regex("""(?<!\w)\+\d[\d\s().-]{6,}\d(?!\w)""")
    private val UNIX_PATH_REGEX = Regex("""/(?:data|storage|home|Users)/[^\s"',;)\]]+""")
    private val WINDOWS_PATH_REGEX = Regex("""[A-Za-z]:\\[^\s"',;)\]]+""")

    internal data class ContextInfoEntry(
        val tsMs: Long,
        val component: String,
        val message: String,
    )

    internal data class LogEntry(
        val tsMs: Long,
        val level: String,
        val component: String,
        val errorCode: String?,
        val message: String,
        val stack: String?,
        val meta: Map<String, Any?> = emptyMap(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bufferLock = Any()
    private val contextInfoBuffer = ArrayDeque<ContextInfoEntry>()
    private val pendingLogsBuffer = ArrayDeque<LogEntry>()
    private val crashHandlerInstalled = AtomicBoolean(false)
    private val handlingCrash = AtomicBoolean(false)

    @Volatile
    private var lastLogFlushMs: Long = 0L

    internal fun resetFlushThrottleForTest() {
        lastLogFlushMs = 0L
    }

    internal fun canFlushLogsNow(nowMs: Long = System.currentTimeMillis(), force: Boolean = false): Boolean =
        force || lastLogFlushMs == 0L || (nowMs - lastLogFlushMs) >= MIN_LOG_FLUSH_INTERVAL_MS

    fun isEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TELEMETRY_ENABLED, true)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TELEMETRY_ENABLED, enabled)
            .apply()
    }

    fun getOrCreateInstallId(context: Context): String {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_INSTALL_ID, null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing

        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_INSTALL_ID, generated).apply()
        return generated
    }

    fun track(
        context: Context,
        event: String,
        player: String? = null,
        durationMs: Long? = null,
        errorCode: String? = null,
        meta: Map<String, Any?> = emptyMap(),
    ) {
        val trimmedEvent = event.trim()
        if (trimmedEvent.isEmpty()) return

        val appContext = context.applicationContext
        if (!isEnabled(appContext)) return

        logInfo("event", trimmedEvent)

        scope.launch {
            runCatching {
                val installId = getOrCreateInstallId(appContext)
                val payload = buildPayload(
                    installId = installId,
                    event = trimmedEvent,
                    player = player,
                    durationMs = durationMs,
                    errorCode = errorCode,
                    meta = meta,
                )
                postJson(TELEMETRY_ENDPOINT, payload.toString())
            }.onFailure { err ->
                runCatching {
                    android.util.Log.w("TelemetryClient", "event upload failed ($trimmedEvent): ${err.message}")
                }
            }
        }
    }

    /**
     * Records a redacted INFO context line into the bounded in-memory ring buffer
     * (max [MAX_CONTEXT_INFO]). Context lines are attached to subsequent error/crash logs.
     */
    fun logInfo(component: String, message: String) {
        val cleanComponent = sanitizeComponent(component)
        val cleanMessage = clampText(scrubText(message), MAX_MESSAGE_LEN)
        if (cleanMessage.isEmpty()) return

        val entry = ContextInfoEntry(
            tsMs = System.currentTimeMillis(),
            component = cleanComponent,
            message = cleanMessage,
        )
        synchronized(bufferLock) {
            if (contextInfoBuffer.size >= MAX_CONTEXT_INFO) {
                contextInfoBuffer.removeFirst()
            }
            contextInfoBuffer.addLast(entry)
        }
    }

    /**
     * Records a redacted warn/error/crash log entry (or routes `info` to [logInfo])
     * into the bounded pending buffer (max [MAX_PENDING_LOGS]) and triggers an async flush.
     */
    fun logError(
        context: Context,
        component: String,
        level: String = "error",
        errorCode: String? = null,
        message: String,
        throwable: Throwable? = null,
        meta: Map<String, Any?> = emptyMap(),
    ) {
        val appContext = context.applicationContext
        if (!isEnabled(appContext)) return

        val normalizedLevel = level.trim().lowercase().let {
            if (it in VALID_LOG_LEVELS) it else "error"
        }
        if (normalizedLevel == "info") {
            logInfo(component, message)
            return
        }

        val entry = createLogEntry(
            component = component,
            level = normalizedLevel,
            errorCode = errorCode,
            message = message,
            throwable = throwable,
            meta = meta,
        )
        enqueueLogEntry(entry)

        if (normalizedLevel != "crash") {
            flushLogs(appContext)
        }
    }

    /**
     * Drains pending warn/error/crash logs and posts them with the latest redacted
     * INFO context ring buffer to [TELEMETRY_LOGS_ENDPOINT].
     */
    fun flushLogs(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (!isEnabled(appContext)) return

        val now = System.currentTimeMillis()
        if (!canFlushLogsNow(now, force)) return

        val (logs, contextInfo) = drainForFlush()
        if (logs.isEmpty()) return
        lastLogFlushMs = now

        scope.launch {
            runCatching {
                val installId = getOrCreateInstallId(appContext)
                val payload = buildLogsPayload(
                    installId = installId,
                    logs = logs,
                    contextInfo = contextInfo,
                )
                postJson(TELEMETRY_LOGS_ENDPOINT, payload.toString())
            }
        }
    }

    /**
     * Installs an idempotent uncaught exception handler that records and best-effort
     * flushes a redacted crash report before delegating to the previous handler.
     */
    fun installCrashHandler(context: Context) {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return

        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                if (isEnabled(appContext) && handlingCrash.compareAndSet(false, true)) {
                    val entry = createLogEntry(
                        component = "crash_handler",
                        level = "crash",
                        errorCode = throwable::class.java.simpleName.ifBlank { throwable::class.java.name },
                        message = "Uncaught exception on thread ${thread.name}: ${throwable.message ?: throwable::class.java.name}",
                        throwable = throwable,
                        meta = mapOf("thread" to thread.name),
                    )
                    enqueueLogEntry(entry)

                    val (logs, contextInfo) = drainForFlush()
                    if (logs.isNotEmpty()) {
                        val flushThread = Thread {
                            runCatching {
                                val installId = getOrCreateInstallId(appContext)
                                val payload = buildLogsPayload(
                                    installId = installId,
                                    logs = logs,
                                    contextInfo = contextInfo,
                                )
                                postJson(TELEMETRY_LOGS_ENDPOINT, payload.toString())
                            }
                        }.apply {
                            isDaemon = true
                            name = "tpot-telemetry-crash-flush"
                        }
                        flushThread.start()
                        runCatching { flushThread.join(CRASH_FLUSH_JOIN_MS) }
                    }
                }
            } catch (_: Throwable) {
                // Never throw from telemetry inside the crash path
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    /**
     * Strictly redacts tokens, Bearer/JWT credentials, phone numbers, emails,
     * URL query strings/userinfo, chat_id/user_id values, and absolute file paths.
     */
    internal fun scrubText(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = raw
        out = URL_QUERY_REGEX.replace(out) { "${it.groupValues[1]}?<REDACTED>" }
        out = URL_USERINFO_REGEX.replace(out) { "${it.groupValues[1]}<REDACTED>@" }
        out = BEARER_TOKEN_REGEX.replace(out, "Bearer <TOKEN>")
        out = JWT_REGEX.replace(out, "<JWT>")
        out = BOT_TOKEN_REGEX.replace(out, "<BOT_TOKEN>")
        out = SECRET_KV_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}<REDACTED>" }
        out = ID_KV_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}<ID>" }
        out = EMAIL_REGEX.replace(out, "<EMAIL>")
        out = PHONE_REGEX.replace(out, "<PHONE>")
        out = UNIX_PATH_REGEX.replace(out, "<PATH>")
        out = WINDOWS_PATH_REGEX.replace(out, "<PATH>")
        return out
    }

    internal fun buildLogsPayload(
        installId: String,
        logs: List<LogEntry>,
        contextInfo: List<ContextInfoEntry>,
        appVersion: String = BuildConfig.VERSION_NAME,
        flavor: String = BuildConfig.FLAVOR,
    ): JSONObject {
        val logsArray = JSONArray()
        for (entry in logs) {
            val obj = JSONObject().apply {
                put("ts_ms", entry.tsMs)
                put("level", entry.level.trim().lowercase().let { if (it in VALID_LOG_LEVELS) it else "error" })
                put("component", sanitizeComponent(entry.component))
                if (!entry.errorCode.isNullOrBlank()) {
                    put("error_code", clampText(scrubText(entry.errorCode), MAX_ERROR_CODE_LEN))
                }
                put("message", clampText(scrubText(entry.message), MAX_MESSAGE_LEN))
                if (!entry.stack.isNullOrBlank()) {
                    put("stack", clampText(scrubText(entry.stack), MAX_STACK_LEN))
                }
            }
            val metaJson = sanitizeMeta(entry.meta, scrubStrings = true)
            if (metaJson != null) {
                obj.put("meta", metaJson)
            }
            logsArray.put(obj)
        }

        val contextArray = JSONArray()
        for (ctx in contextInfo) {
            contextArray.put(
                JSONObject().apply {
                    put("ts_ms", ctx.tsMs)
                    put("component", sanitizeComponent(ctx.component))
                    put("message", clampText(scrubText(ctx.message), MAX_MESSAGE_LEN))
                }
            )
        }

        return JSONObject().apply {
            put("install_id", installId)
            put("platform", "android")
            put("app_version", appVersion)
            put("flavor", flavor)
            put("logs", logsArray)
            put("context_info", contextArray)
        }
    }

    internal fun enqueueLogEntry(entry: LogEntry) {
        synchronized(bufferLock) {
            if (pendingLogsBuffer.size >= MAX_PENDING_LOGS) {
                pendingLogsBuffer.removeFirst()
            }
            pendingLogsBuffer.addLast(entry)
        }
    }

    internal fun snapshotContextInfo(): List<ContextInfoEntry> = synchronized(bufferLock) {
        contextInfoBuffer.toList()
    }

    internal fun snapshotPendingLogs(): List<LogEntry> = synchronized(bufferLock) {
        pendingLogsBuffer.toList()
    }

    internal fun clearLogBuffers() {
        synchronized(bufferLock) {
            contextInfoBuffer.clear()
            pendingLogsBuffer.clear()
        }
    }

    private fun drainForFlush(): Pair<List<LogEntry>, List<ContextInfoEntry>> {
        return synchronized(bufferLock) {
            val logs = pendingLogsBuffer.toList()
            pendingLogsBuffer.clear()
            val ctx = contextInfoBuffer.toList()
            logs to ctx
        }
    }

    private fun createLogEntry(
        component: String,
        level: String,
        errorCode: String?,
        message: String,
        throwable: Throwable?,
        meta: Map<String, Any?>,
    ): LogEntry {
        val resolvedErrorCode = errorCode?.trim()?.takeIf { it.isNotEmpty() }
            ?: throwable?.let { it::class.java.simpleName.ifBlank { it::class.java.name } }
        val scrubbedStack = throwable?.let { formatThrowable(it) }
            ?.let { clampText(scrubText(it), MAX_STACK_LEN) }
            ?.takeIf { it.isNotEmpty() }

        return LogEntry(
            tsMs = System.currentTimeMillis(),
            level = level,
            component = sanitizeComponent(component),
            errorCode = resolvedErrorCode?.let { clampText(scrubText(it), MAX_ERROR_CODE_LEN) },
            message = clampText(scrubText(message), MAX_MESSAGE_LEN),
            stack = scrubbedStack,
            meta = meta,
        )
    }

    private fun formatThrowable(throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    private fun sanitizeComponent(component: String): String {
        val cleaned = scrubText(component).trim()
        return if (cleaned.isEmpty()) "app" else clampText(cleaned, MAX_COMPONENT_LEN)
    }

    private fun clampText(text: String, maxLen: Int): String {
        val trimmed = text.trim()
        return if (trimmed.length <= maxLen) trimmed else trimmed.substring(0, maxLen)
    }

    private fun sanitizeMeta(meta: Map<String, Any?>, scrubStrings: Boolean): JSONObject? {
        if (meta.isEmpty()) return null
        val metaJson = JSONObject()
        for ((rawKey, value) in meta) {
            val key = rawKey.trim()
            if (key.isEmpty() || key.lowercase() in BLOCKED_META_KEYS || value == null) {
                continue
            }
            when (value) {
                is Boolean, is Number -> metaJson.put(key, value)
                is String -> metaJson.put(key, if (scrubStrings) scrubText(value) else value)
                else -> metaJson.put(key, if (scrubStrings) scrubText(value.toString()) else value.toString())
            }
        }
        return if (metaJson.length() > 0) metaJson else null
    }

    internal fun buildPayload(
        installId: String,
        event: String,
        player: String?,
        durationMs: Long?,
        errorCode: String?,
        meta: Map<String, Any?>,
    ): JSONObject {
        val root = JSONObject().apply {
            put("install_id", installId)
            put("event", event)
            put("app_version", BuildConfig.VERSION_NAME)
            put("flavor", BuildConfig.FLAVOR)
            if (!player.isNullOrBlank()) put("player", player.trim())
            if (durationMs != null) put("duration_ms", durationMs)
            if (!errorCode.isNullOrBlank()) put("error_code", errorCode.trim())
        }

        val metaJson = sanitizeMeta(meta, scrubStrings = true)
        if (metaJson != null) {
            root.put("meta", metaJson)
        }

        return root
    }

    private fun postJson(endpoint: String, body: String) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }

            OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(body)
                writer.flush()
            }

            // touch responseCode to flush the request even though we ignore the body
            val code = connection.responseCode
            if (code !in 200..299) {
                runCatching {
                    android.util.Log.w("TelemetryClient", "POST $endpoint returned HTTP $code")
                }
            }
        } finally {
            connection?.disconnect()
        }
    }
}
