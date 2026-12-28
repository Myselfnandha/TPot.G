package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackCoordinatorTest {

    @Test
    fun calculateBufferAheadHandlesValidUnsetAndInvertedValues() {
        assertEquals(5_000L, PlaybackCoordinator.calculateBufferAheadMs(10_000L, 15_000L, 60_000L))
        assertEquals(0L, PlaybackCoordinator.calculateBufferAheadMs(15_000L, 10_000L, 60_000L))
        assertEquals(0L, PlaybackCoordinator.calculateBufferAheadMs(PlaybackCoordinator.TIME_UNSET, 10_000L))
        assertEquals(0L, PlaybackCoordinator.calculateBufferAheadMs(10_000L, PlaybackCoordinator.TIME_UNSET))
        assertEquals(0L, PlaybackCoordinator.calculateBufferAheadMs(-100L, 5_000L))
        // Clamped to duration when buffered exceeds reported duration
        assertEquals(2_000L, PlaybackCoordinator.calculateBufferAheadMs(18_000L, 25_000L, 20_000L))
    }

    @Test
    fun distinguishesStartupRebufferSeekPauseAndResume() {
        val coord = PlaybackCoordinator(sessionId = "s-1", clockMs = { 100L })

        // Initial buffering before playback starts is NOT counted as a rebuffer.
        val s1 = coord.buildSnapshot(0L, 1_000L, playWhenReady = true, isPlaying = false, isLoading = true, isBuffering = true)
        assertEquals(PlaybackPolicyMode.INITIAL_STARTUP, s1.playbackState)
        assertEquals(0, s1.rebufferCount)

        // First rendered frame transitions into active playback.
        coord.recordFirstRenderedFrame(250L)
        assertEquals(250L, coord.firstRenderedFrameElapsedMs)

        // Mid-playback buffering IS counted as a rebuffer.
        val s2 = coord.buildSnapshot(5_000L, 5_500L, playWhenReady = true, isPlaying = false, isLoading = true, isBuffering = true)
        assertEquals(PlaybackPolicyMode.LOW_BUFFER, s2.playbackState)
        assertEquals(1, s2.rebufferCount)

        // Seek increments generation and is NOT counted as a rebuffer.
        val prevGen = coord.generation
        val newGen = coord.recordSeekCommitted()
        assertEquals(prevGen + 1L, newGen)
        val s3 = coord.buildSnapshot(30_000L, 30_000L, playWhenReady = true, isPlaying = false, isLoading = true, isBuffering = true)
        assertEquals(PlaybackPolicyMode.SEEKING, s3.playbackState)
        assertEquals(1, s3.rebufferCount)
        coord.recordSeekCompleted()

        // Pause is NOT counted as a rebuffer.
        val s4 = coord.buildSnapshot(30_000L, 35_000L, playWhenReady = false, isPlaying = false, isLoading = true, isBuffering = true)
        assertEquals(PlaybackPolicyMode.PAUSED, s4.playbackState)
        assertEquals(1, s4.rebufferCount)

        // Resume increments generation and classifies as RESUMING.
        coord.recordResumeStarted()
        assertEquals(newGen + 1L, coord.generation)
        val s5 = coord.buildSnapshot(30_000L, 35_000L, playWhenReady = true, isPlaying = false, isLoading = true, isBuffering = true)
        assertEquals(PlaybackPolicyMode.RESUMING, s5.playbackState)
        assertEquals(1, s5.rebufferCount)

        // Sequence numbers strictly increase.
        assertTrue(s1.sequenceNumber < s2.sequenceNumber)
        assertTrue(s2.sequenceNumber < s3.sequenceNumber)
        assertTrue(s3.sequenceNumber < s4.sequenceNumber)
        assertTrue(s4.sequenceNumber < s5.sequenceNumber)
    }

    @Test
    fun coalescesPeriodicUpdatesAndStopsWhilePaused() {
        val coord = PlaybackCoordinator(sessionId = "s-coal", sampleIntervalMs = 750L)
        assertTrue(coord.shouldSendSnapshot(nowMs = 1_000L))
        assertFalse(coord.shouldSendSnapshot(nowMs = 1_200L))
        assertFalse(coord.shouldSendSnapshot(nowMs = 1_749L))
        assertTrue(coord.shouldSendSnapshot(nowMs = 1_750L))
        assertFalse(coord.shouldSendSnapshot(nowMs = 3_000L, stateChanged = false, isPaused = true))
        assertTrue(coord.shouldSendSnapshot(nowMs = 3_000L, stateChanged = true, isPaused = true))
    }

    @Test
    fun tracksDroppedFramesDecoderAndAudioUnderrunsWithSessionIsolation() {
        val a = PlaybackCoordinator(sessionId = "session-A")
        val b = PlaybackCoordinator(sessionId = "session-B")
        assertNotEquals(a.sessionId, b.sessionId)
        assertFalse(a.adaptiveEnabled)

        a.recordDecoderInitialized("c2.android.hevc.decoder")
        a.recordDroppedFrames(12)
        a.recordAudioUnderrun()
        a.recordDecoderStall()
        a.recordSeekCommitted()

        assertEquals("c2.android.hevc.decoder", a.lastDecoderName)
        assertEquals(12, a.droppedFrames)
        assertEquals(1, a.audioUnderrunCount)
        assertEquals(1, a.decoderStallCount)
        assertEquals(2L, a.generation)

        // Session B remains completely unaffected.
        assertEquals(null, b.lastDecoderName)
        assertEquals(0, b.droppedFrames)
        assertEquals(0, b.audioUnderrunCount)
        assertEquals(0, b.decoderStallCount)
        assertEquals(1L, b.generation)
    }
}
