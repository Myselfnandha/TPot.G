package com.tgpowersuite.app.service

import com.tgpowersuite.app.data.WatchlistRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PhoneSafetyHelpersTest {

    @Test
    fun selectTargetChatsWithBudgetDeduplicatesAcrossRulesAndCapsBudget() {
        val rules = listOf(
            WatchlistRule(id = 1L, chatId = -1001L, chatTitle = "Alpha", pattern = "*", enabled = true, lastSeenMsgId = 0L, createdAt = 0L),
            WatchlistRule(id = 2L, chatId = -1001L, chatTitle = "Alpha Dup", pattern = "4k", enabled = true, lastSeenMsgId = 0L, createdAt = 0L),
            WatchlistRule(id = 3L, chatId = 0L, chatTitle = "All", pattern = "movie", enabled = true, lastSeenMsgId = 0L, createdAt = 0L),
        )
        val wildcardDialogs = listOf(
            -1001L to "Alpha",
            -1002L to "Beta",
            -1003L to "Gamma",
            -1004L to "Delta",
        )

        val selected = SnifferWatchlistWorker.selectTargetChatsWithBudget(
            rules = rules,
            wildcardDialogs = wildcardDialogs,
            maxChats = 3,
        )
        assertEquals(
            listOf(-1001L to "Alpha", -1002L to "Beta", -1003L to "Gamma"),
            selected,
        )
    }

    @Test
    fun nextChatPollDelayMsStaysWithinJitterBounds() {
        val rng = Random(42)
        repeat(50) {
            val delayMs = SnifferWatchlistWorker.nextChatPollDelayMs(rng)
            assertTrue(
                "delay $delayMs out of range",
                delayMs in SnifferWatchlistWorker.MIN_CHAT_POLL_DELAY_MS..SnifferWatchlistWorker.MAX_CHAT_POLL_DELAY_MS,
            )
        }
    }

    @Test
    fun transferDedupKeysAreDeterministic() {
        assertEquals("download:100:200", StreamingForegroundService.downloadJobKey(100L, 200L))
        assertEquals("upload:100:content://media/1", StreamingForegroundService.uploadJobKey(100L, "content://media/1"))
    }

    @Test
    fun uploadPollDelayBacksOffAndCapsAtMax() {
        assertEquals(500L, StreamingForegroundService.nextUploadPollDelayMs(0))
        assertEquals(500L, StreamingForegroundService.nextUploadPollDelayMs(2))
        assertEquals(750L, StreamingForegroundService.nextUploadPollDelayMs(3))
        assertEquals(2_000L, StreamingForegroundService.nextUploadPollDelayMs(20))
    }

    @Test
    fun uploadTimeoutDetectsStallAndMaxDuration() {
        assertFalse(StreamingForegroundService.isUploadTimedOut(0L, 0L, 60_000L))
        assertTrue(
            StreamingForegroundService.isUploadTimedOut(
                startedAtMs = 0L,
                lastProgressAtMs = 0L,
                nowMs = StreamingForegroundService.UPLOAD_STALL_TIMEOUT_MS,
            )
        )
        assertTrue(
            StreamingForegroundService.isUploadTimedOut(
                startedAtMs = 0L,
                lastProgressAtMs = StreamingForegroundService.UPLOAD_MAX_DURATION_MS - 1_000L,
                nowMs = StreamingForegroundService.UPLOAD_MAX_DURATION_MS,
            )
        )
    }
}
