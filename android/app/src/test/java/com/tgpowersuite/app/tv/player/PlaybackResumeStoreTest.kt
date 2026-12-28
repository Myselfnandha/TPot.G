package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PlaybackResumeStoreTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory("tg_p13_$prefix").toFile()

    private fun state(
        mediaId: String = "100:42:5000000",
        committedMs: Long = 120_000L,
        renderedMs: Long = 119_500L,
        durationMs: Long = 600_000L,
        speed: Float = 1.25f,
        version: Long = 1L,
        generation: Long = 1L,
        updatedAtMs: Long = 10_000L,
        audio: StableTrackDescriptor? = StableTrackDescriptor(language = "eng", label = "English 5.1", mimeType = "audio/eac3", channelCount = 6),
        subtitle: StableTrackDescriptor? = StableTrackDescriptor(language = "tam", label = "Tamil", mimeType = "text/x-ssa"),
        subtitlesEnabled: Boolean = true,
    ) = PlaybackResumeState(
        chatId = 100L,
        messageId = 42L,
        mediaIdentity = mediaId,
        lastCommittedPositionMs = committedMs,
        lastRenderedPositionMs = renderedMs,
        durationMs = durationMs,
        playbackSpeed = speed,
        audioTrack = audio,
        subtitleTrack = subtitle,
        subtitlesEnabled = subtitlesEnabled,
        updatedAtMs = updatedAtMs,
        stateVersion = version,
        generationId = generation,
    )

    @Test
    fun atomicPersistSurvivesRestartAndCleansStaleTempFiles() {
        val dir = tempDir("restart")
        val staleTmp = File(dir, "resume_100_42_5000000.json.99.tmp")
        staleTmp.writeText("{corrupt partial")

        val store1 = PlaybackResumeStore(dir)
        assertFalse(staleTmp.exists())
        val saved = state()
        assertEquals(PersistResult.PERSISTED, store1.persist(saved, force = true))

        // Simulate force-stop / device reboot by constructing a fresh store instance.
        val store2 = PlaybackResumeStore(dir)
        val loaded = store2.get(saved.mediaIdentity)
        assertNotNull(loaded)
        assertEquals(120_000L, loaded!!.lastCommittedPositionMs)
        assertEquals(119_500L, loaded.lastRenderedPositionMs)
        assertEquals(1.25f, loaded.playbackSpeed, 0.001f)
        assertEquals("eng", loaded.audioTrack?.language)
        assertEquals(6, loaded.audioTrack?.channelCount)
        assertEquals("tam", loaded.subtitleTrack?.language)
        assertTrue(loaded.subtitlesEnabled)

        // Ensure no temporary file reference or auth credentials are persisted.
        val raw = File(dir, "resume_100_42_5000000.json").readText()
        assertFalse(raw.contains("file_reference"))
        assertFalse(raw.contains("X-Core-Token"))
        assertFalse(raw.contains("session_key"))
        dir.deleteRecursively()
    }

    @Test
    fun rejectsOutOfOrderVersionsAndOlderGenerations() {
        val dir = tempDir("ordering")
        val store = PlaybackResumeStore(dir)
        assertEquals(PersistResult.PERSISTED, store.persist(state(committedMs = 300_000L, version = 2L, generation = 3L), force = true))

        // Older generation cannot overwrite newer committed seek.
        assertEquals(
            PersistResult.REJECTED_STALE_GENERATION,
            store.persist(state(committedMs = 10_000L, version = 99L, generation = 2L), force = true),
        )
        // Same generation with older/equal version rejected.
        assertEquals(
            PersistResult.REJECTED_STALE_VERSION,
            store.persist(state(committedMs = 10_000L, version = 2L, generation = 3L), force = true),
        )
        assertEquals(
            PersistResult.REJECTED_STALE_VERSION,
            store.persist(state(committedMs = 10_000L, version = 1L, generation = 3L), force = true),
        )
        // Blank identity rejected.
        assertEquals(
            PersistResult.REJECTED_INVALID_IDENTITY,
            store.persist(state(mediaId = "   ", version = 3L, generation = 3L), force = true),
        )
        assertEquals(300_000L, store.get("100:42:5000000")!!.authoritativePositionMs)
        dir.deleteRecursively()
    }

    @Test
    fun coalescesPeriodicWritesButForcesSeekPauseAndRelease() {
        val dir = tempDir("coalesce")
        val store = PlaybackResumeStore(dir, minPeriodicWriteIntervalMs = 5_000L)
        assertEquals(PersistResult.PERSISTED, store.persist(state(version = 1L, updatedAtMs = 1_000L), force = false))
        assertEquals(PersistResult.COALESCED_SKIPPED, store.persist(state(version = 2L, updatedAtMs = 3_000L), force = false))
        assertEquals(PersistResult.PERSISTED, store.persist(state(version = 3L, updatedAtMs = 3_100L), force = true))
        assertEquals(PersistResult.PERSISTED, store.persist(state(version = 4L, updatedAtMs = 8_500L), force = false))
        dir.deleteRecursively()
    }

    @Test
    fun unavailableRemoteMetadataNeverResetsPositionToZeroAndCorruptFileRecovers() {
        val dir = tempDir("remote_corrupt")
        val store = PlaybackResumeStore(dir)
        store.persist(state(committedMs = 245_000L, renderedMs = 240_000L), force = true)

        val plan = store.resolveResumePlan("100:42:5000000", remoteMetadataAvailable = false)
        assertTrue(plan.valid)
        assertEquals(245_000L, plan.targetPositionMs)
        assertFalse(plan.remoteMetadataAvailable)
        assertEquals("remote_temporarily_unavailable_preserved_position", plan.reason)

        // Corrupt JSON file returns null cleanly without throwing.
        val corruptDir = tempDir("corrupt_json")
        File(corruptDir, "resume_999_1.json").writeText("{not valid json")
        val corruptStore = PlaybackResumeStore(corruptDir)
        assertNull(corruptStore.get("999:1"))

        dir.deleteRecursively()
        corruptDir.deleteRecursively()
    }

    @Test
    fun trackDescriptorMatchingHandlesExactLanguageAndMissingTrackFallback() {
        val savedAudio = StableTrackDescriptor(
            language = "eng",
            label = "English 5.1",
            mimeType = "audio/eac3",
            channelCount = 6,
        )
        val candidates = listOf(
            StableTrackDescriptor(language = "tam", label = "Tamil", mimeType = "audio/aac", channelCount = 2),
            StableTrackDescriptor(language = "eng", label = "English Stereo", mimeType = "audio/aac", channelCount = 2),
            StableTrackDescriptor(language = "eng", label = "English 5.1", mimeType = "audio/eac3", channelCount = 6),
        )
        assertEquals(2, savedAudio.findBestMatchIndex(candidates))

        // Ambiguous language-only fallback with two English tracks returns null (safe no-guess).
        val langOnly = StableTrackDescriptor(language = "eng", label = "Old Label", mimeType = "audio/dts")
        assertNull(langOnly.findBestMatchIndex(candidates))

        // Unique language-only fallback resolves cleanly when only one candidate matches.
        val uniqueLangOnly = StableTrackDescriptor(language = "tam", label = "Old Label", mimeType = "audio/dts")
        assertEquals(0, uniqueLangOnly.findBestMatchIndex(candidates))

        // Missing saved track returns null safely so default track stays active.
        val missing = StableTrackDescriptor(language = "jpn", label = "Japanese")
        assertNull(missing.findBestMatchIndex(candidates))
    }

    @Test
    fun accountIsolatedIdentitiesNeverCollideForSameChatMessageAndSize() {
        val dir = tempDir("account_isolation")
        val store = PlaybackResumeStore(dir)
        val idA = PlaybackResumeState.buildStableMediaIdentity(accountSlot = 0, chatId = 100L, messageId = 42L, sizeBytes = 5_000_000L)
        val idB = PlaybackResumeState.buildStableMediaIdentity(accountSlot = 1, chatId = 100L, messageId = 42L, sizeBytes = 5_000_000L)
        assertTrue(idA != idB)

        val stateA = state(mediaId = idA, committedMs = 60_000L, version = 1L, generation = 1L).copy(accountSlot = 0)
        val stateB = state(mediaId = idB, committedMs = 420_000L, version = 1L, generation = 1L).copy(accountSlot = 1)
        assertEquals(PersistResult.PERSISTED, store.persist(stateA, force = true))
        assertEquals(PersistResult.PERSISTED, store.persist(stateB, force = true))

        val reopened = PlaybackResumeStore(dir)
        assertEquals(60_000L, reopened.get(idA)?.authoritativePositionMs)
        assertEquals(0, reopened.get(idA)?.accountSlot)
        assertEquals(420_000L, reopened.get(idB)?.authoritativePositionMs)
        assertEquals(1, reopened.get(idB)?.accountSlot)
        dir.deleteRecursively()
    }

    @Test
    fun immediateReleaseAfterForcedSaveAndAsyncFlushCompletesDurably() {
        val dir = tempDir("immediate_release")
        val store = PlaybackResumeStore(dir)
        val id = PlaybackResumeState.buildStableMediaIdentity(accountSlot = 2, chatId = 77L, messageId = 88L, sizeBytes = 9_999L)
        val f1 = store.persistAsync(state(mediaId = id, committedMs = 150_000L, version = 1L, generation = 1L).copy(accountSlot = 2), force = false)
        val f2 = store.persistAsync(state(mediaId = id, committedMs = 185_000L, version = 2L, generation = 2L).copy(accountSlot = 2), force = true)
        assertEquals(PersistResult.PERSISTED, f1.get())
        assertEquals(PersistResult.PERSISTED, f2.get())
        assertTrue(store.awaitPending(5_000L))

        val reopened = PlaybackResumeStore(dir)
        val loaded = reopened.get(id)
        assertNotNull(loaded)
        assertEquals(185_000L, loaded!!.authoritativePositionMs)
        assertEquals(2L, loaded.generationId)
        assertEquals(2L, loaded.stateVersion)
        dir.deleteRecursively()
    }

    @Test
    fun seekThenReleaseAndRapidSeeksPreserveNewestCommittedPosition() {
        val dir = tempDir("rapid_seeks")
        val store = PlaybackResumeStore(dir)
        val id = PlaybackResumeState.buildStableMediaIdentity(accountSlot = 0, chatId = 55L, messageId = 66L, sizeBytes = 10_000L)

        // Rapid seeks advance generation; older rendered callback must not pull position back.
        assertEquals(PersistResult.PERSISTED, store.persist(state(mediaId = id, committedMs = 120_000L, renderedMs = 119_000L, version = 1L, generation = 1L), force = true))
        assertEquals(PersistResult.PERSISTED, store.persist(state(mediaId = id, committedMs = 900_000L, renderedMs = 119_000L, version = 2L, generation = 2L), force = true))
        assertEquals(PersistResult.PERSISTED, store.persist(state(mediaId = id, committedMs = 480_000L, renderedMs = 119_000L, version = 3L, generation = 3L), force = true))

        // Stale pre-seek flush from older generation is rejected.
        assertEquals(
            PersistResult.REJECTED_STALE_GENERATION,
            store.persist(state(mediaId = id, committedMs = 119_000L, renderedMs = 119_000L, version = 99L, generation = 1L), force = true),
        )

        val loaded = PlaybackResumeStore(dir).get(id)
        assertEquals(480_000L, loaded?.authoritativePositionMs)
        assertEquals(119_000L, loaded?.lastRenderedPositionMs)
        dir.deleteRecursively()
    }

    @Test
    fun duplicateLanguageTracksWithoutDisambiguatorReturnNullAndDisabledSubtitlesPreserved() {
        val dir = tempDir("dup_tracks_subs")
        val savedAmbiguous = StableTrackDescriptor(language = "eng", label = "English Original", mimeType = "audio/dts", channelCount = 8)
        val duplicateCandidates = listOf(
            StableTrackDescriptor(language = "eng", label = "English Stereo", mimeType = "audio/aac", channelCount = 2),
            StableTrackDescriptor(language = "eng", label = "English Commentary", mimeType = "audio/aac", channelCount = 2),
        )
        // Both candidates tie on language-only score -> must return null instead of picking an unintended track.
        assertNull(savedAmbiguous.findBestMatchIndex(duplicateCandidates))

        // Explicitly disabled subtitles survive persistence and resolveResumePlan().
        val store = PlaybackResumeStore(dir)
        val id = PlaybackResumeState.buildStableMediaIdentity(accountSlot = 0, chatId = 12L, messageId = 34L)
        store.persist(state(mediaId = id, subtitle = null, subtitlesEnabled = false), force = true)
        val plan = PlaybackResumeStore(dir).resolveResumePlan(id, remoteMetadataAvailable = true)
        assertTrue(plan.valid)
        assertFalse(plan.subtitlesEnabled)
        assertNull(plan.subtitleTrack)
        dir.deleteRecursively()
    }

    @Test
    fun mediaSwitchingAndOverlappingAsyncWritesMaintainSessionOrdering() {
        val dir = tempDir("media_switch")
        val store = PlaybackResumeStore(dir)
        val id1 = PlaybackResumeState.buildStableMediaIdentity(accountSlot = 0, chatId = 1L, messageId = 1L)
        val id2 = PlaybackResumeState.buildStableMediaIdentity(accountSlot = 0, chatId = 2L, messageId = 2L)

        store.persistAsync(state(mediaId = id1, committedMs = 50_000L, version = 1L, generation = 2L), force = true)
        store.persistAsync(state(mediaId = id2, committedMs = 95_000L, version = 1L, generation = 1L), force = true)
        val staleResult = store.persistAsync(state(mediaId = id1, committedMs = 10_000L, version = 50L, generation = 1L), force = true)
        assertEquals(PersistResult.REJECTED_STALE_GENERATION, staleResult.get())
        assertTrue(store.awaitPending(5_000L))

        val reopened = PlaybackResumeStore(dir)
        assertEquals(50_000L, reopened.get(id1)?.authoritativePositionMs)
        assertEquals(95_000L, reopened.get(id2)?.authoritativePositionMs)
        dir.deleteRecursively()
    }
}
