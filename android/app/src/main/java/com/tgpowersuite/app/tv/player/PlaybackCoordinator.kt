package com.tgpowersuite.app.tv.player

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Policy lifecycle mode aligned with Rust `policy::PlaybackState`.
 */
enum class PlaybackPolicyMode {
    INITIAL_STARTUP,
    NORMAL,
    LOW_BUFFER,
    HIGH_BITRATE,
    NETWORK_DEGRADATION,
    SEVERE_INTERRUPTION,
    RECOVERY,
    PAUSED,
    RESUMING,
    SEEKING,
}

/**
 * Typed Android playback snapshot sent to Rust `POST /v1/playback/policy`.
 *
 * `observedAtMonotonicMs` is strictly Android-local (`SystemClock.elapsedRealtime()`)
 * and must never be compared directly with Rust monotonic timestamps.
 */
data class PlaybackBufferSnapshot(
    val playbackSessionId: String,
    val playbackGeneration: Long,
    val sequenceNumber: Long,
    val playbackPositionMs: Long,
    val bufferedPositionMs: Long,
    val bufferAheadMs: Long,
    val playbackSpeed: Double,
    val playbackState: PlaybackPolicyMode,
    val isPlaying: Boolean,
    val isLoading: Boolean,
    val isBuffering: Boolean,
    val rebufferCount: Int,
    val droppedFrames: Int,
    val decoderstallCount: Int,
    val declaredBitrateBps: Long? = null,
    val observedConsumptionBps: Long? = null,
    val observedConsumptionWindowMs: Long? = null,
    val observedAtMonotonicMs: Long,
)

data class AdaptivePolicyRecommendationDto(
    val effectiveMode: String,
    val startupBufferTargetMs: Long,
    val rebufferRecoveryTargetMs: Long,
    val normalBufferTargetMs: Long,
    val maxBufferTargetMs: Long,
    val prefetchPageDepth: Int,
    val recommendedConcurrency: Int,
    val requestTimeoutSecs: Long,
    val recoveryMode: String,
    val criticalPriority: Int,
    val confidence: String,
    val confidenceScore: Double,
    val bandwidthHeadroomRatio: Double? = null,
    val estimatedTimeToExhaustionMs: Long? = null,
)

data class PlaybackPolicyResponse(
    val accepted: Boolean,
    val playbackSessionId: String,
    val playbackGeneration: Long,
    val sequenceNumber: Long,
    val adaptiveSchedulerEnabled: Boolean,
    val schedulerApplied: Boolean,
    val networkCondition: String,
    val recommendation: AdaptivePolicyRecommendationDto? = null,
)

/**
 * Phase 6.5 — Per-session Android playback telemetry coordinator.
 *
 * Pure Kotlin (no direct ExoPlayer or `LoadControl` mutations) so all state
 * classification, sequence monotonicity, buffering-vs-rebuffer distinction, and
 * coalescing rules are deterministically unit-testable.
 *
 * Disabled by default (`adaptiveEnabled = false`) until explicitly gated on.
 */
class PlaybackCoordinator(
    val sessionId: String = UUID.randomUUID().toString(),
    val adaptiveEnabled: Boolean = false,
    private val sampleIntervalMs: Long = DEFAULT_SAMPLE_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val sequenceCounter = AtomicLong(0L)

    @Volatile
    var generation: Long = 1L
        private set

    @Volatile
    var hasStartedPlaying: Boolean = false
        private set

    @Volatile
    var isSeeking: Boolean = false
        private set

    @Volatile
    var isResuming: Boolean = false
        private set

    @Volatile
    var rebufferCount: Int = 0
        private set

    @Volatile
    var droppedFrames: Int = 0
        private set

    @Volatile
    var decoderStallCount: Int = 0
        private set

    @Volatile
    var audioUnderrunCount: Int = 0
        private set

    @Volatile
    var firstRenderedFrameElapsedMs: Long? = null
        private set

    @Volatile
    var lastDecoderName: String? = null
        private set

    private var lastSentAtMs: Long = -1L

    fun recordFirstRenderedFrame(nowMs: Long = clockMs()) {
        if (firstRenderedFrameElapsedMs == null) {
            firstRenderedFrameElapsedMs = nowMs
        }
        hasStartedPlaying = true
        isSeeking = false
        isResuming = false
    }

    fun recordDecoderInitialized(decoderName: String?) {
        if (!decoderName.isNullOrBlank()) {
            lastDecoderName = decoderName
        }
    }

    fun recordDroppedFrames(count: Int) {
        if (count > 0) {
            droppedFrames += count
        }
    }

    fun recordAudioUnderrun() {
        audioUnderrunCount += 1
    }

    fun recordDecoderStall() {
        decoderStallCount += 1
    }

    fun recordSeekCommitted(): Long {
        generation += 1L
        isSeeking = true
        return generation
    }

    fun recordSeekCompleted() {
        isSeeking = false
    }

    fun recordResumeStarted() {
        generation += 1L
        isResuming = true
    }

    fun recordPlaybackReady(isPlaying: Boolean) {
        if (isPlaying) {
            hasStartedPlaying = true
            isSeeking = false
            isResuming = false
        }
    }

    /**
     * Distinguishes initial startup buffering, seeking, paused loading, resume
     * loading, and genuine mid-playback rebuffering.
     */
    fun classifyMode(
        isBuffering: Boolean,
        playWhenReady: Boolean,
        isPlaying: Boolean,
        bufferAheadMs: Long,
    ): PlaybackPolicyMode {
        if (isSeeking) return PlaybackPolicyMode.SEEKING
        if (isResuming) return PlaybackPolicyMode.RESUMING
        if (!playWhenReady) return PlaybackPolicyMode.PAUSED
        if (!hasStartedPlaying) return PlaybackPolicyMode.INITIAL_STARTUP
        if (isBuffering) {
            rebufferCount += 1
            return PlaybackPolicyMode.LOW_BUFFER
        }
        if (isPlaying && bufferAheadMs in 0L until 3_000L) {
            return PlaybackPolicyMode.LOW_BUFFER
        }
        return PlaybackPolicyMode.NORMAL
    }

    fun shouldSendSnapshot(
        nowMs: Long = clockMs(),
        stateChanged: Boolean = false,
        isPaused: Boolean = false,
    ): Boolean {
        if (isPaused && !stateChanged) return false
        if (stateChanged || lastSentAtMs < 0L) {
            lastSentAtMs = nowMs
            return true
        }
        if (nowMs - lastSentAtMs >= sampleIntervalMs) {
            lastSentAtMs = nowMs
            return true
        }
        return false
    }

    fun buildSnapshot(
        positionMs: Long,
        bufferedPositionMs: Long,
        durationMs: Long = TIME_UNSET,
        playbackSpeed: Double = 1.0,
        playWhenReady: Boolean,
        isPlaying: Boolean,
        isLoading: Boolean,
        isBuffering: Boolean,
        declaredBitrateBps: Long? = null,
        observedConsumptionBps: Long? = null,
        observedConsumptionWindowMs: Long? = null,
        nowMs: Long = clockMs(),
    ): PlaybackBufferSnapshot {
        val safePos = positionMs.coerceAtLeast(0L)
        val safeBuffered = bufferedPositionMs.coerceAtLeast(0L)
        val bufferAhead = calculateBufferAheadMs(safePos, safeBuffered, durationMs)
        val mode = classifyMode(
            isBuffering = isBuffering,
            playWhenReady = playWhenReady,
            isPlaying = isPlaying,
            bufferAheadMs = bufferAhead,
        )
        return PlaybackBufferSnapshot(
            playbackSessionId = sessionId,
            playbackGeneration = generation,
            sequenceNumber = sequenceCounter.incrementAndGet(),
            playbackPositionMs = safePos,
            bufferedPositionMs = safeBuffered,
            bufferAheadMs = bufferAhead,
            playbackSpeed = playbackSpeed.takeIf { it.isFinite() && it > 0.0 } ?: 1.0,
            playbackState = mode,
            isPlaying = isPlaying,
            isLoading = isLoading,
            isBuffering = isBuffering,
            rebufferCount = rebufferCount,
            droppedFrames = droppedFrames,
            decoderstallCount = decoderStallCount,
            declaredBitrateBps = declaredBitrateBps?.takeIf { it > 0L },
            observedConsumptionBps = observedConsumptionBps?.takeIf { it > 0L },
            observedConsumptionWindowMs = observedConsumptionWindowMs?.takeIf { it > 0L },
            observedAtMonotonicMs = nowMs,
        )
    }

    companion object {
        const val DEFAULT_SAMPLE_INTERVAL_MS: Long = 750L
        const val TIME_UNSET: Long = Long.MIN_VALUE + 1L

        /**
         * Safely computes non-negative buffer-ahead duration from Media3
         * positions, guarding against `C.TIME_UNSET` and negative/inverted values.
         */
        fun calculateBufferAheadMs(
            positionMs: Long,
            bufferedPositionMs: Long,
            durationMs: Long = TIME_UNSET,
        ): Long {
            if (positionMs == TIME_UNSET || bufferedPositionMs == TIME_UNSET) return 0L
            if (positionMs < 0L || bufferedPositionMs < 0L) return 0L
            val clampedBuffered = if (durationMs > 0L && durationMs != TIME_UNSET) {
                bufferedPositionMs.coerceAtMost(durationMs)
            } else {
                bufferedPositionMs
            }
            return (clampedBuffered - positionMs).coerceAtLeast(0L)
        }
    }
}
