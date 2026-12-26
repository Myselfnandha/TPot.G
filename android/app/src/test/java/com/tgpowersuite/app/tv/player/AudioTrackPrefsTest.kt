package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioTrackPrefsTest {

    private class InMemoryStore : AudioTrackPrefsStore {
        private val map = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun normalizeLanguageHandlesIso1Iso2Bcp47AndDisplayNames() {
        assertEquals("tam", AudioTrackPrefs.normalizeLanguage("ta"))
        assertEquals("tam", AudioTrackPrefs.normalizeLanguage("TAM"))
        assertEquals("tam", AudioTrackPrefs.normalizeLanguage("Tamil"))
        assertEquals("eng", AudioTrackPrefs.normalizeLanguage("en-US"))
        assertEquals("eng", AudioTrackPrefs.normalizeLanguage("eng"))
        assertEquals("eng", AudioTrackPrefs.normalizeLanguage("English"))
        assertEquals("fra", AudioTrackPrefs.normalizeLanguage("fre"))
        assertEquals("zho", AudioTrackPrefs.normalizeLanguage("chi"))
        assertEquals("hin", AudioTrackPrefs.normalizeLanguage("hin"))
        assertEquals("tel", AudioTrackPrefs.normalizeLanguage("telugu"))
        assertEquals("mal", AudioTrackPrefs.normalizeLanguage("ml"))
        assertNull(AudioTrackPrefs.normalizeLanguage("und"))
        assertNull(AudioTrackPrefs.normalizeLanguage("Off"))
        assertNull(AudioTrackPrefs.normalizeLanguage("   "))
        assertNull(AudioTrackPrefs.normalizeLanguage(null))
    }

    @Test
    fun languageCodesForReturnsIso3AndIso1() {
        assertEquals(listOf("tam", "ta"), AudioTrackPrefs.languageCodesFor("Tamil"))
        assertEquals(listOf("eng", "en"), AudioTrackPrefs.languageCodesFor("en"))
        assertEquals(listOf("deu", "de"), AudioTrackPrefs.languageCodesFor("ger"))
        assertEquals(emptyList<String>(), AudioTrackPrefs.languageCodesFor("und"))
    }

    @Test
    fun resolvePrefersExactMediaKeyTrackIdThenLangTitleThenLangThenGlobal() {
        val store = InMemoryStore()
        val prefs = AudioTrackPrefs(store)

        val tracks = listOf(
            AudioTrackCandidate(id = "1", language = "eng", title = "English 5.1", codec = "eac3"),
            AudioTrackCandidate(id = "2", language = "ta", title = "Tamil Stereo", codec = "aac"),
            AudioTrackCandidate(id = "3", language = "tam", title = "Tamil Atmos", codec = "eac3")
        )

        prefs.saveSelection(
            mediaKey = "tg:100:200",
            track = tracks[2]
        )

        // 1. Exact mediaKey + trackId match
        assertEquals("3", prefs.resolvePreferredTrack(tracks, "tg:100:200")?.id)

        // 2. Same mediaKey but track IDs shifted -> matches language + title
        val shiftedIds = listOf(
            AudioTrackCandidate(id = "10", language = "eng", title = "English 5.1", codec = "eac3"),
            AudioTrackCandidate(id = "20", language = "ta", title = "Tamil Stereo", codec = "aac"),
            AudioTrackCandidate(id = "30", language = "ta", title = "Tamil Atmos", codec = "eac3")
        )
        assertEquals("30", prefs.resolvePreferredTrack(shiftedIds, "tg:100:200")?.id)

        // 3. Same mediaKey but title changed -> matches language + codec
        val renamedTitle = listOf(
            AudioTrackCandidate(id = "10", language = "eng", title = "Main", codec = "eac3"),
            AudioTrackCandidate(id = "20", language = "ta", title = "Track B", codec = "aac"),
            AudioTrackCandidate(id = "30", language = "tam", title = "Track C", codec = "eac3")
        )
        assertEquals("30", prefs.resolvePreferredTrack(renamedTitle, "tg:100:200")?.id)

        // 4. Different mediaKey -> falls back to global language + title
        assertEquals("3", prefs.resolvePreferredTrack(tracks, "tg:100:999")?.id)

        // 5. No matching language -> null
        val onlyHindi = listOf(AudioTrackCandidate(id = "1", language = "hi", title = "Hindi"))
        assertNull(prefs.resolvePreferredTrack(onlyHindi, "tg:100:999"))
    }

    @Test
    fun legacyAudioLangKeyIsHonoredAndUpdated() {
        val store = InMemoryStore()
        store.putString("audio_lang", "Malayalam")
        val prefs = AudioTrackPrefs(store)

        val tracks = listOf(
            AudioTrackCandidate(id = "1", language = "en", title = "English"),
            AudioTrackCandidate(id = "2", language = "ml", title = "Malayalam 5.1")
        )
        assertEquals("2", prefs.resolvePreferredTrack(tracks, "tg:1:2")?.id)
        assertEquals("mal,ml", prefs.getMpvAlang("tg:1:2"))

        prefs.saveSelection("tg:1:2", tracks[0])
        assertEquals("eng", store.getString("audio_lang"))
        assertEquals("eng,en", prefs.getMpvAlang())
    }

    @Test
    fun mediaEntriesRespectLruBound() {
        val store = InMemoryStore()
        var now = 1000L
        val prefs = AudioTrackPrefs(store, clockMs = { now++ }, maxMediaEntries = 3)

        prefs.saveSelection("tg:1:1", trackId = "1", language = "en", title = "En", updateGlobal = false)
        prefs.saveSelection("tg:1:2", trackId = "2", language = "ta", title = "Ta", updateGlobal = false)
        prefs.saveSelection("tg:1:3", trackId = "3", language = "hi", title = "Hi", updateGlobal = false)
        prefs.saveSelection("tg:1:4", trackId = "4", language = "te", title = "Te", updateGlobal = false)

        assertNull(prefs.getMediaPreference("tg:1:1"))
        assertEquals("ta", AudioTrackPrefs.languageCodesFor(prefs.getMediaPreference("tg:1:2")?.language).last())
        assertEquals("hi", AudioTrackPrefs.languageCodesFor(prefs.getMediaPreference("tg:1:3")?.language).last())
        assertEquals("te", AudioTrackPrefs.languageCodesFor(prefs.getMediaPreference("tg:1:4")?.language).last())
    }

    @Test
    fun buildUrlMediaKeyStripsQueryAndFragment() {
        assertEquals(
            "url:http://127.0.0.1:8080/stream/1/2",
            AudioTrackPrefs.buildUrlMediaKey("http://127.0.0.1:8080/stream/1/2?token=abc#frag")
        )
    }

    @Test
    fun encodesSpecialCharactersInTrackTitles() {
        val store = InMemoryStore()
        val prefs = AudioTrackPrefs(store)
        val trickyTitle = "Tamil | Director's Cut\t5.1\nAtmos 100%"
        prefs.saveSelection(
            mediaKey = "tg:9:9|extra",
            trackId = "7",
            language = "ta",
            title = trickyTitle,
            codec = "eac3"
        )
        val loaded = prefs.getMediaPreference("tg:9:9|extra")
        assertEquals(trickyTitle, loaded?.title)
        assertEquals("7", loaded?.trackId)
        assertEquals("tam", loaded?.language)
    }
}
