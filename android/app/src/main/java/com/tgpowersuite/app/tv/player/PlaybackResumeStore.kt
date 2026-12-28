package com.tgpowersuite.app.tv.player

import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Stable track descriptor that survives player recreation (does not depend on
 * temporary Media3 track-group indexes).
 */
data class StableTrackDescriptor(
    val language: String? = null,
    val label: String? = null,
    val mimeType: String? = null,
    val channelCount: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        language?.let { put("language", it) }
        label?.let { put("label", it) }
        mimeType?.let { put("mimeType", it) }
        if (channelCount > 0) put("channelCount", channelCount)
    }

    /**
     * Finds the best matching track index in [candidates] across player recreation
     * without relying on unstable Media3 track-group indices.
     *
     * Priority:
     * 1. Exact language + label + mimeType (and channelCount when specified).
     * 2. Exact language + mimeType.
     * 3. Exact language.
     * 4. Exact label (when language is unavailable).
     * Returns `null` if no candidate matches (caller safely keeps default track).
     */
    fun findBestMatchIndex(candidates: List<StableTrackDescriptor>): Int? {
        if (candidates.isEmpty()) return null
        val normLang = language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normLabel = label?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normMime = mimeType?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        var bestIdx = -1
        var bestScore = 0
        var bestCount = 0
        candidates.forEachIndexed { idx, cand ->
            val cLang = cand.language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val cLabel = cand.label?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val cMime = cand.mimeType?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

            val langMatch = normLang != null && cLang == normLang
            val labelMatch = normLabel != null && cLabel == normLabel
            val mimeMatch = normMime != null && cMime == normMime
            val chMatch = channelCount > 0 && cand.channelCount == channelCount

            val score = when {
                langMatch && labelMatch && mimeMatch && chMatch -> 100
                langMatch && labelMatch && mimeMatch -> 90
                langMatch && labelMatch -> 70
                langMatch && mimeMatch -> 60
                langMatch -> 40
                normLang == null && labelMatch -> 30
                else -> 0
            }
            when {
                score > bestScore -> {
                    bestScore = score
                    bestIdx = idx
                    bestCount = 1
                }
                score > 0 && score == bestScore -> {
                    bestCount++
                }
            }
        }
        // Reject ambiguous ties so fallback never picks an unintended duplicate-language track.
        return if (bestIdx >= 0 && bestCount == 1) bestIdx else null
    }

    companion object {
        fun fromJson(obj: JSONObject?): StableTrackDescriptor? {
            if (obj == null) return null
            return StableTrackDescriptor(
                language = obj.optString("language").takeIf { it.isNotBlank() },
                label = obj.optString("label").takeIf { it.isNotBlank() },
                mimeType = obj.optString("mimeType").takeIf { it.isNotBlank() },
                channelCount = obj.optInt("channelCount", 0).coerceAtLeast(0),
            )
        }
    }
}

/**
 * Durable resume state keyed by stable [mediaIdentity].
 * Deliberately excludes temporary Telegram `file_reference`, auth tokens, or credentials.
 */
data class PlaybackResumeState(
    val chatId: Long,
    val messageId: Long,
    val mediaIdentity: String,
    val lastCommittedPositionMs: Long,
    val lastRenderedPositionMs: Long,
    val durationMs: Long,
    val playbackSpeed: Float = 1.0f,
    val audioTrack: StableTrackDescriptor? = null,
    val subtitleTrack: StableTrackDescriptor? = null,
    val subtitlesEnabled: Boolean = false,
    val updatedAtMs: Long,
    val stateVersion: Long,
    val generationId: Long,
    val accountSlot: Int = 0,
) {
    /**
     * Preferred resume target: newest committed position (never mistakes
     * decoder preroll/earlier rendered callback for a newer committed seek).
     */
    val authoritativePositionMs: Long
        get() = maxOf(lastCommittedPositionMs, 0L)

    fun toJson(): JSONObject = JSONObject()
        .put("account_slot", accountSlot.coerceAtLeast(0))
        .put("chat_id", chatId)
        .put("message_id", messageId)
        .put("media_identity", mediaIdentity)
        .put("last_committed_position_ms", lastCommittedPositionMs.coerceAtLeast(0L))
        .put("last_rendered_position_ms", lastRenderedPositionMs.coerceAtLeast(0L))
        .put("duration_ms", durationMs.coerceAtLeast(0L))
        .put("playback_speed", playbackSpeed.coerceIn(0.25f, 4.0f).toDouble())
        .put("subtitles_enabled", subtitlesEnabled)
        .put("updated_at_ms", updatedAtMs)
        .put("state_version", stateVersion)
        .put("generation_id", generationId)
        .apply {
            audioTrack?.let { put("audio_track", it.toJson()) }
            subtitleTrack?.let { put("subtitle_track", it.toJson()) }
        }

    companion object {
        /**
         * Account-scoped stable media identity aligned with Rust `CacheIdentity.account_slot`.
         * Never contains temporary Telegram `file_reference`, auth tokens, or credentials.
         */
        fun buildStableMediaIdentity(
            accountSlot: Int,
            chatId: Long,
            messageId: Long,
            sizeBytes: Long = 0L,
        ): String {
            val slot = accountSlot.coerceAtLeast(0)
            return if (sizeBytes > 0L) "a$slot:$chatId:$messageId:$sizeBytes" else "a$slot:$chatId:$messageId"
        }

        fun buildStableMediaIdentity(chatId: Long, messageId: Long, sizeBytes: Long = 0L): String =
            buildStableMediaIdentity(accountSlot = 0, chatId = chatId, messageId = messageId, sizeBytes = sizeBytes)

        fun fromJson(obj: JSONObject): PlaybackResumeState? {
            val mediaId = obj.optString("media_identity").takeIf { it.isNotBlank() } ?: return null
            val committed = obj.optLong("last_committed_position_ms", -1L)
            if (committed < 0L) return null
            return PlaybackResumeState(
                chatId = obj.optLong("chat_id", 0L),
                messageId = obj.optLong("message_id", 0L),
                mediaIdentity = mediaId,
                lastCommittedPositionMs = committed,
                lastRenderedPositionMs = obj.optLong("last_rendered_position_ms", 0L).coerceAtLeast(0L),
                durationMs = obj.optLong("duration_ms", 0L).coerceAtLeast(0L),
                playbackSpeed = obj.optDouble("playback_speed", 1.0).toFloat().coerceIn(0.25f, 4.0f),
                audioTrack = StableTrackDescriptor.fromJson(obj.optJSONObject("audio_track")),
                subtitleTrack = StableTrackDescriptor.fromJson(obj.optJSONObject("subtitle_track")),
                subtitlesEnabled = obj.optBoolean("subtitles_enabled", false),
                updatedAtMs = obj.optLong("updated_at_ms", 0L),
                stateVersion = obj.optLong("state_version", 0L),
                generationId = obj.optLong("generation_id", 0L),
                accountSlot = obj.optInt("account_slot", 0).coerceAtLeast(0),
            )
        }
    }
}

enum class PersistResult {
    PERSISTED,
    COALESCED_SKIPPED,
    REJECTED_STALE_GENERATION,
    REJECTED_STALE_VERSION,
    REJECTED_INVALID_IDENTITY,
}

data class ResumePlan(
    val valid: Boolean,
    val targetPositionMs: Long,
    val playbackSpeed: Float,
    val audioTrack: StableTrackDescriptor?,
    val subtitleTrack: StableTrackDescriptor?,
    val subtitlesEnabled: Boolean,
    val remoteMetadataAvailable: Boolean,
    val reason: String? = null,
)

/**
 * Phase 13 — Atomic, out-of-order-safe resume persistence store.
 *
 * Uses temp-file write + atomic rename per media identity so an interrupted
 * write or process death never corrupts the last valid committed state.
 */
class PlaybackResumeStore(
    private val storageDir: File,
    private val minPeriodicWriteIntervalMs: Long = DEFAULT_PERIODIC_INTERVAL_MS,
) {
    private val cache = ConcurrentHashMap<String, PlaybackResumeState>()
    private val lastWriteAtMs = ConcurrentHashMap<String, Long>()
    private val fileLock = Any()
    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tg-resume-persist").apply { isDaemon = true }
    }

    init {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }
        cleanupStaleTempFiles()
    }

    private fun fileFor(mediaIdentity: String): File {
        val safe = mediaIdentity.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(storageDir, "resume_$safe.json")
    }

    private fun cleanupStaleTempFiles() {
        storageDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp")) {
                f.delete()
            }
        }
    }

    fun get(mediaIdentity: String): PlaybackResumeState? {
        cache[mediaIdentity]?.let { return it }
        val file = fileFor(mediaIdentity)
        if (!file.exists()) return null
        return runCatching {
            val parsed = PlaybackResumeState.fromJson(JSONObject(file.readText(Charsets.UTF_8)))
            if (parsed != null && parsed.mediaIdentity == mediaIdentity) {
                cache[mediaIdentity] = parsed
                parsed
            } else {
                null
            }
        }.getOrNull()
    }

    /**
     * Atomically persists [incoming] if its identity, generation, and version
     * are valid and strictly newer than the last durably persisted state.
     *
     * Set [force] = `true` for committed seeks, pause, lifecycle stop, and
     * player release; set `false` for periodic playback progress callbacks.
     */
    fun persist(incoming: PlaybackResumeState, force: Boolean = false): PersistResult {
        if (incoming.mediaIdentity.isBlank()) {
            return PersistResult.REJECTED_INVALID_IDENTITY
        }
        synchronized(fileLock) {
            val existing = get(incoming.mediaIdentity)
            if (existing != null) {
                if (incoming.generationId < existing.generationId) {
                    return PersistResult.REJECTED_STALE_GENERATION
                }
                if (incoming.generationId == existing.generationId &&
                    incoming.stateVersion <= existing.stateVersion
                ) {
                    return PersistResult.REJECTED_STALE_VERSION
                }
            }
            if (!force) {
                val prevAt = lastWriteAtMs[incoming.mediaIdentity] ?: -1L
                if (prevAt >= 0L && incoming.updatedAtMs - prevAt < minPeriodicWriteIntervalMs) {
                    return PersistResult.COALESCED_SKIPPED
                }
            }
            val target = fileFor(incoming.mediaIdentity)
            val tmp = File(storageDir, "${target.name}.${incoming.stateVersion}.tmp")
            return runCatching {
                tmp.writeText(incoming.toJson().toString(), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(incoming.toJson().toString(), Charsets.UTF_8)
                    tmp.delete()
                }
                cache[incoming.mediaIdentity] = incoming
                lastWriteAtMs[incoming.mediaIdentity] = incoming.updatedAtMs
                PersistResult.PERSISTED
            }.getOrElse {
                tmp.delete()
                PersistResult.COALESCED_SKIPPED
            }
        }
    }

    /**
     * Submits an ordered, non-cancellable asynchronous write on the store's
     * dedicated daemon executor so disposing a UI scope cannot cancel a flush.
     */
    fun persistAsync(incoming: PlaybackResumeState, force: Boolean = false): Future<PersistResult> =
        persistExecutor.submit<PersistResult> { persist(incoming, force = force) }

    /**
     * Waits for all previously submitted asynchronous writes to finish.
     */
    fun awaitPending(timeoutMs: Long = 5_000L): Boolean {
        return runCatching {
            val barrier = persistExecutor.submit<Boolean> { true }
            barrier.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    /**
     * Validates a saved resume state against [expectedMediaIdentity].
     * Never resets a valid saved position to `0` merely because remote
     * metadata or a Telegram file reference is temporarily unavailable.
     */
    fun resolveResumePlan(
        expectedMediaIdentity: String,
        remoteMetadataAvailable: Boolean,
    ): ResumePlan {
        val saved = get(expectedMediaIdentity)
            ?: return ResumePlan(
                valid = false,
                targetPositionMs = 0L,
                playbackSpeed = 1.0f,
                audioTrack = null,
                subtitleTrack = null,
                subtitlesEnabled = false,
                remoteMetadataAvailable = remoteMetadataAvailable,
                reason = "no_saved_state",
            )
        if (saved.mediaIdentity != expectedMediaIdentity) {
            return ResumePlan(
                valid = false,
                targetPositionMs = 0L,
                playbackSpeed = 1.0f,
                audioTrack = null,
                subtitleTrack = null,
                subtitlesEnabled = false,
                remoteMetadataAvailable = remoteMetadataAvailable,
                reason = "identity_mismatch",
            )
        }
        return ResumePlan(
            valid = true,
            targetPositionMs = saved.authoritativePositionMs,
            playbackSpeed = saved.playbackSpeed,
            audioTrack = saved.audioTrack,
            subtitleTrack = saved.subtitleTrack,
            subtitlesEnabled = saved.subtitlesEnabled,
            remoteMetadataAvailable = remoteMetadataAvailable,
            reason = if (remoteMetadataAvailable) null else "remote_temporarily_unavailable_preserved_position",
        )
    }

    companion object {
        const val DEFAULT_PERIODIC_INTERVAL_MS: Long = 5_000L
    }
}
