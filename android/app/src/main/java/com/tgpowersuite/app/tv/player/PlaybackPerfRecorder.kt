package com.tgpowersuite.app.tv.player

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Bounded rolling sample window for percentile calculation (never derived from EWMA).
 */
class BoundedLatencyWindow(private val capacity: Int = DEFAULT_CAPACITY) {
    private val samples = ArrayDeque<Double>(capacity.coerceAtLeast(1))

    fun add(ms: Double) {
        if (!ms.isFinite() || ms < 0.0) return
        while (samples.size >= capacity) {
            samples.removeFirst()
        }
        samples.addLast(ms)
    }

    fun size(): Int = samples.size

    fun percentile(p: Double): Double? {
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        val frac = p.coerceIn(0.0, 100.0) / 100.0
        val idx = frac * (sorted.size - 1)
        val lo = floor(idx).toInt()
        val hi = ceil(idx).toInt()
        return if (lo == hi) sorted[lo] else sorted[lo] + (idx - lo) * (sorted[hi] - sorted[lo])
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 128
    }
}

/**
 * Per-seek lifecycle timestamps correlated by `sessionId`, `generationId`, and `seekSequence`.
 */
data class SeekTimingTrace(
    val sessionId: String,
    val generationId: Long,
    val seekSequence: Long,
    val requestedAtMs: Long,
    val cancelledAtMs: Long? = null,
    val firstDataAtMs: Long? = null,
    val decoderReadyAtMs: Long? = null,
    val renderedTargetAtMs: Long? = null,
) {
    val seekToRenderedMs: Long?
        get() = renderedTargetAtMs?.let { (it - requestedAtMs).coerceAtLeast(0L) }

    val cancellationLatencyMs: Long?
        get() = cancelledAtMs?.let { (it - requestedAtMs).coerceAtLeast(0L) }
}

/**
 * Phase 11 — Android Runtime Performance Instrumentation.
 *
 * - Keeps network TTFB strictly separate from decoder init and first rendered frame (TTFF).
 * - Correlates every measurement with `sessionId`, `generationId`, and `seekSequence`.
 * - Rejects stale-generation events so obsolete seeks/requests never contaminate current metrics.
 * - Exports JSON matching the Phase 10 measurement harness schema (`phase`, `environment`, `metrics`).
 * - Pure Kotlin with bounded memory; never tunes buffers or enables adaptive features.
 */
class PlaybackPerfRecorder(
    val sessionId: String,
    private val playStartedAtMs: Long,
    initialGenerationId: Long = 1L,
    private val windowCapacity: Int = BoundedLatencyWindow.DEFAULT_CAPACITY,
) {
    @Volatile
    var currentGenerationId: Long = initialGenerationId
        private set

    @Volatile
    var currentSeekSequence: Long = 0L
        private set

    @Volatile
    var networkTtfbMs: Long? = null
        private set

    @Volatile
    var decoderInitMs: Long? = null
        private set

    @Volatile
    var firstRenderedFrameMs: Long? = null
        private set

    @Volatile
    var droppedVideoFrames: Long = 0L
        private set

    @Volatile
    var decoderStallCount: Long = 0L
        private set

    @Volatile
    var audioUnderrunCount: Long = 0L
        private set

    @Volatile
    var rebufferCount: Long = 0L
        private set

    @Volatile
    var totalRebufferDurationMs: Long = 0L
        private set

    @Volatile
    var rejectedStaleEvents: Long = 0L
        private set

    private var activeRebufferStartMs: Long? = null
    private var activeSeek: SeekTimingTrace? = null
    private val seekRenderedWindow = BoundedLatencyWindow(windowCapacity)
    private val seekCancelWindow = BoundedLatencyWindow(windowCapacity)
    private val rebufferDurationWindow = BoundedLatencyWindow(windowCapacity)

    private fun isStale(eventSessionId: String, eventGenerationId: Long): Boolean {
        if (eventSessionId != sessionId || eventGenerationId < currentGenerationId) {
            rejectedStaleEvents += 1L
            return true
        }
        if (eventGenerationId > currentGenerationId) {
            currentGenerationId = eventGenerationId
        }
        return false
    }

    fun recordNetworkTtfb(
        eventSessionId: String,
        eventGenerationId: Long,
        firstByteAtMs: Long,
    ): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        if (networkTtfbMs == null) {
            networkTtfbMs = (firstByteAtMs - playStartedAtMs).coerceAtLeast(0L)
        }
        activeSeek?.let { seek ->
            if (seek.generationId == eventGenerationId && seek.firstDataAtMs == null) {
                activeSeek = seek.copy(firstDataAtMs = firstByteAtMs)
            }
        }
        return true
    }

    fun recordDecoderInitialized(
        eventSessionId: String,
        eventGenerationId: Long,
        initDurationMs: Long,
        atMs: Long,
    ): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        if (decoderInitMs == null && initDurationMs >= 0L) {
            decoderInitMs = initDurationMs
        }
        activeSeek?.let { seek ->
            if (seek.generationId == eventGenerationId && seek.decoderReadyAtMs == null) {
                activeSeek = seek.copy(decoderReadyAtMs = atMs)
            }
        }
        return true
    }

    fun recordFirstRenderedFrame(
        eventSessionId: String,
        eventGenerationId: Long,
        renderedAtMs: Long,
    ): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        if (firstRenderedFrameMs == null) {
            firstRenderedFrameMs = (renderedAtMs - playStartedAtMs).coerceAtLeast(0L)
        }
        activeSeek?.let { seek ->
            if (seek.generationId == eventGenerationId && seek.renderedTargetAtMs == null) {
                val completed = seek.copy(renderedTargetAtMs = renderedAtMs)
                completed.seekToRenderedMs?.let { seekRenderedWindow.add(it.toDouble()) }
                activeSeek = null
            }
        }
        return true
    }

    fun recordSeekRequested(
        eventSessionId: String,
        newGenerationId: Long,
        requestedAtMs: Long,
    ): SeekTimingTrace? {
        if (eventSessionId != sessionId || newGenerationId < currentGenerationId) {
            rejectedStaleEvents += 1L
            return null
        }
        // Record cancellation latency on the superseded seek if still active.
        activeSeek?.let { prev ->
            if (prev.renderedTargetAtMs == null) {
                val cancelMs = (requestedAtMs - prev.requestedAtMs).coerceAtLeast(0L)
                seekCancelWindow.add(cancelMs.toDouble())
            }
        }
        currentGenerationId = newGenerationId
        currentSeekSequence += 1L
        val trace = SeekTimingTrace(
            sessionId = sessionId,
            generationId = newGenerationId,
            seekSequence = currentSeekSequence,
            requestedAtMs = requestedAtMs,
        )
        activeSeek = trace
        return trace
    }

    fun recordSeekCancelled(
        eventSessionId: String,
        eventGenerationId: Long,
        cancelledAtMs: Long,
    ): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        val seek = activeSeek ?: return false
        if (seek.generationId != eventGenerationId) {
            rejectedStaleEvents += 1L
            return false
        }
        val latency = (cancelledAtMs - seek.requestedAtMs).coerceAtLeast(0L)
        seekCancelWindow.add(latency.toDouble())
        activeSeek = seek.copy(cancelledAtMs = cancelledAtMs)
        return true
    }

    fun recordRebufferStart(
        eventSessionId: String,
        eventGenerationId: Long,
        startedAtMs: Long,
    ): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        if (activeRebufferStartMs == null) {
            activeRebufferStartMs = startedAtMs
            rebufferCount += 1L
        }
        return true
    }

    fun recordRebufferEnd(
        eventSessionId: String,
        eventGenerationId: Long,
        endedAtMs: Long,
    ): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        val start = activeRebufferStartMs ?: return false
        val duration = (endedAtMs - start).coerceAtLeast(0L)
        totalRebufferDurationMs += duration
        rebufferDurationWindow.add(duration.toDouble())
        activeRebufferStartMs = null
        return true
    }

    fun recordDroppedFrames(eventSessionId: String, eventGenerationId: Long, count: Int): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        if (count > 0) droppedVideoFrames += count.toLong()
        return true
    }

    fun recordDecoderStall(eventSessionId: String, eventGenerationId: Long): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        decoderStallCount += 1L
        return true
    }

    fun recordAudioUnderrun(eventSessionId: String, eventGenerationId: Long): Boolean {
        if (isStale(eventSessionId, eventGenerationId)) return false
        audioUnderrunCount += 1L
        return true
    }

    /**
     * Exports all collected runtime measurements in the Phase 10 JSON schema.
     */
    fun exportPhase10Json(environment: String = "android_runtime"): String {
        val metrics = JSONArray()
        fun addMetric(
            name: String,
            target: String,
            tier: String,
            status: String,
            window: BoundedLatencyWindow? = null,
            value: Long? = null,
        ) {
            val obj = JSONObject()
                .put("name", name)
                .put("target", target)
                .put("tier", tier)
                .put("status", status)
            if (window != null && window.size() > 0) {
                obj.put("p50_ms", round3(window.percentile(50.0) ?: 0.0))
                obj.put("p95_ms", round3(window.percentile(95.0) ?: 0.0))
                obj.put("p99_ms", round3(window.percentile(99.0) ?: 0.0))
            } else {
                obj.put("p50_ms", JSONObject.NULL)
                obj.put("p95_ms", JSONObject.NULL)
                obj.put("p99_ms", JSONObject.NULL)
            }
            if (value != null) obj.put("value", value) else obj.put("value", JSONObject.NULL)
            metrics.put(obj)
        }

        addMetric(
            "network_ttfb_ms",
            "separate from TTFF",
            "ANDROID_RUNTIME",
            if (networkTtfbMs != null) "MEASURED" else "NOT_VERIFIED",
            value = networkTtfbMs,
        )
        addMetric(
            "decoder_init_ms",
            "diagnostic",
            "ANDROID_RUNTIME",
            if (decoderInitMs != null) "MEASURED" else "NOT_VERIFIED",
            value = decoderInitMs,
        )
        addMetric(
            "first_rendered_frame_ttff_ms",
            "< 1500 ms normal / < 500 ms warm",
            "ANDROID_RUNTIME",
            if (firstRenderedFrameMs != null) "MEASURED" else "NOT_VERIFIED",
            value = firstRenderedFrameMs,
        )
        addMetric(
            "seek_to_rendered_ms",
            "< 300 ms warm / < 1500 ms remote",
            "ANDROID_RUNTIME",
            if (seekRenderedWindow.size() > 0) "MEASURED" else "NOT_VERIFIED",
            window = seekRenderedWindow,
        )
        addMetric(
            "seek_cancellation_latency_ms",
            "< 100 ms",
            "ANDROID_RUNTIME",
            if (seekCancelWindow.size() > 0) "MEASURED" else "NOT_VERIFIED",
            window = seekCancelWindow,
        )
        addMetric(
            "rebuffer_duration_ms",
            "0 avoidable",
            "ANDROID_RUNTIME",
            "MEASURED",
            window = rebufferDurationWindow,
            value = totalRebufferDurationMs,
        )
        addMetric("rebuffer_count", "0 avoidable", "ANDROID_RUNTIME", "MEASURED", value = rebufferCount)
        addMetric("dropped_video_frames", "minimize", "ANDROID_RUNTIME", "MEASURED", value = droppedVideoFrames)
        addMetric("decoder_stall_count", "0", "ANDROID_RUNTIME", "MEASURED", value = decoderStallCount)
        addMetric("audio_underrun_count", "0", "ANDROID_RUNTIME", "MEASURED", value = audioUnderrunCount)
        addMetric("rejected_stale_events", "diagnostic", "ANDROID_RUNTIME", "MEASURED", value = rejectedStaleEvents)

        return JSONObject()
            .put("phase", "PHASE_11_ANDROID_RUNTIME_INSTRUMENTATION")
            .put("environment", environment)
            .put("session_id", sessionId)
            .put("generation_id", currentGenerationId)
            .put("seek_sequence", currentSeekSequence)
            .put("metrics", metrics)
            .toString()
    }

    private fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0
}
