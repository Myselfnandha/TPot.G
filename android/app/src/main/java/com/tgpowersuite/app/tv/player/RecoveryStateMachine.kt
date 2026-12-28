package com.tgpowersuite.app.tv.player

import java.util.ArrayDeque

/**
 * Distinct buffering / interruption causes (Phase 6.7 Step 1).
 * Never collapses all `Player.STATE_BUFFERING` events into network rebuffering.
 */
enum class RebufferCause {
    INITIAL_STARTUP,
    SEEK_BUFFERING,
    RESUME_BUFFERING,
    NETWORK_STARVATION,
    TELEGRAM_TIMEOUT,
    TELEGRAM_DC_DISCONNECT,
    DECODER_INIT_DELAY,
    DECODER_STALL,
    DROPPED_FRAME_OVERLOAD,
    AUDIO_UNDERRUN,
    USER_PAUSE,
    MEDIA_COMPLETION,
}

/**
 * Explicit recovery state machine states (Phase 6.7 Step 5).
 */
enum class RecoveryState {
    NORMAL_PLAYBACK,
    BUFFERING_DETECTED,
    NETWORK_RECOVERY,
    DECODER_RECOVERY,
    TELEGRAM_RECOVERY,
    PLAYBACK_RESUMING,
    RECOVERY_COMPLETE,
}

enum class RecoveryAction {
    NONE,
    SUPPRESS_PREFETCH_PRIORITIZE_P0,
    RETRY_TELEGRAM_FETCH,
    EVALUATE_DECODER_FALLBACK,
    WAIT_FOR_RECOVERY_BUFFER,
    RESUME_PROGRESSIVE_PREFETCH,
    HOLD_EXHAUSTED,
}

data class RecoverySignals(
    val sessionId: String,
    val generation: Long,
    val positionMs: Long,
    val bufferAheadMs: Long,
    val hasStartedPlaying: Boolean,
    val isBuffering: Boolean,
    val isLoading: Boolean,
    val isSeeking: Boolean,
    val isResuming: Boolean,
    val playWhenReady: Boolean,
    val isEnded: Boolean,
    val networkCondition: String = "UNKNOWN",
    val telegramErrorKind: String? = null,
    val droppedFramesDelta: Int = 0,
    val decoderInitDelayMs: Long = 0L,
    val decoderErrorCount: Int = 0,
    val audioUnderrunCount: Int = 0,
    val decoderName: String? = null,
    val nowMs: Long,
)

data class RecoveryTelemetryRecord(
    val sessionId: String,
    val generation: Long,
    val startedAtMs: Long,
    val cause: RebufferCause,
    val lastValidPositionMs: Long,
    val bufferAheadAtInterruptionMs: Long,
    val networkCondition: String,
    val decoderName: String?,
    val action: RecoveryAction,
    val retryCount: Int,
    val timeToRecoveredFrameMs: Long? = null,
    val totalInterruptionDurationMs: Long? = null,
    val wastedBytes: Long = 0L,
    val succeeded: Boolean? = null,
)

data class RecoveryDecision(
    val state: RecoveryState,
    val cause: RebufferCause?,
    val action: RecoveryAction,
    val suppressPrefetch: Boolean,
    val criticalPriority: Int,
    val retryCount: Int,
    val shouldEvaluateDecoderFallback: Boolean,
    val record: RecoveryTelemetryRecord? = null,
)

/**
 * Phase 6.7 — Per-session intelligent rebuffer detection & recovery state machine.
 *
 * - Pure Kotlin, deterministic, unit-testable, safe for both TV and Phone players.
 * - Bounded retries, timeouts, and hysteresis prevent endless recovery loops.
 * - Bounded telemetry history ([MAX_HISTORY]) prevents unbounded memory growth.
 * - Does not recreate ExoPlayer or alter `AdaptiveLoadControl`.
 */
class RecoveryStateMachine(
    val maxRetriesPerCause: Int = DEFAULT_MAX_RETRIES,
    val recoveryTimeoutMs: Long = DEFAULT_RECOVERY_TIMEOUT_MS,
    val droppedFrameThreshold: Int = DEFAULT_DROPPED_FRAME_THRESHOLD,
    val decoderInitDelayThresholdMs: Long = DEFAULT_DECODER_INIT_DELAY_THRESHOLD_MS,
    val lowBufferThresholdMs: Long = DEFAULT_LOW_BUFFER_THRESHOLD_MS,
    val healthyResumeBufferMs: Long = DEFAULT_HEALTHY_RESUME_BUFFER_MS,
) {
    var state: RecoveryState = RecoveryState.NORMAL_PLAYBACK
        private set

    var activeCause: RebufferCause? = null
        private set

    var retryCount: Int = 0
        private set

    private var recoveryStartedAtMs: Long = -1L
    private var lastValidPositionMs: Long = 0L
    private var activeRecord: RecoveryTelemetryRecord? = null
    private val history = ArrayDeque<RecoveryTelemetryRecord>(MAX_HISTORY)

    fun telemetryHistory(): List<RecoveryTelemetryRecord> = history.toList()

    fun reset() {
        state = RecoveryState.NORMAL_PLAYBACK
        activeCause = null
        retryCount = 0
        recoveryStartedAtMs = -1L
        activeRecord = null
    }

    /**
     * Strictly classifies the dominant playback interruption cause without
     * treating startup, seek, resume, pause, or completion as network starvation.
     */
    fun classifyCause(signals: RecoverySignals): RebufferCause? {
        if (signals.isEnded) return RebufferCause.MEDIA_COMPLETION
        if (!signals.playWhenReady) return RebufferCause.USER_PAUSE
        if (signals.isSeeking) return RebufferCause.SEEK_BUFFERING
        if (signals.isResuming) return RebufferCause.RESUME_BUFFERING
        if (!signals.hasStartedPlaying) {
            return if (signals.decoderInitDelayMs >= decoderInitDelayThresholdMs) {
                RebufferCause.DECODER_INIT_DELAY
            } else {
                RebufferCause.INITIAL_STARTUP
            }
        }

        // Telegram-specific failures take precedence over generic starvation.
        when (signals.telegramErrorKind?.lowercase()) {
            "timeout" -> return RebufferCause.TELEGRAM_TIMEOUT
            "dc_disconnect", "file_migrate", "flood_wait", "file_ref_expired", "partial_page_fail" ->
                return RebufferCause.TELEGRAM_DC_DISCONNECT
        }

        val networkHealthy = signals.networkCondition.equals("EXCELLENT", ignoreCase = true) ||
            signals.networkCondition.equals("GOOD", ignoreCase = true)

        if (signals.decoderErrorCount > 0 && networkHealthy) {
            return RebufferCause.DECODER_STALL
        }
        if (signals.droppedFramesDelta >= droppedFrameThreshold) {
            return RebufferCause.DROPPED_FRAME_OVERLOAD
        }
        if (signals.audioUnderrunCount > 0 && signals.bufferAheadMs >= lowBufferThresholdMs) {
            return RebufferCause.AUDIO_UNDERRUN
        }
        if (signals.isBuffering && signals.bufferAheadMs < lowBufferThresholdMs) {
            return RebufferCause.NETWORK_STARVATION
        }
        if (signals.isBuffering && networkHealthy) {
            return RebufferCause.DECODER_STALL
        }
        if (signals.isBuffering) {
            return RebufferCause.NETWORK_STARVATION
        }
        return null
    }

    fun onSignals(signals: RecoverySignals): RecoveryDecision {
        if (signals.positionMs > 0L) {
            lastValidPositionMs = signals.positionMs
        }

        val cause = classifyCause(signals)

        // Non-recovery lifecycle states leave the machine clean.
        if (cause == null ||
            cause == RebufferCause.USER_PAUSE ||
            cause == RebufferCause.MEDIA_COMPLETION ||
            cause == RebufferCause.INITIAL_STARTUP ||
            cause == RebufferCause.SEEK_BUFFERING ||
            cause == RebufferCause.RESUME_BUFFERING
        ) {
            if (state != RecoveryState.NORMAL_PLAYBACK &&
                state != RecoveryState.RECOVERY_COMPLETE &&
                !signals.isBuffering &&
                signals.bufferAheadMs >= healthyResumeBufferMs
            ) {
                return finishRecovery(signals.nowMs, succeeded = true, wastedBytes = 0L)
            }
            if (cause == null && state == RecoveryState.RECOVERY_COMPLETE) {
                state = RecoveryState.NORMAL_PLAYBACK
                activeCause = null
                retryCount = 0
            }
            return RecoveryDecision(
                state = state,
                cause = cause,
                action = RecoveryAction.NONE,
                suppressPrefetch = cause == RebufferCause.SEEK_BUFFERING || cause == RebufferCause.USER_PAUSE,
                criticalPriority = if (cause == RebufferCause.SEEK_BUFFERING || cause == RebufferCause.INITIAL_STARTUP || cause == RebufferCause.RESUME_BUFFERING) 0 else 1,
                retryCount = retryCount,
                shouldEvaluateDecoderFallback = false,
            )
        }

        // Start a new recovery cycle when entering from NORMAL_PLAYBACK / RECOVERY_COMPLETE.
        if (state == RecoveryState.NORMAL_PLAYBACK || state == RecoveryState.RECOVERY_COMPLETE) {
            state = RecoveryState.BUFFERING_DETECTED
            activeCause = cause
            retryCount = 0
            recoveryStartedAtMs = signals.nowMs
        }

        // Enforce bounded recovery timeout.
        if (recoveryStartedAtMs >= 0L && signals.nowMs - recoveryStartedAtMs >= recoveryTimeoutMs) {
            val failedRecord = finalizeActiveRecord(
                nowMs = signals.nowMs,
                succeeded = false,
                wastedBytes = 0L,
                overrideAction = RecoveryAction.HOLD_EXHAUSTED,
            )
            state = RecoveryState.NORMAL_PLAYBACK
            activeCause = cause
            return RecoveryDecision(
                state = state,
                cause = cause,
                action = RecoveryAction.HOLD_EXHAUSTED,
                suppressPrefetch = true,
                criticalPriority = 0,
                retryCount = retryCount,
                shouldEvaluateDecoderFallback = cause == RebufferCause.DECODER_STALL,
                record = failedRecord,
            )
        }

        // Transition into specific recovery mode.
        val targetState = when (cause) {
            RebufferCause.NETWORK_STARVATION -> RecoveryState.NETWORK_RECOVERY
            RebufferCause.TELEGRAM_TIMEOUT,
            RebufferCause.TELEGRAM_DC_DISCONNECT,
            -> RecoveryState.TELEGRAM_RECOVERY
            RebufferCause.DECODER_INIT_DELAY,
            RebufferCause.DECODER_STALL,
            RebufferCause.DROPPED_FRAME_OVERLOAD,
            RebufferCause.AUDIO_UNDERRUN,
            -> RecoveryState.DECODER_RECOVERY
            else -> RecoveryState.BUFFERING_DETECTED
        }

        // Bounded retry counter prevents endless recovery loops.
        val action: RecoveryAction
        val shouldFallback: Boolean
        val suppressPrefetch: Boolean
        val priority: Int

        if (retryCount >= maxRetriesPerCause) {
            action = RecoveryAction.HOLD_EXHAUSTED
            shouldFallback = targetState == RecoveryState.DECODER_RECOVERY
            suppressPrefetch = targetState != RecoveryState.DECODER_RECOVERY
            priority = 0
            state = targetState
        } else {
            retryCount += 1
            state = targetState
            when (targetState) {
                RecoveryState.NETWORK_RECOVERY -> {
                    action = if (signals.bufferAheadMs >= healthyResumeBufferMs) {
                        state = RecoveryState.PLAYBACK_RESUMING
                        RecoveryAction.RESUME_PROGRESSIVE_PREFETCH
                    } else {
                        RecoveryAction.SUPPRESS_PREFETCH_PRIORITIZE_P0
                    }
                    shouldFallback = false
                    suppressPrefetch = state != RecoveryState.PLAYBACK_RESUMING
                    priority = 0
                }
                RecoveryState.TELEGRAM_RECOVERY -> {
                    action = RecoveryAction.RETRY_TELEGRAM_FETCH
                    shouldFallback = false
                    suppressPrefetch = true
                    priority = 0
                }
                RecoveryState.DECODER_RECOVERY -> {
                    // Never escalate network prefetch to fix a decoder stall.
                    shouldFallback = cause == RebufferCause.DECODER_STALL && signals.decoderErrorCount >= 2
                    action = if (shouldFallback) {
                        RecoveryAction.EVALUATE_DECODER_FALLBACK
                    } else {
                        RecoveryAction.WAIT_FOR_RECOVERY_BUFFER
                    }
                    suppressPrefetch = false
                    priority = 1
                }
                else -> {
                    action = RecoveryAction.WAIT_FOR_RECOVERY_BUFFER
                    shouldFallback = false
                    suppressPrefetch = true
                    priority = 0
                }
            }
        }

        val rec = RecoveryTelemetryRecord(
            sessionId = signals.sessionId,
            generation = signals.generation,
            startedAtMs = recoveryStartedAtMs,
            cause = cause,
            lastValidPositionMs = lastValidPositionMs,
            bufferAheadAtInterruptionMs = signals.bufferAheadMs,
            networkCondition = signals.networkCondition,
            decoderName = signals.decoderName,
            action = action,
            retryCount = retryCount,
        )
        activeRecord = rec

        return RecoveryDecision(
            state = state,
            cause = cause,
            action = action,
            suppressPrefetch = suppressPrefetch,
            criticalPriority = priority,
            retryCount = retryCount,
            shouldEvaluateDecoderFallback = shouldFallback,
            record = rec,
        )
    }

    fun recordRecoveredFrame(nowMs: Long, wastedBytes: Long = 0L): RecoveryDecision =
        finishRecovery(nowMs, succeeded = true, wastedBytes = wastedBytes)

    private fun finishRecovery(
        nowMs: Long,
        succeeded: Boolean,
        wastedBytes: Long,
    ): RecoveryDecision {
        val completed = finalizeActiveRecord(nowMs, succeeded, wastedBytes, RecoveryAction.RESUME_PROGRESSIVE_PREFETCH)
        val finishedCause = activeCause
        state = RecoveryState.RECOVERY_COMPLETE
        retryCount = 0
        recoveryStartedAtMs = -1L
        return RecoveryDecision(
            state = state,
            cause = finishedCause,
            action = RecoveryAction.RESUME_PROGRESSIVE_PREFETCH,
            suppressPrefetch = false,
            criticalPriority = 1,
            retryCount = 0,
            shouldEvaluateDecoderFallback = false,
            record = completed,
        )
    }

    private fun finalizeActiveRecord(
        nowMs: Long,
        succeeded: Boolean,
        wastedBytes: Long,
        overrideAction: RecoveryAction,
    ): RecoveryTelemetryRecord? {
        val current = activeRecord ?: return null
        val elapsed = (nowMs - current.startedAtMs).coerceAtLeast(0L)
        val finished = current.copy(
            action = overrideAction,
            timeToRecoveredFrameMs = if (succeeded) elapsed else null,
            totalInterruptionDurationMs = elapsed,
            wastedBytes = wastedBytes,
            succeeded = succeeded,
        )
        while (history.size >= MAX_HISTORY) {
            history.removeFirst()
        }
        history.addLast(finished)
        activeRecord = null
        return finished
    }

    companion object {
        const val MAX_HISTORY: Int = 32
        const val DEFAULT_MAX_RETRIES: Int = 3
        const val DEFAULT_RECOVERY_TIMEOUT_MS: Long = 15_000L
        const val DEFAULT_DROPPED_FRAME_THRESHOLD: Int = 15
        const val DEFAULT_DECODER_INIT_DELAY_THRESHOLD_MS: Long = 2_000L
        const val DEFAULT_LOW_BUFFER_THRESHOLD_MS: Long = 3_000L
        const val DEFAULT_HEALTHY_RESUME_BUFFER_MS: Long = 6_000L
    }
}
