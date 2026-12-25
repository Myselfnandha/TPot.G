package com.tgpowersuite.app.tv.player

import android.widget.FrameLayout
import com.tgpowersuite.app.data.CredentialStore
import java.net.URI
import java.util.Locale

data class TrackInfo(
    val id: String,
    val label: String,
    val detail: String = "",
    val isSelected: Boolean = false
)

data class PickerChoice(
    val id: String,
    val label: String,
    val detail: String = "",
    val isSelected: Boolean = false
)

enum class PlaybackState {
    IDLE,
    BUFFERING,
    READY,
    ENDED,
    ERROR
}

enum class DecoderMode(val prefValue: String, val label: String, val detail: String) {
    HW(CredentialStore.TV_DECODER_HW, "HW", "Hardware copy-back (stable)"),
    HW_PLUS(CredentialStore.TV_DECODER_HW_PLUS, "HW+", "Direct MediaCodec (fastest)"),
    SW(CredentialStore.TV_DECODER_SW, "SW", "Software decode (max compatibility)");

    companion object {
        fun fromPref(raw: String?): DecoderMode = when (CredentialStore.normalizeTvDecoderMode(raw)) {
            CredentialStore.TV_DECODER_HW -> HW
            CredentialStore.TV_DECODER_SW -> SW
            else -> HW_PLUS
        }
    }
}

enum class AspectRatioMode(val prefValue: String, val label: String, val detail: String) {
    FIT("fit", "Fit", "Preserve aspect ratio"),
    FILL("fill", "Fill", "Zoom to fill screen"),
    RATIO_16_9("16:9", "16:9", "Force widescreen 16:9"),
    RATIO_4_3("4:3", "4:3", "Force classic 4:3"),
    ORIGINAL("original", "Original", "Stretch / native frame");

    companion object {
        fun fromPref(raw: String?): AspectRatioMode = when (raw?.trim()?.lowercase()) {
            "fill" -> FILL
            "16:9" -> RATIO_16_9
            "4:3" -> RATIO_4_3
            "original" -> ORIGINAL
            else -> FIT
        }
    }
}

interface PlayerEngineListener {
    fun onStateChanged(state: PlaybackState)
    fun onPositionChanged(positionMs: Long, durationMs: Long, bufferedMs: Long = 0L)
    fun onVideoSizeChanged(width: Int, height: Int)
    fun onTracksChanged()
    fun onError(message: String, fatal: Boolean)
}

interface PlayerEngine {
    val engineName: String
    val engineBadge: String
    var listener: PlayerEngineListener?

    fun attach(container: FrameLayout)
    fun load(url: String, authToken: String?, startPositionMs: Long)
    fun play()
    fun pause()
    fun togglePlayPause()
    fun isPlaying(): Boolean
    fun seekTo(positionMs: Long)
    fun seekBy(deltaMs: Long)
    fun getCurrentPositionMs(): Long
    fun getDurationMs(): Long
    fun getAudioTracks(): List<TrackInfo>
    fun selectAudioTrack(id: String)
    fun getSubtitleTracks(): List<TrackInfo>
    fun selectSubtitleTrack(id: String)
    fun setDecoderMode(mode: DecoderMode)
    fun setPlaybackSpeed(speed: Float)
    fun setAspectRatio(mode: AspectRatioMode)
    fun setSubtitleStyle(sizeSp: Int, textColorHex: String, bgColorHex: String)
    fun release()
}

internal object StreamAuthHeaders {
    fun isLocalCoreUrl(url: String): Boolean {
        val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
        return host == "127.0.0.1" || host == "localhost"
    }

    fun buildHeaderMap(url: String, authToken: String?): Map<String, String> {
        val token = authToken?.trim().orEmpty()
        if (token.isEmpty()) return emptyMap()
        return if (isLocalCoreUrl(url)) {
            mapOf("X-Core-Token" to token)
        } else {
            mapOf("Authorization" to "Bearer $token")
        }
    }

    fun formatDurationMs(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%02d:%02d", minutes, seconds)
        }
    }
}
