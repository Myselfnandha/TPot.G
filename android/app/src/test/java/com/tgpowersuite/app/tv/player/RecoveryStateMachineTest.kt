package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryStateMachineTest {

    private fun baseSignals(
        sessionId: String = "s-1",
        generation: Long = 1L,
        positionMs: Long = 10_000L,
        bufferAheadMs: Long = 500L,
        hasStartedPlaying: Boolean = true,
        isBuffering: Boolean = true,
        isLoading: Boolean = true,
        isSeeking: Boolean = false,
        isResuming: Boolean = false,
        playWhenReady: Boolean = true,
        isEnded: Boolean = false,
        networkCondition: String = "POOR",
        telegramErrorKind: String? = null,
        droppedFramesDelta: Int = 0,
        decoderInitDelayMs: Long = 0L,
        decoderErrorCount: Int = 0,
        audioUnderrunCount: Int = 0,
        decoderName: String? = "c2.android.hevc.decoder",
        nowMs: Long = 1_000L,
    ) = RecoverySignals(
        sessionId = sessionId,
        generation = generation,
        positionMs = positionMs,
        bufferAheadMs = bufferAheadMs,
        hasStartedPlaying = hasStartedPlaying,
        isBuffering = isBuffering,
        isLoading = isLoading,
        isSeeking = isSeeking,
        isResuming = isResuming,
        playWhenReady = playWhenReady,
        isEnded = isEnded,
        networkCondition = networkCondition,
        telegramErrorKind = telegramErrorKind,
        droppedFramesDelta = droppedFramesDelta,
        decoderInitDelayMs = decoderInitDelayMs,
        decoderErrorCount = decoderErrorCount,
        audioUnderrunCount = audioUnderrunCount,
        decoderName = decoderName,
        nowMs = nowMs,
    )

    @Test
    fun distinguishesNonNetworkLifecycleCausesFromStarvation() {
        val sm = RecoveryStateMachine()
        assertEquals(RebufferCause.MEDIA_COMPLETION, sm.classifyCause(baseSignals(isEnded = true)))
        assertEquals(RebufferCause.USER_PAUSE, sm.classifyCause(baseSignals(playWhenReady = false)))
        assertEquals(RebufferCause.SEEK_BUFFERING, sm.classifyCause(baseSignals(isSeeking = true)))
        assertEquals(RebufferCause.RESUME_BUFFERING, sm.classifyCause(baseSignals(isResuming = true)))
        assertEquals(RebufferCause.INITIAL_STARTUP, sm.classifyCause(baseSignals(hasStartedPlaying = false)))
        assertEquals(
            RebufferCause.DECODER_INIT_DELAY,
            sm.classifyCause(baseSignals(hasStartedPlaying = false, decoderInitDelayMs = 2_500L)),
        )
    }

    @Test
    fun networkStarvationSuppressesPrefetchPrioritizesP0AndCompletesOnRecovery() {
        val sm = RecoveryStateMachine()
        val d1 = sm.onSignals(baseSignals(networkCondition = "POOR", bufferAheadMs = 400L, nowMs = 1_000L))
        assertEquals(RecoveryState.NETWORK_RECOVERY, d1.state)
        assertEquals(RebufferCause.NETWORK_STARVATION, d1.cause)
        assertEquals(RecoveryAction.SUPPRESS_PREFETCH_PRIORITIZE_P0, d1.action)
        assertTrue(d1.suppressPrefetch)
        assertEquals(0, d1.criticalPriority)

        // Recovered frame finishes cycle and stores telemetry record.
        val done = sm.recordRecoveredFrame(nowMs = 2_400L, wastedBytes = 131_072L)
        assertEquals(RecoveryState.RECOVERY_COMPLETE, done.state)
        assertEquals(RecoveryAction.RESUME_PROGRESSIVE_PREFETCH, done.action)
        assertFalse(done.suppressPrefetch)
        assertNotNull(done.record)
        assertEquals(1_400L, done.record!!.totalInterruptionDurationMs)
        assertEquals(131_072L, done.record.wastedBytes)
        assertEquals(true, done.record.succeeded)
    }

    @Test
    fun decoderRecoveryNeverEscalatesPrefetchAndTriggersFallbackOnRepeatedErrors() {
        val sm = RecoveryStateMachine()
        // Transient single decoder error does NOT trigger fallback.
        val d1 = sm.onSignals(
            baseSignals(networkCondition = "EXCELLENT", bufferAheadMs = 12_000L, decoderErrorCount = 1, nowMs = 1_000L),
        )
        assertEquals(RecoveryState.DECODER_RECOVERY, d1.state)
        assertEquals(RebufferCause.DECODER_STALL, d1.cause)
        assertFalse(d1.suppressPrefetch)
        assertFalse(d1.shouldEvaluateDecoderFallback)

        // Repeated decoder errors recommend fallback evaluation.
        val d2 = sm.onSignals(
            baseSignals(networkCondition = "EXCELLENT", bufferAheadMs = 12_000L, decoderErrorCount = 2, nowMs = 1_500L),
        )
        assertEquals(RecoveryAction.EVALUATE_DECODER_FALLBACK, d2.action)
        assertTrue(d2.shouldEvaluateDecoderFallback)
    }

    @Test
    fun telegramRecoveryHandlesTimeoutAndDcErrorsWithBoundedRetries() {
        val sm = RecoveryStateMachine(maxRetriesPerCause = 2)
        val r1 = sm.onSignals(baseSignals(telegramErrorKind = "timeout", nowMs = 1_000L))
        assertEquals(RecoveryState.TELEGRAM_RECOVERY, r1.state)
        assertEquals(RebufferCause.TELEGRAM_TIMEOUT, r1.cause)
        assertEquals(RecoveryAction.RETRY_TELEGRAM_FETCH, r1.action)

        val r2 = sm.onSignals(baseSignals(telegramErrorKind = "flood_wait", nowMs = 2_000L))
        assertEquals(RebufferCause.TELEGRAM_DC_DISCONNECT, r2.cause)
        assertEquals(RecoveryAction.RETRY_TELEGRAM_FETCH, r2.action)

        // Third retry exceeds maxRetriesPerCause=2 -> HOLD_EXHAUSTED (no endless loop).
        val r3 = sm.onSignals(baseSignals(telegramErrorKind = "timeout", nowMs = 3_000L))
        assertEquals(RecoveryAction.HOLD_EXHAUSTED, r3.action)
    }

    @Test
    fun recoveryTimeoutMarksFailureAndSessionStateIsIsolated() {
        val a = RecoveryStateMachine(recoveryTimeoutMs = 5_000L)
        val b = RecoveryStateMachine(recoveryTimeoutMs = 5_000L)

        a.onSignals(baseSignals(sessionId = "A", nowMs = 1_000L))
        val timedOut = a.onSignals(baseSignals(sessionId = "A", nowMs = 7_000L))
        assertEquals(RecoveryAction.HOLD_EXHAUSTED, timedOut.action)
        assertEquals(false, timedOut.record?.succeeded)
        assertEquals(1, a.telemetryHistory().size)

        // Session B remains completely unaffected.
        assertEquals(RecoveryState.NORMAL_PLAYBACK, b.state)
        assertEquals(0, b.telemetryHistory().size)
    }

    @Test
    fun droppedFramesAndAudioUnderrunsAreClassifiedSeparately() {
        val sm = RecoveryStateMachine()
        assertEquals(
            RebufferCause.DROPPED_FRAME_OVERLOAD,
            sm.classifyCause(baseSignals(networkCondition = "GOOD", bufferAheadMs = 10_000L, droppedFramesDelta = 20)),
        )
        assertEquals(
            RebufferCause.AUDIO_UNDERRUN,
            sm.classifyCause(baseSignals(networkCondition = "GOOD", bufferAheadMs = 10_000L, audioUnderrunCount = 1)),
        )
    }
}
