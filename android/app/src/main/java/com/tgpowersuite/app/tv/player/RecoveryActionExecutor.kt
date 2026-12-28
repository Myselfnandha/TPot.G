package com.tgpowersuite.app.tv.player

/**
 * Runtime action hooks executed by [RecoveryActionExecutor].
 * Implemented against existing `TvPlayerScreen` / Rust bridge components
 * without introducing a second player or streaming backend.
 */
interface RecoveryRuntimeHooks {
    fun onSuppressPrefetchAndPrioritizeP0(sessionId: String, generation: Long)
    fun onRetryTelegramFetch(sessionId: String, generation: Long, cause: RebufferCause)
    fun onEvaluateDecoderFallback(sessionId: String, generation: Long, decoderName: String?)
    fun onWaitForRecoveryBuffer(sessionId: String, generation: Long)
    fun onResumeProgressivePrefetch(sessionId: String, generation: Long)
    fun onHoldExhausted(sessionId: String, generation: Long, cause: RebufferCause?)
    fun onCancelObsoleteRecovery(sessionId: String, obsoleteGeneration: Long)
}

data class ExecutedRecoveryOutcome(
    val executed: Boolean,
    val action: RecoveryAction,
    val skippedReason: String? = null,
)

/**
 * Phase 6.7 — Generation-aware executor that connects [RecoveryStateMachine]
 * decisions to real runtime actions.
 *
 * Guarantees:
 * - Strictly scoped to a single [sessionId] (cross-session isolation).
 * - Rejects stale events from previous generations (`eventGeneration < currentGeneration`).
 * - Respects Telegram `flood-wait` deadlines (never retries early).
 * - Never recreates `ExoPlayer` for transient buffering or dropped frames.
 * - Cancels obsolete recovery work immediately when a new seek/generation commits.
 */
class RecoveryActionExecutor(
    val sessionId: String,
    private val hooks: RecoveryRuntimeHooks,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    initialGeneration: Long = 1L,
) {
    @Volatile
    var currentGeneration: Long = initialGeneration
        private set

    @Volatile
    var floodWaitUntilMs: Long = 0L
        private set

    @Volatile
    var lastExecutedAction: RecoveryAction? = null
        private set

    @Volatile
    var lastActionGeneration: Long = 0L
        private set

    /**
     * Records a server-provided Telegram `FLOOD_WAIT` (`Retry-After`) deadline.
     * Prevents [RecoveryAction.RETRY_TELEGRAM_FETCH] from firing before it expires.
     */
    fun recordFloodWait(retryAfterSeconds: Long, nowMs: Long = clockMs()) {
        val waitMs = (retryAfterSeconds.coerceAtLeast(1L)) * 1_000L
        val until = nowMs + waitMs
        if (until > floodWaitUntilMs) {
            floodWaitUntilMs = until
        }
    }

    /**
     * Immediately invalidates obsolete recovery work when a new seek or resume
     * advances the playback generation.
     */
    fun cancelObsoleteWork(newGeneration: Long) {
        val prev = currentGeneration
        if (newGeneration > prev) {
            currentGeneration = newGeneration
            hooks.onCancelObsoleteRecovery(sessionId, prev)
        }
    }

    /**
     * Executes a [RecoveryDecision] if and only if it belongs to this session
     * and the current authoritative generation.
     */
    fun execute(
        eventSessionId: String,
        eventGeneration: Long,
        decision: RecoveryDecision,
        decoderName: String? = null,
        nowMs: Long = clockMs(),
    ): ExecutedRecoveryOutcome {
        if (eventSessionId != sessionId) {
            return ExecutedRecoveryOutcome(
                executed = false,
                action = decision.action,
                skippedReason = "session_mismatch",
            )
        }
        if (eventGeneration < currentGeneration) {
            return ExecutedRecoveryOutcome(
                executed = false,
                action = decision.action,
                skippedReason = "stale_generation",
            )
        }
        if (eventGeneration > currentGeneration) {
            currentGeneration = eventGeneration
        }

        val action = decision.action
        if (action == RecoveryAction.NONE) {
            return ExecutedRecoveryOutcome(
                executed = false,
                action = action,
                skippedReason = "no_action",
            )
        }

        when (action) {
            RecoveryAction.SUPPRESS_PREFETCH_PRIORITIZE_P0 -> {
                hooks.onSuppressPrefetchAndPrioritizeP0(sessionId, currentGeneration)
            }
            RecoveryAction.RETRY_TELEGRAM_FETCH -> {
                if (nowMs < floodWaitUntilMs) {
                    return ExecutedRecoveryOutcome(
                        executed = false,
                        action = action,
                        skippedReason = "flood_wait_active",
                    )
                }
                val cause = decision.cause ?: RebufferCause.TELEGRAM_TIMEOUT
                hooks.onRetryTelegramFetch(sessionId, currentGeneration, cause)
            }
            RecoveryAction.EVALUATE_DECODER_FALLBACK -> {
                if (!decision.shouldEvaluateDecoderFallback) {
                    return ExecutedRecoveryOutcome(
                        executed = false,
                        action = action,
                        skippedReason = "fallback_not_justified",
                    )
                }
                hooks.onEvaluateDecoderFallback(sessionId, currentGeneration, decoderName)
            }
            RecoveryAction.WAIT_FOR_RECOVERY_BUFFER -> {
                hooks.onWaitForRecoveryBuffer(sessionId, currentGeneration)
            }
            RecoveryAction.RESUME_PROGRESSIVE_PREFETCH -> {
                hooks.onResumeProgressivePrefetch(sessionId, currentGeneration)
            }
            RecoveryAction.HOLD_EXHAUSTED -> {
                hooks.onHoldExhausted(sessionId, currentGeneration, decision.cause)
            }
            RecoveryAction.NONE -> Unit
        }

        lastExecutedAction = action
        lastActionGeneration = currentGeneration
        return ExecutedRecoveryOutcome(executed = true, action = action)
    }
}
