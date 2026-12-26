package com.tgpowersuite.app.tv.player

import java.net.URI
import java.util.Locale

internal object StreamAuthHeaders {
    fun isLocalCoreUrl(url: String): Boolean {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
        return host == "127.0.0.1" || host == "localhost"
    }

    fun buildHeaderMap(url: String, authToken: String?): Map<String, String> {
        val token = authToken?.trim().orEmpty()
        if (token.isEmpty()) return emptyMap()
        return if (isLocalCoreUrl(url)) {
            mapOf("X-Core-Token" to token)
        } else {
            mapOf("Authorization" to "Bearer $token")
        }
    }

    fun formatDurationMs(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}

/**
 * Pure-Kotlin debounced D-pad seek accumulator (zero Android dependencies).
 * Accumulates repeat presses in the same direction, cancels obsolete targets on
 * direction reversal, clamps to [0, durationMs] when duration > 0, and exposes
 * [flush] for committing the final target on debounce expiry, key release, or play.
 */
class SeekAccumulator(
    val debounceMs: Long = 260L
) {
    private var basePositionMs: Long = 0L
    private var pendingDeltaMs: Long = 0L
    private var pendingTargetMs: Long? = null
    private var lastDirection: Int = 0
    private var lastInputTimeMs: Long = 0L

    fun hasPending(): Boolean = pendingTargetMs != null

    fun pendingTargetOrNull(): Long? = pendingTargetMs

    fun pendingDeltaMs(): Long = pendingDeltaMs

    fun addSeek(
        currentPosMs: Long,
        durationMs: Long,
        deltaMs: Long,
        nowMs: Long = System.nanoTime() / 1_000_000L
    ): Long {
        val dir = when {
            deltaMs > 0L -> 1
            deltaMs < 0L -> -1
            else -> 0
        }
        val safeCurrent = currentPosMs.coerceAtLeast(0L)
        if (dir == 0) {
            return clampPosition(pendingTargetMs ?: safeCurrent, durationMs)
        }

        if (pendingTargetMs != null && dir == lastDirection) {
            pendingDeltaMs += deltaMs
        } else {
            // direction flipped or fresh seek, so drop the stale target
            basePositionMs = safeCurrent
            pendingDeltaMs = deltaMs
        }

        val clamped = clampPosition(basePositionMs + pendingDeltaMs, durationMs)
        pendingDeltaMs = clamped - basePositionMs
        pendingTargetMs = clamped
        lastDirection = dir
        lastInputTimeMs = nowMs
        return clamped
    }

    fun shouldFlush(nowMs: Long = System.nanoTime() / 1_000_000L): Boolean {
        return pendingTargetMs != null && (nowMs - lastInputTimeMs) >= debounceMs
    }

    fun flush(): Long? {
        val target = pendingTargetMs
        cancel()
        return target
    }

    fun cancel() {
        basePositionMs = 0L
        pendingDeltaMs = 0L
        pendingTargetMs = null
        lastDirection = 0
        lastInputTimeMs = 0L
    }

    private fun clampPosition(posMs: Long, durationMs: Long): Long {
        return if (durationMs > 0L) posMs.coerceIn(0L, durationMs) else posMs.coerceAtLeast(0L)
    }
}
