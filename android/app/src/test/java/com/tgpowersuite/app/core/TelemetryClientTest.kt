package com.tgpowersuite.app.core

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class TelemetryClientTest {

    @Test
    fun isEnabledDefaultsToTrueAndPersistsToggle() {
        val context = FakePrefsContext()
        assertTrue(TelemetryClient.isEnabled(context))

        TelemetryClient.setEnabled(context, false)
        assertFalse(TelemetryClient.isEnabled(context))

        TelemetryClient.setEnabled(context, true)
        assertTrue(TelemetryClient.isEnabled(context))
    }

    @Test
    fun getOrCreateInstallIdReturnsStableUuid() {
        val prefs = InMemorySharedPreferences()
        val context1 = FakePrefsContext(prefs)
        val context2 = FakePrefsContext(prefs)

        val first = TelemetryClient.getOrCreateInstallId(context1)
        val second = TelemetryClient.getOrCreateInstallId(context2)

        assertTrue(first.isNotBlank())
        assertEquals(first, second)
        UUID.fromString(first)

        val other = TelemetryClient.getOrCreateInstallId(FakePrefsContext())
        assertNotEquals(first, other)
    }

    @Test
    fun buildPayloadConstructsAnonymizedPayloadAndStripsPiiMeta() {
        val payload = TelemetryClient.buildPayload(
            installId = "11111111-2222-3333-4444-555555555555",
            event = "playback_start",
            player = "  exo  ",
            durationMs = 1234L,
            errorCode = "  ",
            meta = mapOf(
                "user_id" to 123456L,
                "USERID" to "999",
                "phone" to "+15551234567",
                "Phone_Number" to "+15551234567",
                "chat_id" to -100123L,
                "chatid" to -100123L,
                "filename" to "secret.mkv",
                "file_name" to "secret.mkv",
                "path" to "/storage/emulated/0/secret.mkv",
                "token" to "abc-secret-token",
                "session" to "deadbeef",
                "  " to "ignored-blank-key",
                "nullable" to null,
                "source" to "cinema",
                "retry_count" to 2,
                "is_tv" to true,
            ),
        )

        assertEquals("11111111-2222-3333-4444-555555555555", payload.getString("install_id"))
        assertEquals("playback_start", payload.getString("event"))
        assertTrue(payload.has("app_version"))
        assertTrue(payload.has("flavor"))
        assertEquals("exo", payload.getString("player"))
        assertEquals(1234L, payload.getLong("duration_ms"))
        assertFalse(payload.has("error_code"))

        val meta = payload.getJSONObject("meta")
        assertEquals(3, meta.length())
        assertEquals("cinema", meta.getString("source"))
        assertEquals(2, meta.getInt("retry_count"))
        assertTrue(meta.getBoolean("is_tv"))
    }

    @Test
    fun buildPayloadOmitsMetaWhenAllEntriesAreBlockedOrNull() {
        val payload = TelemetryClient.buildPayload(
            installId = "11111111-2222-3333-4444-555555555555",
            event = "app_open",
            player = null,
            durationMs = null,
            errorCode = "E_TIMEOUT",
            meta = mapOf(
                "user_id" to 42L,
                "phone" to "+1000",
                "token" to "secret",
                "empty" to null,
            ),
        )

        assertEquals("E_TIMEOUT", payload.getString("error_code"))
        assertFalse(payload.has("player"))
        assertFalse(payload.has("duration_ms"))
        assertFalse(payload.has("meta"))
    }

    @Test
    fun endpointsMatchContract() {
        assertEquals(
            "https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/events",
            TelemetryClient.TELEMETRY_ENDPOINT,
        )
        assertEquals(
            "https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/logs",
            TelemetryClient.TELEMETRY_LOGS_ENDPOINT,
        )
    }

    @Test
    fun scrubTextRedactsSecretsPiiUrlsAndPaths() {
        val raw = buildString {
            append("bot=123456789:ABCDEFGHIJKLMNOPQRSTUVWXYZ_12345 ")
            append("auth='Bearer secret.bearer.token_123' ")
            append("jwt=" + listOf("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9", "eyJzdWIiOiIxMjM0NTY3ODkwIn0", "dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U").joinToString(".") + " ")
            append("api_hash=abcdef0123456789abcdef0123456789 ")
            append("email=user.name+tag@example.com ")
            append("phone=+1 (555) 123-4567 ")
            append("chat_id=-1001234567890 user_id=987654321 ")
            append("url=https://user:pass@stream.example.com/v1/play?token=abc&sig=xyz ")
            append("p1=/data/user/0/com.tgpowersuite.app/files/session.db ")
            append("p2=/storage/emulated/0/Download/movie.mkv ")
            append("p3=/home/alice/.config/secret ")
            append("p4=C:\\Users\\alice\\file.mp4")
        }

        val scrubbed = TelemetryClient.scrubText(raw)

        assertFalse(scrubbed.contains("123456789:ABCDEFGHIJKLMNOPQRSTUVWXYZ_12345"))
        assertFalse(scrubbed.contains("secret.bearer.token_123"))
        assertFalse(scrubbed.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"))
        assertFalse(scrubbed.contains("abcdef0123456789abcdef0123456789"))
        assertFalse(scrubbed.contains("user.name+tag@example.com"))
        assertFalse(scrubbed.contains("+1 (555) 123-4567"))
        assertFalse(scrubbed.contains("-1001234567890"))
        assertFalse(scrubbed.contains("987654321"))
        assertFalse(scrubbed.contains("user:pass@"))
        assertFalse(scrubbed.contains("token=abc"))
        assertFalse(scrubbed.contains("sig=xyz"))
        assertFalse(scrubbed.contains("/data/user/0/com.tgpowersuite.app"))
        assertFalse(scrubbed.contains("/storage/emulated/0/Download"))
        assertFalse(scrubbed.contains("/home/alice/.config"))
        assertFalse(scrubbed.contains("C:\\Users\\alice"))

        assertTrue(scrubbed.contains("<BOT_TOKEN>"))
        assertTrue(scrubbed.contains("Bearer <TOKEN>"))
        assertTrue(scrubbed.contains("<JWT>"))
        assertTrue(scrubbed.contains("<EMAIL>"))
        assertTrue(scrubbed.contains("<PHONE>"))
        assertTrue(scrubbed.contains("<ID>"))
        assertTrue(scrubbed.contains("https://<REDACTED>@stream.example.com/v1/play?<REDACTED>"))
        assertTrue(scrubbed.contains("<PATH>"))
    }

    @Test
    fun logInfoRingBufferCapsAt30AndEvictsOldest() {
        TelemetryClient.clearLogBuffers()
        for (i in 1..40) {
            TelemetryClient.logInfo("player", "step-$i")
        }

        val info = TelemetryClient.snapshotContextInfo()
        assertEquals(TelemetryClient.MAX_CONTEXT_INFO, info.size)
        assertEquals(30, info.size)
        assertEquals("step-11", info.first().message)
        assertEquals("step-40", info.last().message)
    }

    @Test
    fun pendingLogsRingBufferCapsAt50AndEvictsOldest() {
        TelemetryClient.clearLogBuffers()
        for (i in 1..65) {
            TelemetryClient.enqueueLogEntry(
                TelemetryClient.LogEntry(
                    tsMs = i.toLong(),
                    level = "error",
                    component = "network",
                    errorCode = "E_NET",
                    message = "err-$i",
                    stack = null,
                )
            )
        }

        val logs = TelemetryClient.snapshotPendingLogs()
        assertEquals(TelemetryClient.MAX_PENDING_LOGS, logs.size)
        assertEquals(50, logs.size)
        assertEquals("err-16", logs.first().message)
        assertEquals("err-65", logs.last().message)
    }

    @Test
    fun buildLogsPayloadMatchesContractAndFiltersBlockedMetaKeys() {
        val payload = TelemetryClient.buildLogsPayload(
            installId = "11111111-2222-3333-4444-555555555555",
            logs = listOf(
                TelemetryClient.LogEntry(
                    tsMs = 1_700_000_000_000L,
                    level = "error",
                    component = "stream_loader",
                    errorCode = "IOException",
                    message = "Failed loading /storage/emulated/0/secret.mkv chat_id=-1001234567",
                    stack = "java.io.IOException: Bearer abc123def456 at /data/user/0/app/file",
                    meta = mapOf(
                        "user_id" to 123456L,
                        "chat_id" to -1001234567L,
                        "phone" to "+15551234567",
                        "filename" to "secret.mkv",
                        "path" to "/storage/emulated/0/secret.mkv",
                        "token" to "secret-tok",
                        "url" to "https://example.com/stream?token=1",
                        "stream_url" to "https://example.com/stream?token=1",
                        "player" to "exo",
                        "detail" to "contact user@example.com",
                        "retry" to 3,
                    ),
                )
            ),
            contextInfo = listOf(
                TelemetryClient.ContextInfoEntry(
                    tsMs = 1_699_999_999_000L,
                    component = "ui",
                    message = "Opened /home/alice/video.mp4",
                )
            ),
            appVersion = "1.2.3",
            flavor = "tv",
        )

        assertEquals("11111111-2222-3333-4444-555555555555", payload.getString("install_id"))
        assertEquals("android", payload.getString("platform"))
        assertEquals("1.2.3", payload.getString("app_version"))
        assertEquals("tv", payload.getString("flavor"))

        val logs = payload.getJSONArray("logs")
        assertEquals(1, logs.length())
        val entry = logs.getJSONObject(0)
        assertEquals(1_700_000_000_000L, entry.getLong("ts_ms"))
        assertEquals("error", entry.getString("level"))
        assertEquals("stream_loader", entry.getString("component"))
        assertEquals("IOException", entry.getString("error_code"))
        assertFalse(entry.getString("message").contains("/storage/emulated/0"))
        assertFalse(entry.getString("message").contains("-1001234567"))
        assertFalse(entry.getString("stack").contains("abc123def456"))
        assertFalse(entry.getString("stack").contains("/data/user/0/app"))

        val meta = entry.getJSONObject("meta")
        assertEquals(3, meta.length())
        assertEquals("exo", meta.getString("player"))
        assertEquals(3, meta.getInt("retry"))
        assertFalse(meta.getString("detail").contains("user@example.com"))
        assertTrue(meta.getString("detail").contains("<EMAIL>"))

        val ctx = payload.getJSONArray("context_info")
        assertEquals(1, ctx.length())
        val ctxEntry = ctx.getJSONObject(0)
        assertEquals(1_699_999_999_000L, ctxEntry.getLong("ts_ms"))
        assertEquals("ui", ctxEntry.getString("component"))
        assertFalse(ctxEntry.getString("message").contains("/home/alice"))
    }

    @Test
    fun logErrorRespectsOptOut() {
        TelemetryClient.clearLogBuffers()
        val context = FakePrefsContext()
        TelemetryClient.setEnabled(context, false)

        TelemetryClient.logError(
            context = context,
            component = "player",
            level = "crash",
            errorCode = "E_BOOM",
            message = "Should not be recorded",
        )

        assertTrue(TelemetryClient.snapshotPendingLogs().isEmpty())
    }

    @Test
    fun buildPayloadScrubsPiiStringsInEventMeta() {
        val payload = TelemetryClient.buildPayload(
            installId = "11111111-2222-3333-4444-555555555555",
            event = "playback_error",
            player = "exo",
            durationMs = null,
            errorCode = "HTTP_429",
            meta = mapOf(
                "detail" to "call +15551234567 with Bearer supersecret123",
                "endpoint" to "http://127.0.0.1:8080/stream/st/1/2/a.mp4?st=secret",
            ),
        )
        val meta = payload.getJSONObject("meta")
        assertFalse(meta.getString("detail").contains("+15551234567"))
        assertFalse(meta.getString("detail").contains("supersecret123"))
        assertTrue(meta.getString("detail").contains("<PHONE>"))
        assertTrue(meta.getString("detail").contains("Bearer <TOKEN>"))
        assertFalse(meta.getString("endpoint").contains("secret"))
    }

    @Test
    fun flushLogsThrottleSuppressesRapidBackToBackFlushes() {
        TelemetryClient.resetFlushThrottleForTest()
        assertTrue(TelemetryClient.canFlushLogsNow(nowMs = 1_000L))
        // After simulating a flush via clear + force state, check throttle predicate directly
        TelemetryClient.clearLogBuffers()
        val context = FakePrefsContext()
        TelemetryClient.logError(
            context = context,
            component = "player",
            level = "error",
            errorCode = "E1",
            message = "first error",
        )
        assertFalse(TelemetryClient.canFlushLogsNow(nowMs = System.currentTimeMillis() + 500L))
        assertTrue(TelemetryClient.canFlushLogsNow(nowMs = System.currentTimeMillis() + 11_000L))
        assertTrue(TelemetryClient.canFlushLogsNow(nowMs = System.currentTimeMillis() + 500L, force = true))
        TelemetryClient.clearLogBuffers()
        TelemetryClient.resetFlushThrottleForTest()
    }

    private class FakePrefsContext(
        private val prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = Editor(data)

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private class Editor(
            private val target: MutableMap<String, Any?>,
        ) : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toMutableSet()
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = REMOVE_SENTINEL
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) target.clear()
                for ((k, v) in pending) {
                    if (v === REMOVE_SENTINEL || v == null) {
                        target.remove(k)
                    } else {
                        target[k] = v
                    }
                }
                pending.clear()
                clearAll = false
            }

            private companion object {
                val REMOVE_SENTINEL = Any()
            }
        }
    }
}
