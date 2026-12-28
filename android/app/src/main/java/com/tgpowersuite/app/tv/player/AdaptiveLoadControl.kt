package com.tgpowersuite.app.tv.player

import androidx.annotation.OptIn
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.util.concurrent.atomic.AtomicReference

/**
 * Immutable validated policy snapshot consumed by [AdaptiveLoadControl].
 * Zero allocations or blocking calls are needed when `LoadControl` callbacks
 * read this via [AtomicReference].
 */
data class AdaptivePolicySnapshot(
    val sessionId: String,
    val generation: Long,
    val sequenceNumber: Long,
    val startupBufferTargetMs: Long,
    val rebufferRecoveryTargetMs: Long,
    val normalBufferTargetMs: Long,
    val maxBufferTargetMs: Long,
    val confidence: String,
    val appliedAtMs: Long,
) {
    fun isStale(nowMs: Long, maxAgeMs: Long = DEFAULT_MAX_POLICY_AGE_MS): Boolean =
        nowMs - appliedAtMs > maxAgeMs

    companion object {
        const val DEFAULT_MAX_POLICY_AGE_MS: Long = 30_000L
        const val BASELINE_MIN_BUFFER_MS: Long = 20_000L
        const val BASELINE_MAX_BUFFER_MS: Long = 60_000L
        const val BASELINE_STARTUP_BUFFER_MS: Long = 2_500L
        const val BASELINE_REBUFFER_BUFFER_MS: Long = 6_000L
        const val DEFAULT_MAX_ALLOCATOR_BYTES: Int = 48 * 1024 * 1024

        val BASELINE = AdaptivePolicySnapshot(
            sessionId = "",
            generation = 0L,
            sequenceNumber = 0L,
            startupBufferTargetMs = BASELINE_STARTUP_BUFFER_MS,
            rebufferRecoveryTargetMs = BASELINE_REBUFFER_BUFFER_MS,
            normalBufferTargetMs = BASELINE_MIN_BUFFER_MS,
            maxBufferTargetMs = BASELINE_MAX_BUFFER_MS,
            confidence = "BASELINE",
            appliedAtMs = 0L,
        )

        /**
         * Strictly validates a Rust [PlaybackPolicyResponse] before allowing
         * its buffer thresholds to reach Media3. Returns `null` if invalid,
         * stale, mismatched, or low-confidence.
         */
        fun validate(
            response: PlaybackPolicyResponse,
            expectedSessionId: String,
            currentGeneration: Long,
            currentSequence: Long,
            nowMs: Long,
        ): AdaptivePolicySnapshot? {
            if (!response.accepted) return null
            if (response.playbackSessionId != expectedSessionId) return null
            if (response.playbackGeneration < currentGeneration) return null
            if (response.playbackGeneration == currentGeneration &&
                currentSequence > 0L &&
                response.sequenceNumber <= currentSequence
            ) {
                return null
            }
            val rec = response.recommendation ?: return null
            if (rec.confidence.equals("LOW", ignoreCase = true)) return null

            if (rec.startupBufferTargetMs <= 0L ||
                rec.rebufferRecoveryTargetMs <= 0L ||
                rec.normalBufferTargetMs <= 0L ||
                rec.maxBufferTargetMs <= 0L
            ) {
                return null
            }
            if (rec.maxBufferTargetMs < rec.normalBufferTargetMs ||
                rec.maxBufferTargetMs < rec.rebufferRecoveryTargetMs ||
                rec.maxBufferTargetMs < rec.startupBufferTargetMs
            ) {
                return null
            }

            val startup = rec.startupBufferTargetMs.coerceIn(500L, 15_000L)
            val rebuffer = rec.rebufferRecoveryTargetMs.coerceIn(1_000L, 30_000L)
            val normal = rec.normalBufferTargetMs.coerceIn(5_000L, 90_000L)
            val max = rec.maxBufferTargetMs.coerceIn(10_000L, 120_000L)
                .coerceAtLeast(maxOf(startup, rebuffer, normal))

            return AdaptivePolicySnapshot(
                sessionId = response.playbackSessionId,
                generation = response.playbackGeneration,
                sequenceNumber = response.sequenceNumber,
                startupBufferTargetMs = startup,
                rebufferRecoveryTargetMs = rebuffer,
                normalBufferTargetMs = normal,
                maxBufferTargetMs = max,
                confidence = rec.confidence,
                appliedAtMs = nowMs,
            )
        }
    }
}

/**
 * Phase 6.6 — Delegation-based Media3 1.5.1 [LoadControl] that consumes
 * validated [AdaptivePolicySnapshot] updates via [AtomicReference].
 *
 * - Owns NO separate allocator; delegates lifecycle, allocator, track
 *   selection, and back-buffer behavior to [delegate].
 * - Keeps [adaptiveEnabled] = `false` by default (baseline static behavior).
 * - Automatically falls back to [delegate] when disabled, uninitialized, or stale.
 * - Never performs network I/O or blocking operations inside callbacks.
 */
@OptIn(UnstableApi::class)
class AdaptiveLoadControl(
    private val delegate: DefaultLoadControl,
    private val maxAllocatorBytes: Int = AdaptivePolicySnapshot.DEFAULT_MAX_ALLOCATOR_BYTES,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    initialAdaptiveEnabled: Boolean = false,
) : LoadControl {

    private val policyRef = AtomicReference(AdaptivePolicySnapshot.BASELINE)

    @Volatile
    var adaptiveEnabled: Boolean = initialAdaptiveEnabled

    fun currentPolicy(): AdaptivePolicySnapshot = policyRef.get()

    fun updatePolicy(snapshot: AdaptivePolicySnapshot) {
        policyRef.set(snapshot)
    }

    fun resetToBaseline() {
        policyRef.set(AdaptivePolicySnapshot.BASELINE)
    }

    private fun activePolicyOrNull(nowMs: Long = clockMs()): AdaptivePolicySnapshot? {
        if (!adaptiveEnabled) return null
        val snap = policyRef.get()
        if (snap === AdaptivePolicySnapshot.BASELINE || snap.isStale(nowMs)) return null
        return snap
    }

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection>,
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) {
        resetToBaseline()
        delegate.onReleased(playerId)
    }

    override fun getAllocator(): Allocator = delegate.allocator

    override fun getBackBufferDurationUs(playerId: PlayerId): Long =
        delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinuePreloading(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = delegate.shouldContinuePreloading(timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val snap = activePolicyOrNull() ?: return delegate.shouldContinueLoading(parameters)
        if (delegate.allocator.totalBytesAllocated >= maxAllocatorBytes) {
            return false
        }
        val speed = parameters.playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f
        val normalUs = (snap.normalBufferTargetMs * 1_000L * speed).toLong()
        val maxUs = (snap.maxBufferTargetMs * 1_000L * speed).toLong()
        return when {
            parameters.bufferedDurationUs < normalUs -> true
            parameters.bufferedDurationUs > maxUs -> false
            else -> delegate.shouldContinueLoading(parameters)
        }
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        val snap = activePolicyOrNull() ?: return delegate.shouldStartPlayback(parameters)
        val targetMs = if (parameters.rebuffering) {
            snap.rebufferRecoveryTargetMs
        } else {
            snap.startupBufferTargetMs
        }
        val speed = parameters.playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f
        val requiredUs = (targetMs * 1_000L * speed).toLong()
        return parameters.bufferedDurationUs >= requiredUs
    }
}
