package com.tgpowersuite.app.tv.player

import android.content.Context
import android.content.SharedPreferences
import java.net.URI
import java.util.Locale

/**
 * Lightweight, engine-agnostic representation of an audio track for preference matching.
 */
data class AudioTrackCandidate(
    val id: String,
    val language: String? = null,
    val title: String? = null,
    val codec: String? = null,
    val isSelected: Boolean = false
)

/**
 * Persisted audio track preference (used both per-media and as a global fallback).
 */
data class SavedAudioPreference(
    val trackId: String? = null,
    val language: String? = null,
    val title: String? = null,
    val codec: String? = null,
    val updatedAtMs: Long = 0L
)

/**
 * Minimal key-value backing interface so [AudioTrackPrefs] is 100% JVM-unit-testable
 * without Robolectric or mocked Android SharedPreferences.
 */
interface AudioTrackPrefsStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun remove(key: String)
}

internal class SharedPrefsAudioTrackStore(
    private val prefs: SharedPreferences
) : AudioTrackPrefsStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * Thread-safe, bounded persistence for TV player audio track selection.
 *
 * Shared by both the legacy Compose/Media3 player (`TvPlayerScreen`, `ExoPlayerEngine`,
 * `LibMpvEngine`) and the newer `MpvNovaPlayerActivity`.
 *
 * Storage layout (inside `tv_ui_prefs`):
 * - `audio_lang`: legacy global display/code string (kept in sync for backwards compatibility)
 * - `audio_pref_global_v1`: serialized global fallback [SavedAudioPreference]
 * - `audio_pref_media_v1`: bounded LRU map (max [MAX_MEDIA_ENTRIES]) of `mediaKey -> SavedAudioPreference`
 */
class AudioTrackPrefs(
    private val store: AudioTrackPrefsStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxMediaEntries: Int = MAX_MEDIA_ENTRIES
) {
    constructor(prefs: SharedPreferences) : this(SharedPrefsAudioTrackStore(prefs))

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    private val lock = Any()

    /**
     * Save the user's chosen audio track for [mediaKey] (if non-blank) and update the global
     * fallback preference when a normalized language is available (or unconditionally if
     * [updateGlobal] is true and a meaningful title/language exists).
     */
    fun saveSelection(
        mediaKey: String?,
        track: AudioTrackCandidate,
        updateGlobal: Boolean = true
    ) {
        saveSelection(
            mediaKey = mediaKey,
            trackId = track.id,
            language = track.language,
            title = track.title,
            codec = track.codec,
            updateGlobal = updateGlobal
        )
    }

    fun saveSelection(
        mediaKey: String?,
        trackId: String?,
        language: String?,
        title: String? = null,
        codec: String? = null,
        updateGlobal: Boolean = true
    ) {
        val normLang = normalizeLanguage(language) ?: inferLanguageFromText(title)
        val cleanId = trackId?.trim()?.takeIf { it.isNotEmpty() && !it.equals("auto", ignoreCase = true) }
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() && !isUndefinedToken(it) }
        val cleanCodec = codec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val now = clockMs()

        val entry = SavedAudioPreference(
            trackId = cleanId,
            language = normLang,
            title = cleanTitle,
            codec = cleanCodec,
            updatedAtMs = now
        )

        synchronized(lock) {
            val cleanKey = mediaKey?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanKey != null) {
                val map = loadMediaMapLocked()
                map.remove(cleanKey)
                map[cleanKey] = entry
                while (map.size > maxMediaEntries.coerceAtLeast(1)) {
                    val oldest = map.keys.firstOrNull() ?: break
                    map.remove(oldest)
                }
                persistMediaMapLocked(map)
            }

            if (updateGlobal && normLang != null) {
                store.putString(KEY_GLOBAL_PREF, encodeEntry(entry))
                store.putString(KEY_LEGACY_AUDIO_LANG, normLang)
            }
        }
    }

    /** Returns the saved preference for [mediaKey], or null if none exists. */
    fun getMediaPreference(mediaKey: String?): SavedAudioPreference? {
        val cleanKey = mediaKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        synchronized(lock) {
            return loadMediaMapLocked()[cleanKey]
        }
    }

    /**
     * Returns the global fallback audio preference, falling back to legacy `audio_lang`
     * (including priority chains like `"Tamil -> English -> ..."`) and finally to the
     * default Tamil preference (`"tam"`).
     */
    fun getGlobalPreference(): SavedAudioPreference {
        synchronized(lock) {
            return getGlobalPreferenceLocked()
        }
    }

    /**
     * Resolve the best matching track from [tracks].
     *
     * Priority order:
     * 1. Exact `mediaKey` preference:
     *    a. Exact `trackId` match (when saved `trackId` is non-blank)
     *    b. Normalized `language` + case-insensitive `title` match
     *    c. Normalized `language` match (preferring matching `codec` if multiple match)
     * 2. Global fallback preference:
     *    a. Normalized `language` + case-insensitive `title` match
     *    b. Normalized `language` match (preferring matching `codec` if multiple match)
     * 3. `null` if no track matches.
     */
    fun resolvePreferredTrack(
        tracks: List<AudioTrackCandidate>,
        mediaKey: String? = null
    ): AudioTrackCandidate? {
        if (tracks.isEmpty()) return null

        val mediaPref: SavedAudioPreference?
        val globalPref: SavedAudioPreference?
        synchronized(lock) {
            val cleanKey = mediaKey?.trim()?.takeIf { it.isNotEmpty() }
            mediaPref = if (cleanKey != null) loadMediaMapLocked()[cleanKey] else null
            globalPref = getGlobalPreferenceLocked()
        }

        if (mediaPref != null) {
            matchTrack(tracks, mediaPref, allowTrackIdMatch = true)?.let { return it }
        }
        if (globalPref != null) {
            matchTrack(tracks, globalPref, allowTrackIdMatch = false)?.let { return it }
        }
        return null
    }

    /**
     * Returns preferred language codes (ISO 639-2 + ISO 639-1) suitable for ExoPlayer's
     * `setPreferredAudioLanguages(...)`.
     */
    fun getPreferredLanguageCodes(mediaKey: String? = null): List<String> {
        val pref = getMediaPreference(mediaKey) ?: getGlobalPreference()
        return languageCodesFor(pref?.language)
    }

    /**
     * Returns a comma-separated `alang` string (e.g. `"tam,ta"`) suitable for mpv's `alang` option,
     * or `null` when no preferred language is saved.
     */
    fun getMpvAlang(mediaKey: String? = null): String? {
        val codes = getPreferredLanguageCodes(mediaKey)
        return codes.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    fun clearMediaPreference(mediaKey: String?) {
        val cleanKey = mediaKey?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(lock) {
            val map = loadMediaMapLocked()
            if (map.remove(cleanKey) != null) {
                persistMediaMapLocked(map)
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            store.remove(KEY_MEDIA_PREFS)
            store.remove(KEY_GLOBAL_PREF)
            store.remove(KEY_LEGACY_AUDIO_LANG)
        }
    }

    private fun getGlobalPreferenceLocked(): SavedAudioPreference {
        val encoded = store.getString(KEY_GLOBAL_PREF)
        decodeEntry(encoded)?.let { return it }
        val legacy = store.getString(KEY_LEGACY_AUDIO_LANG)
        val normLang = normalizeLanguage(legacy)
        return SavedAudioPreference(language = normLang ?: DEFAULT_PREFERRED_LANGUAGE)
    }

    private fun matchTrack(
        tracks: List<AudioTrackCandidate>,
        pref: SavedAudioPreference,
        allowTrackIdMatch: Boolean
    ): AudioTrackCandidate? {
        // 1. Exact trackId match (only for per-media preference)
        if (allowTrackIdMatch && !pref.trackId.isNullOrBlank()) {
            val byId = tracks.firstOrNull { it.id == pref.trackId }
            if (byId != null) return byId
        }

        val prefLang = normalizeLanguage(pref.language)
        val prefTitle = pref.title?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val prefCodec = pref.codec?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        // 2. Normalized language + title match
        if (prefLang != null && prefTitle != null) {
            val byLangAndTitle = tracks.filter { candidate ->
                candidateLanguage(candidate) == prefLang &&
                    candidate.title?.trim()?.lowercase(Locale.ROOT) == prefTitle
            }
            if (byLangAndTitle.isNotEmpty()) {
                return pickByCodec(byLangAndTitle, prefCodec)
            }
        }

        // 3. Normalized language match
        if (prefLang != null) {
            val byLang = tracks.filter { candidate ->
                candidateLanguage(candidate) == prefLang
            }
            if (byLang.isNotEmpty()) {
                return pickByCodec(byLang, prefCodec)
            }
        }

        return null
    }

    private fun pickByCodec(
        candidates: List<AudioTrackCandidate>,
        prefCodec: String?
    ): AudioTrackCandidate {
        if (prefCodec != null) {
            candidates.firstOrNull {
                it.codec?.trim()?.lowercase(Locale.ROOT) == prefCodec
            }?.let { return it }
        }
        return candidates.first()
    }

    private fun candidateLanguage(candidate: AudioTrackCandidate): String? =
        normalizeLanguage(candidate.language) ?: inferLanguageFromText(candidate.title)

    private fun loadMediaMapLocked(): LinkedHashMap<String, SavedAudioPreference> {
        val raw = store.getString(KEY_MEDIA_PREFS).orEmpty()
        val result = LinkedHashMap<String, SavedAudioPreference>()
        if (raw.isBlank()) return result
        for (line in raw.split(RECORD_SEP)) {
            if (line.isBlank()) continue
            val sep = line.indexOf(KEY_VALUE_SEP)
            if (sep <= 0) continue
            val key = decodeField(line.substring(0, sep))
            val value = decodeEntry(line.substring(sep + 1)) ?: continue
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun persistMediaMapLocked(map: LinkedHashMap<String, SavedAudioPreference>) {
        if (map.isEmpty()) {
            store.remove(KEY_MEDIA_PREFS)
            return
        }
        val encoded = map.entries.joinToString(RECORD_SEP.toString()) { (k, v) ->
            "${encodeField(k)}$KEY_VALUE_SEP${encodeEntry(v)}"
        }
        store.putString(KEY_MEDIA_PREFS, encoded)
    }

    private fun encodeEntry(entry: SavedAudioPreference): String = listOf(
        encodeField(entry.trackId.orEmpty()),
        encodeField(entry.language.orEmpty()),
        encodeField(entry.title.orEmpty()),
        encodeField(entry.codec.orEmpty()),
        entry.updatedAtMs.toString()
    ).joinToString(FIELD_SEP.toString())

    private fun decodeEntry(raw: String?): SavedAudioPreference? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(FIELD_SEP)
        if (parts.size < 4) return null
        val trackId = decodeField(parts[0]).takeIf { it.isNotEmpty() }
        val lang = normalizeLanguage(decodeField(parts[1]))
        val title = decodeField(parts[2]).takeIf { it.isNotEmpty() }
        val codec = decodeField(parts[3]).takeIf { it.isNotEmpty() }
        val updatedAtMs = parts.getOrNull(4)?.toLongOrNull() ?: 0L
        if (trackId == null && lang == null && title == null) return null
        return SavedAudioPreference(
            trackId = trackId,
            language = lang,
            title = title,
            codec = codec,
            updatedAtMs = updatedAtMs
        )
    }

    private fun encodeField(value: String): String =
        value
            .replace("%", "%25")
            .replace("\n", "%0A")
            .replace("\t", "%09")
            .replace("|", "%7C")

    private fun decodeField(value: String): String =
        value
            .replace("%7C", "|")
            .replace("%09", "\t")
            .replace("%0A", "\n")
            .replace("%25", "%")

    companion object {
        const val PREFS_NAME = "tv_ui_prefs"
        const val MAX_MEDIA_ENTRIES = 200
        const val DEFAULT_PREFERRED_LANGUAGE = "tam"
        val DEFAULT_PREFERRED_AUDIO_CODES: List<String> = listOf("tam", "ta")

        private const val KEY_LEGACY_AUDIO_LANG = "audio_lang"
        private const val KEY_GLOBAL_PREF = "audio_pref_global_v1"
        private const val KEY_MEDIA_PREFS = "audio_pref_media_v1"

        private const val RECORD_SEP = '\n'
        private const val KEY_VALUE_SEP = '\t'
        private const val FIELD_SEP = '|'

        private data class LangDef(
            val iso3: String,
            val iso1: String,
            val aliases: Set<String>
        )

        private val LANG_DEFS = listOf(
            LangDef("tam", "ta", setOf("ta", "tam", "tamil", "தமிழ்")),
            LangDef("eng", "en", setOf("en", "eng", "english")),
            LangDef("hin", "hi", setOf("hi", "hin", "hindi")),
            LangDef("tel", "te", setOf("te", "tel", "telugu")),
            LangDef("mal", "ml", setOf("ml", "mal", "malayalam")),
            LangDef("kan", "kn", setOf("kn", "kan", "kannada")),
            LangDef("ben", "bn", setOf("bn", "ben", "bengali", "bangla")),
            LangDef("mar", "mr", setOf("mr", "mar", "marathi")),
            LangDef("pan", "pa", setOf("pa", "pan", "punjabi")),
            LangDef("guj", "gu", setOf("gu", "guj", "gujarati")),
            LangDef("urd", "ur", setOf("ur", "urd", "urdu")),
            LangDef("ori", "or", setOf("or", "ori", "odia", "oriya")),
            LangDef("asm", "as", setOf("as", "asm", "assamese")),
            LangDef("jpn", "ja", setOf("ja", "jpn", "japanese")),
            LangDef("kor", "ko", setOf("ko", "kor", "korean")),
            LangDef("zho", "zh", setOf("zh", "zho", "chi", "chinese", "mandarin", "cantonese")),
            LangDef("spa", "es", setOf("es", "spa", "spanish")),
            LangDef("fra", "fr", setOf("fr", "fra", "fre", "french")),
            LangDef("deu", "de", setOf("de", "deu", "ger", "german")),
            LangDef("ita", "it", setOf("it", "ita", "italian")),
            LangDef("por", "pt", setOf("pt", "por", "portuguese")),
            LangDef("rus", "ru", setOf("ru", "rus", "russian")),
            LangDef("ara", "ar", setOf("ar", "ara", "arabic")),
            LangDef("tur", "tr", setOf("tr", "tur", "turkish")),
            LangDef("ind", "id", setOf("id", "ind", "indonesian")),
            LangDef("vie", "vi", setOf("vi", "vie", "vietnamese")),
            LangDef("tha", "th", setOf("th", "tha", "thai")),
            LangDef("pol", "pl", setOf("pl", "pol", "polish")),
            LangDef("nld", "nl", setOf("nl", "nld", "dut", "dutch")),
            LangDef("swe", "sv", setOf("sv", "swe", "swedish")),
            LangDef("ukr", "uk", setOf("uk", "ukr", "ukrainian"))
        )

        private val ALIAS_TO_DEF: Map<String, LangDef> = buildMap {
            for (def in LANG_DEFS) {
                for (alias in def.aliases) {
                    put(alias, def)
                }
            }
        }

        private val UNDEFINED_TOKENS = setOf("und", "unk", "unknown", "none", "off", "default", "any")

        fun buildMediaKey(chatId: Long, messageId: Long): String? {
            if (chatId == 0L && messageId == 0L) return null
            return "tg:$chatId:$messageId"
        }

        fun buildUrlMediaKey(url: String): String? {
            val clean = url.trim()
            if (clean.isEmpty()) return null
            val uri = runCatching { URI(clean) }.getOrNull()
            val normalized = if (uri != null && !uri.host.isNullOrBlank()) {
                val path = uri.path.orEmpty().trimEnd('/')
                "${uri.scheme?.lowercase(Locale.ROOT) ?: "http"}://${uri.host.lowercase(Locale.ROOT)}${if (uri.port > 0) ":${uri.port}" else ""}$path"
            } else {
                clean.substringBefore('?').substringBefore('#')
            }
            return "url:$normalized"
        }

        fun isUndefinedToken(raw: String?): Boolean {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return clean.isEmpty() || clean in UNDEFINED_TOKENS
        }

        /**
         * Normalize ISO 639-1, ISO 639-2 (B/T), BCP-47 base tag (e.g. `en-US`), native/display
         * name (e.g. `Tamil`, `தமிழ்`), or priority chain (e.g. `Tamil -> English -> ...`)
         * to canonical ISO 639-2/T lowercase code (e.g. `"tam"`, `"eng"`).
         */
        fun normalizeLanguage(raw: String?): String? {
            val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (isUndefinedToken(clean)) return null
            ALIAS_TO_DEF[clean]?.let { return it.iso3 }
            if (clean.contains("->") || clean.contains("→") || clean.contains(",") || clean.contains("/")) {
                val first = clean.split("->", "→", ",", "/")
                    .mapNotNull { normalizeSingleLanguage(it) }
                    .firstOrNull()
                if (first != null) return first
            }
            return normalizeSingleLanguage(clean)
        }

        private fun normalizeSingleLanguage(raw: String): String? {
            val clean = raw.trim().lowercase(Locale.ROOT)
            if (isUndefinedToken(clean)) return null
            ALIAS_TO_DEF[clean]?.let { return it.iso3 }
            val base = clean.substringBefore('-').substringBefore('_').trim()
            if (isUndefinedToken(base)) return null
            ALIAS_TO_DEF[base]?.let { return it.iso3 }
            // Fallback: keep short 2-3 char alphabetic ISO tags
            return if (base.length in 2..3 && base.all { it in 'a'..'z' }) base else null
        }

        /**
         * Infer a normalized language from a track title/label when the container omitted `lang`.
         *
         * Handles:
         * - Native script names (e.g. `"தமிழ்"`)
         * - Full display names (e.g. `"Track 2 - Tamil (AC3 5.1)"`, `"tamil_5.1"`)
         * - 3-letter ISO codes (e.g. `"Tam"`, `"[TAM]"`, `"Track 2 - Tam"`)
         * - Explicitly tagged 2-letter ISO codes (e.g. `"[TA]"`, `"(ta)"`, `"ta-IN"`, `"ta_IN"`, `"ta"`, `"Track 2 - TA"`)
         */
        fun inferLanguageFromText(text: String?): String? {
            val lower = text?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (lower.isEmpty()) return null

            // 1. Native-script / non-ASCII aliases (e.g. "தமிழ்")
            for (def in LANG_DEFS) {
                for (alias in def.aliases) {
                    if (alias.any { it.code > 127 } && lower.contains(alias)) {
                        return def.iso3
                    }
                }
            }

            // 2. Full display name aliases (length >= 4), allowing underscores/brackets as boundaries
            for (def in LANG_DEFS) {
                for (alias in def.aliases) {
                    if (alias.length >= 4 && alias.all { it.code <= 127 } &&
                        Regex("""(?:^|[^a-z])${Regex.escape(alias)}(?:$|[^a-z])""").containsMatchIn(lower)
                    ) {
                        return def.iso3
                    }
                }
            }

            // 3. 3-letter ISO codes (e.g. "tam", "[TAM]", "Track 2 - Tam (AC3 5.1)")
            for (def in LANG_DEFS) {
                for (alias in def.aliases) {
                    if (alias.length == 3 &&
                        Regex("""(?:^|[^a-z])${Regex.escape(alias)}(?:$|[^a-z])""").containsMatchIn(lower)
                    ) {
                        return def.iso3
                    }
                }
            }

            // 4. 2-letter ISO codes only when explicitly tagged/delimited (avoids matching "or", "as", "id")
            for (def in LANG_DEFS) {
                val code = def.iso1
                if (lower == code) return def.iso3
                val esc = Regex.escape(code)
                val taggedRegex = Regex(
                    """(?:\[$esc\]|\($esc\)|(?:^|[^a-z])$esc[-_][a-z]{2}(?:$|[^a-z])|(?:[-|·/:]\s*)$esc(?:$|[^a-z]))"""
                )
                if (taggedRegex.containsMatchIn(lower)) {
                    return def.iso3
                }
            }

            return null
        }

        /**
         * Expand a normalized language (or raw input) into `[iso3, iso1]` codes for ExoPlayer / mpv.
         */
        fun languageCodesFor(raw: String?): List<String> {
            val norm = normalizeLanguage(raw) ?: return emptyList()
            val def = ALIAS_TO_DEF[norm]
            return if (def != null) {
                listOf(def.iso3, def.iso1).distinct()
            } else {
                listOf(norm)
            }
        }
    }
}
