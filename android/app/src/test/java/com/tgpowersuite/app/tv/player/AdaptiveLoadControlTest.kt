package com.tgpowersuite.app.tv.player

import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveLoadControlTest {

    private fun makeResponse(
        sessionId: String = "s-1",
        generation: Long = 1L,
        sequence: Long = 1L,
        accepted: Boolean = true,
        confidence: String = "HIGH",
        startupMs: Long = 1_500L,
        rebufferMs: Long = 4_000L,
        normalMs: Long = 18_000L,
        maxMs: Long = 45_000L,
    ) = PlaybackPolicyResponse(
        accepted = accepted,
        playbackSessionId = sessionId,
        playbackGeneration = generation,
        sequenceNumber = sequence,
        adaptiveSchedulerEnabled = true,
        schedulerApplied = true,
        networkCondition = "EXCELLENT",
        recommendation = AdaptivePolicyRecommendationDto(
            effectiveMode = "NORMAL",
            startupBufferTargetMs = startupMs,
            rebufferRecoveryTargetMs = rebufferMs,
            normalBufferTargetMs = normalMs,
            maxBufferTargetMs = maxMs,
            prefetchPageDepth = 4,
            recommendedConcurrency = 3,
            requestTimeoutSecs = 10L,
            recoveryMode = "NONE",
            criticalPriority = 1,
            confidence = confidence,
            confidenceScore = 0.9,
        ),
    )

    private fun makeParams(
        bufferedDurationUs: Long,
        rebuffering: Boolean = false,
        playbackSpeed: Float = 1.0f,
    ) = LoadControl.Parameters(
        PlayerId.UNSET,
        Timeline.EMPTY,
        MediaSource.MediaPeriodId(Any()),
        0L,
        bufferedDurationUs,
        playbackSpeed,
        true,
        rebuffering,
        androidx.media3.common.C.TIME_UNSET,
    )

    @Test
    fun validateRejectsInvalidStaleAndLowConfidencePolicies() {
        assertNull(AdaptivePolicySnapshot.validate(makeResponse(accepted = false), "s-1", 1L, 0L, 1_000L))
        assertNull(AdaptivePolicySnapshot.validate(makeResponse(sessionId = "other"), "s-1", 1L, 0L, 1_000L))
        assertNull(AdaptivePolicySnapshot.validate(makeResponse(generation = 1L), "s-1", 2L, 0L, 1_000L))
        assertNull(AdaptivePolicySnapshot.validate(makeResponse(generation = 2L, sequence = 3L), "s-1", 2L, 3L, 1_000L))
        assertNull(AdaptivePolicySnapshot.validate(makeResponse(confidence = "LOW"), "s-1", 1L, 0L, 1_000L))
        assertNull(AdaptivePolicySnapshot.validate(makeResponse(startupMs = -1L), "s-1", 1L, 0L, 1_000L))
        assertNull(AdaptivePolicySnapshot.validate(makeResponse(normalMs = 50_000L, maxMs = 40_000L), "s-1", 1L, 0L, 1_000L))

        val valid = AdaptivePolicySnapshot.validate(makeResponse(), "s-1", 1L, 0L, 1_000L)
        assertNotNull(valid)
        assertEquals(1_500L, valid!!.startupBufferTargetMs)
        assertEquals(4_000L, valid.rebufferRecoveryTargetMs)
        assertEquals(18_000L, valid.normalBufferTargetMs)
        assertEquals(45_000L, valid.maxBufferTargetMs)
    }

    @Test
    fun disabledOrStalePolicyFallsBackToBaselineDelegate() {
        var nowMs = 1_000L
        val base = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 60_000, 2_500, 6_000)
            .build()
        val ctrl = AdaptiveLoadControl(
            delegate = base,
            clockMs = { nowMs },
            initialAdaptiveEnabled = false,
        )
        ctrl.onPrepared(PlayerId.UNSET)
        val snap = AdaptivePolicySnapshot.validate(makeResponse(startupMs = 1_000L), "s-1", 1L, 0L, nowMs)!!
        ctrl.updatePolicy(snap)

        // Disabled -> uses baseline 2500ms, so 1500ms is NOT enough to start.
        assertFalse(ctrl.shouldStartPlayback(makeParams(1_500_000L)))

        // Enabled and fresh -> uses policy 1000ms, so 1500ms IS enough.
        ctrl.adaptiveEnabled = true
        assertTrue(ctrl.shouldStartPlayback(makeParams(1_500_000L)))

        // Stale (> 30s old) -> falls back to baseline 2500ms.
        nowMs = 40_000L
        assertFalse(ctrl.shouldStartPlayback(makeParams(1_500_000L)))
    }

    @Test
    fun dynamicStartupRebufferSpeedAndContinueLoadingThresholds() {
        val nowMs = 5_000L
        val base = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 60_000, 2_500, 6_000)
            .build()
        val ctrl = AdaptiveLoadControl(
            delegate = base,
            clockMs = { nowMs },
            initialAdaptiveEnabled = true,
        )
        val snap = AdaptivePolicySnapshot.validate(
            makeResponse(startupMs = 1_500L, rebufferMs = 4_000L, normalMs = 15_000L, maxMs = 40_000L),
            "s-1",
            1L,
            0L,
            nowMs,
        )!!
        ctrl.updatePolicy(snap)

        // Startup threshold (1500ms) vs rebuffer threshold (4000ms).
        assertTrue(ctrl.shouldStartPlayback(makeParams(2_000_000L, rebuffering = false)))
        assertFalse(ctrl.shouldStartPlayback(makeParams(2_000_000L, rebuffering = true)))
        assertTrue(ctrl.shouldStartPlayback(makeParams(4_500_000L, rebuffering = true)))

        // At 2.0x speed, startup requires 3000ms.
        assertFalse(ctrl.shouldStartPlayback(makeParams(2_000_000L, rebuffering = false, playbackSpeed = 2.0f)))
        assertTrue(ctrl.shouldStartPlayback(makeParams(3_200_000L, rebuffering = false, playbackSpeed = 2.0f)))

        // shouldContinueLoading loads below normal (15s) and stops above max (40s).
        assertTrue(ctrl.shouldContinueLoading(makeParams(10_000_000L)))
        assertFalse(ctrl.shouldContinueLoading(makeParams(45_000_000L)))

        // Allocator ownership preserved on release reset.
        ctrl.onReleased(PlayerId.UNSET)
        assertEquals(AdaptivePolicySnapshot.BASELINE, ctrl.currentPolicy())
    }
}
