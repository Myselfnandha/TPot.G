package com.tgpowersuite.app.tv.player

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPerfRecorderTest {

    @Test
    fun keepsNetworkTtfbDecoderInitAndFirstRenderedFrameSeparate() {
        val rec = PlaybackPerfRecorder(sessionId = "s-1", playStartedAtMs = 1_000L)
        assertTrue(rec.recordNetworkTtfb("s-1", 1L, 1_180L))
        assertTrue(rec.recordDecoderInitialized("s-1", 1L, initDurationMs = 95L, atMs = 1_275L))
        assertTrue(rec.recordFirstRenderedFrame("s-1", 1L, renderedAtMs = 1_420L))

        assertEquals(180L, rec.networkTtfbMs)
        assertEquals(95L, rec.decoderInitMs)
        assertEquals(420L, rec.firstRenderedFrameMs)
    }

    @Test
    fun staleGenerationsAndWrongSessionCannotContaminateCurrentMetrics() {
        val rec = PlaybackPerfRecorder(sessionId = "sess-A", playStartedAtMs = 1_000L, initialGenerationId = 2L)

        // Wrong session rejected
        assertFalse(rec.recordDroppedFrames("sess-B", 2L, 50))
        // Stale generation rejected
        assertFalse(rec.recordFirstRenderedFrame("sess-A", 1L, 9_999L))
        assertFalse(rec.recordRebufferStart("sess-A", 1L, 2_000L))
        assertFalse(rec.recordAudioUnderrun("sess-A", 1L))
        assertFalse(rec.recordDecoderStall("sess-A", 1L))
        assertNull(rec.recordSeekRequested("sess-A", 1L, 2_000L))

        assertEquals(0L, rec.droppedVideoFrames)
        assertNull(rec.firstRenderedFrameMs)
        assertEquals(0L, rec.rebufferCount)
        assertEquals(0L, rec.audioUnderrunCount)
        assertEquals(0L, rec.decoderStallCount)
        assertEquals(6L, rec.rejectedStaleEvents)

        // Current generation accepted
        assertTrue(rec.recordDroppedFrames("sess-A", 2L, 3))
        assertEquals(3L, rec.droppedVideoFrames)
    }

    @Test
    fun correlatesSeekLifecycleCancellationRebufferAndExportsPhase10Json() {
        val rec = PlaybackPerfRecorder(sessionId = "sess-json", playStartedAtMs = 1_000L)
        val t1 = rec.recordSeekRequested("sess-json", newGenerationId = 2L, requestedAtMs = 2_000L)
        assertNotNull(t1)
        assertEquals(1L, t1!!.seekSequence)

        // Superseded by seek 2 -> records cancellation latency (40ms) for seek 1.
        val t2 = rec.recordSeekRequested("sess-json", newGenerationId = 3L, requestedAtMs = 2_040L)
        assertNotNull(t2)
        assertEquals(2L, t2!!.seekSequence)

        assertTrue(rec.recordNetworkTtfb("sess-json", 3L, 2_120L))
        assertTrue(rec.recordDecoderInitialized("sess-json", 3L, 50L, 2_170L))
        assertTrue(rec.recordFirstRenderedFrame("sess-json", 3L, 2_290L))

        assertTrue(rec.recordRebufferStart("sess-json", 3L, 5_000L))
        assertTrue(rec.recordRebufferEnd("sess-json", 3L, 5_450L))
        assertTrue(rec.recordAudioUnderrun("sess-json", 3L))
        assertTrue(rec.recordDecoderStall("sess-json", 3L))
        assertTrue(rec.recordDroppedFrames("sess-json", 3L, 4))

        val json = JSONObject(rec.exportPhase10Json("unit_test_host"))
        assertEquals("PHASE_11_ANDROID_RUNTIME_INSTRUMENTATION", json.getString("phase"))
        assertEquals("sess-json", json.getString("session_id"))
        assertEquals(3L, json.getLong("generation_id"))
        assertEquals(2L, json.getLong("seek_sequence"))

        val metrics = json.getJSONArray("metrics")
        assertTrue(metrics.length() >= 10)
        val byName = (0 until metrics.length()).associate { i ->
            val obj = metrics.getJSONObject(i)
            obj.getString("name") to obj
        }
        assertEquals(250.0, byName["seek_to_rendered_ms"]!!.getDouble("p50_ms"), 0.01)
        assertEquals(40.0, byName["seek_cancellation_latency_ms"]!!.getDouble("p50_ms"), 0.01)
        assertEquals(450L, byName["rebuffer_duration_ms"]!!.getLong("value"))
        assertEquals(1L, byName["rebuffer_count"]!!.getLong("value"))
        assertEquals(4L, byName["dropped_video_frames"]!!.getLong("value"))
        assertEquals(1L, byName["audio_underrun_count"]!!.getLong("value"))
        assertEquals(1L, byName["decoder_stall_count"]!!.getLong("value"))
    }
}
