package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryActionExecutorTest {

    private class FakeHooks : RecoveryRuntimeHooks {
        val events = mutableListOf<String>()
        var suppressCount = 0
        var retryCount = 0
        var fallbackCount = 0
        var waitCount = 0
        var resumeCount = 0
        var exhaustedCount = 0
        val cancelledGenerations = mutableListOf<Long>()

        override fun onSuppressPrefetchAndPrioritizeP0(sessionId: String, generation: Long) {
            suppressCount++
            events.add("suppress:$sessionId:g$generation")
        }

        override fun onRetryTelegramFetch(sessionId: String, generation: Long, cause: RebufferCause) {
            retryCount++
            events.add("retry:$sessionId:g$generation:$cause")
        }

        override fun onEvaluateDecoderFallback(sessionId: String, generation: Long, decoderName: String?) {
            fallbackCount++
            events.add("fallback:$sessionId:g$generation:$decoderName")
        }

        override fun onWaitForRecoveryBuffer(sessionId: String, generation: Long) {
            waitCount++
            events.add("wait:$sessionId:g$generation")
        }

        override fun onResumeProgressivePrefetch(sessionId: String, generation: Long) {
            resumeCount++
            events.add("resume:$sessionId:g$generation")
        }

        override fun onHoldExhausted(sessionId: String, generation: Long, cause: RebufferCause?) {
            exhaustedCount++
            events.add("exhausted:$sessionId:g$generation:$cause")
        }

        override fun onCancelObsoleteRecovery(sessionId: String, obsoleteGeneration: Long) {
            cancelledGenerations.add(obsoleteGeneration)
            events.add("cancel:$sessionId:g$obsoleteGeneration")
        }
    }

    private fun signals(
        sessionId: String = "sess-1",
        generation: Long = 1L,
        bufferAheadMs: Long = 400L,
        hasStartedPlaying: Boolean = true,
        isBuffering: Boolean = true,
        isSeeking: Boolean = false,
        playWhenReady: Boolean = true,
        isEnded: Boolean = false,
        networkCondition: String = "POOR",
        telegramErrorKind: String? = null,
        droppedFramesDelta: Int = 0,
        decoderErrorCount: Int = 0,
        decoderName: String? = "c2.android.hevc.decoder",
        nowMs: Long = 1_000L,
    ) = RecoverySignals(
        sessionId = sessionId,
        generation = generation,
        positionMs = 10_000L,
        bufferAheadMs = bufferAheadMs,
        hasStartedPlaying = hasStartedPlaying,
        isBuffering = isBuffering,
        isLoading = isBuffering,
        isSeeking = isSeeking,
        isResuming = false,
        playWhenReady = playWhenReady,
        isEnded = isEnded,
        networkCondition = networkCondition,
        telegramErrorKind = telegramErrorKind,
        droppedFramesDelta = droppedFramesDelta,
        decoderErrorCount = decoderErrorCount,
        decoderName = decoderName,
        nowMs = nowMs,
    )

    @Test
    fun `1 network starvation suppresses prefetch prioritizes P0 then resumes progressively`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine()
        val exec = RecoveryActionExecutor("sess-1", hooks)

        val d1 = sm.onSignals(signals(bufferAheadMs = 400L, networkCondition = "POOR", nowMs = 1_000L))
        val o1 = exec.execute("sess-1", 1L, d1, nowMs = 1_000L)
        assertTrue(o1.executed)
        assertEquals(1, hooks.suppressCount)

        val done = sm.recordRecoveredFrame(nowMs = 2_200L)
        val o2 = exec.execute("sess-1", 1L, done, nowMs = 2_200L)
        assertTrue(o2.executed)
        assertEquals(1, hooks.resumeCount)
        assertEquals(listOf("suppress:sess-1:g1", "resume:sess-1:g1"), hooks.events)
    }

    @Test
    fun `2 telegram timeout triggers existing retry path and recovers`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine()
        val exec = RecoveryActionExecutor("sess-1", hooks)

        val d = sm.onSignals(signals(telegramErrorKind = "timeout", nowMs = 1_000L))
        val o = exec.execute("sess-1", 1L, d, nowMs = 1_000L)
        assertTrue(o.executed)
        assertEquals(1, hooks.retryCount)
        assertTrue(hooks.events.single().contains("TELEGRAM_TIMEOUT"))

        val done = sm.recordRecoveredFrame(nowMs = 2_000L)
        exec.execute("sess-1", 1L, done, nowMs = 2_000L)
        assertEquals(1, hooks.resumeCount)
    }

    @Test
    fun `3 telegram flood wait blocks early retries until server deadline expires`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine()
        var nowMs = 1_000L
        val exec = RecoveryActionExecutor("sess-1", hooks, clockMs = { nowMs })

        exec.recordFloodWait(retryAfterSeconds = 10L, nowMs = nowMs)
        val d1 = sm.onSignals(signals(telegramErrorKind = "flood_wait", nowMs = nowMs))
        val early = exec.execute("sess-1", 1L, d1, nowMs = 5_000L)
        assertFalse(early.executed)
        assertEquals("flood_wait_active", early.skippedReason)
        assertEquals(0, hooks.retryCount)

        // After Retry-After expires, retry proceeds.
        nowMs = 11_500L
        val d2 = sm.onSignals(signals(telegramErrorKind = "timeout", nowMs = nowMs))
        val allowed = exec.execute("sess-1", 1L, d2, nowMs = nowMs)
        assertTrue(allowed.executed)
        assertEquals(1, hooks.retryCount)
    }

    @Test
    fun `4 repeated decoder failure evaluates fallback without escalating prefetch`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine()
        val exec = RecoveryActionExecutor("sess-1", hooks)

        val d1 = sm.onSignals(signals(networkCondition = "EXCELLENT", bufferAheadMs = 12_000L, decoderErrorCount = 1, nowMs = 1_000L))
        exec.execute("sess-1", 1L, d1, "c2.android.hevc.decoder", nowMs = 1_000L)
        assertEquals(0, hooks.fallbackCount)
        assertEquals(1, hooks.waitCount)
        assertEquals(0, hooks.suppressCount)

        val d2 = sm.onSignals(signals(networkCondition = "EXCELLENT", bufferAheadMs = 12_000L, decoderErrorCount = 2, nowMs = 1_500L))
        exec.execute("sess-1", 1L, d2, "c2.android.hevc.decoder", nowMs = 1_500L)
        assertEquals(1, hooks.fallbackCount)
        assertEquals(0, hooks.suppressCount)
    }

    @Test
    fun `5 dropped frames without decoder failure do not trigger decoder fallback`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine()
        val exec = RecoveryActionExecutor("sess-1", hooks)

        val d = sm.onSignals(
            signals(networkCondition = "EXCELLENT", bufferAheadMs = 10_000L, droppedFramesDelta = 25, decoderErrorCount = 0, nowMs = 1_000L),
        )
        exec.execute("sess-1", 1L, d, "c2.android.hevc.decoder", nowMs = 1_000L)
        assertEquals(0, hooks.fallbackCount)
        assertEquals(1, hooks.waitCount)
    }

    @Test
    fun `6 seek during recovery cancels obsolete generation and ignores stale actions`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine()
        val exec = RecoveryActionExecutor("sess-1", hooks, initialGeneration = 1L)

        // Start recovery on gen 1.
        val oldDecision = sm.onSignals(signals(generation = 1L, networkCondition = "POOR", nowMs = 1_000L))

        // Seek advances to gen 2 -> cancels obsolete gen 1.
        exec.cancelObsoleteWork(newGeneration = 2L)
        assertEquals(listOf(1L), hooks.cancelledGenerations)

        // Late gen 1 decision must be ignored.
        val staleOutcome = exec.execute("sess-1", 1L, oldDecision, nowMs = 1_200L)
        assertFalse(staleOutcome.executed)
        assertEquals("stale_generation", staleOutcome.skippedReason)
        assertEquals(0, hooks.suppressCount)

        // New gen 2 recovery executes normally.
        sm.reset()
        val newDecision = sm.onSignals(signals(generation = 2L, networkCondition = "POOR", nowMs = 1_300L))
        val newOutcome = exec.execute("sess-1", 2L, newDecision, nowMs = 1_300L)
        assertTrue(newOutcome.executed)
        assertEquals(1, hooks.suppressCount)
        assertEquals(2L, exec.lastActionGeneration)
    }

    @Test
    fun `7 two concurrent sessions remain completely isolated`() {
        val hooksA = FakeHooks()
        val hooksB = FakeHooks()
        val smA = RecoveryStateMachine()
        val smB = RecoveryStateMachine()
        val execA = RecoveryActionExecutor("sess-A", hooksA)
        val execB = RecoveryActionExecutor("sess-B", hooksB)

        val dA = smA.onSignals(signals(sessionId = "sess-A", networkCondition = "POOR", nowMs = 1_000L))
        execA.execute("sess-A", 1L, dA, nowMs = 1_000L)

        // Session A decision must be rejected by Session B executor.
        val cross = execB.execute("sess-A", 1L, dA, nowMs = 1_000L)
        assertFalse(cross.executed)
        assertEquals("session_mismatch", cross.skippedReason)
        assertEquals(0, hooksB.suppressCount)
        assertEquals(RecoveryState.NORMAL_PLAYBACK, smB.state)
    }

    @Test
    fun `8 pause and media completion never trigger network recovery loop`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine()
        val exec = RecoveryActionExecutor("sess-1", hooks)

        val paused = sm.onSignals(signals(playWhenReady = false, isBuffering = true, nowMs = 1_000L))
        val oPaused = exec.execute("sess-1", 1L, paused, nowMs = 1_000L)
        assertFalse(oPaused.executed)
        assertEquals(RebufferCause.USER_PAUSE, paused.cause)

        val ended = sm.onSignals(signals(isEnded = true, isBuffering = true, nowMs = 2_000L))
        val oEnded = exec.execute("sess-1", 1L, ended, nowMs = 2_000L)
        assertFalse(oEnded.executed)
        assertEquals(RebufferCause.MEDIA_COMPLETION, ended.cause)
        assertEquals(0, hooks.suppressCount)
        assertEquals(0, hooks.retryCount)
    }

    @Test
    fun `9 recovery timeout yields bounded HOLD_EXHAUSTED without endless retries`() {
        val hooks = FakeHooks()
        val sm = RecoveryStateMachine(maxRetriesPerCause = 3, recoveryTimeoutMs = 15_000L)
        val exec = RecoveryActionExecutor("sess-1", hooks)

        val d1 = sm.onSignals(signals(networkCondition = "POOR", nowMs = 1_000L))
        exec.execute("sess-1", 1L, d1, nowMs = 1_000L)

        val timedOut = sm.onSignals(signals(networkCondition = "POOR", nowMs = 16_500L))
        val out = exec.execute("sess-1", 1L, timedOut, nowMs = 16_500L)
        assertTrue(out.executed)
        assertEquals(RecoveryAction.HOLD_EXHAUSTED, out.action)
        assertEquals(1, hooks.exhaustedCount)
        assertEquals(false, timedOut.record?.succeeded)
    }
}
