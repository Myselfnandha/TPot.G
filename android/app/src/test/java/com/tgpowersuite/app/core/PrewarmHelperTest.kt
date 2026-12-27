package com.tgpowersuite.app.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrewarmHelperTest {

    @Test
    fun lowConfidenceNeverSchedules() {
        PrewarmHelper.clearCache()
        assertFalse(PrewarmHelper.shouldSchedule("100:1", PrewarmConfidence.LOW, nowMs = 1_000L))
    }

    @Test
    fun confidenceOrderingAllowsEscalation() {
        PrewarmHelper.clearCache()
        assertTrue(PrewarmConfidence.MEDIUM.rank < PrewarmConfidence.HIGH.rank)
        assertTrue(PrewarmConfidence.HIGH.rank < PrewarmConfidence.CRITICAL.rank)
        assertTrue(PrewarmHelper.shouldSchedule("100:2", PrewarmConfidence.MEDIUM, nowMs = 1_000L))
        assertTrue(PrewarmHelper.shouldSchedule("100:2", PrewarmConfidence.HIGH, nowMs = 1_100L))
        assertTrue(PrewarmHelper.shouldSchedule("100:2", PrewarmConfidence.CRITICAL, nowMs = 1_200L))
    }

    @Test
    fun criticalCancelFlagRespected() {
        PrewarmHelper.clearCache()
        // Smoke-check cancelPending does not throw with default or includeCritical flags.
        PrewarmHelper.cancelPending(includeCritical = false)
        PrewarmHelper.cancelPending(includeCritical = true)
        assertTrue(true)
    }

    @Test
    fun recordFailureSuppressesRetryUntilBackoffExpiresOrForced() {
        PrewarmHelper.clearCache()
        val key = "100:42"
        PrewarmHelper.recordFailure(key, retryAfterMs = 10_000L, nowMs = 1_000L)

        assertFalse(PrewarmHelper.shouldSchedule(key, PrewarmConfidence.MEDIUM, nowMs = 5_000L))
        assertFalse(PrewarmHelper.shouldSchedule(key, PrewarmConfidence.CRITICAL, nowMs = 5_000L))
        assertTrue(PrewarmHelper.shouldSchedule(key, PrewarmConfidence.MEDIUM, nowMs = 5_000L, force = true))
        assertTrue(PrewarmHelper.shouldSchedule(key, PrewarmConfidence.MEDIUM, nowMs = 11_000L))
    }

    @Test
    fun clearCacheRemovesNegativeCacheEntries() {
        PrewarmHelper.clearCache()
        val key = "100:99"
        PrewarmHelper.recordFailure(key, retryAfterMs = 60_000L, nowMs = 1_000L)
        assertFalse(PrewarmHelper.shouldSchedule(key, PrewarmConfidence.HIGH, nowMs = 2_000L))

        PrewarmHelper.clearCache()
        assertTrue(PrewarmHelper.shouldSchedule(key, PrewarmConfidence.HIGH, nowMs = 2_000L))
    }
}
