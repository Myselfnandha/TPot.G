package com.tgpowersuite.app.tv.player

import org.json.JSONArray
import org.json.JSONObject

/**
 * Explicit capability classification statuses aligned with Phase 14.1/14.2 requirements.
 *
 * Format badges and extension AAR presence alone never upgrade a status to verified support.
 */
enum class CapabilitySupportStatus {
    SUPPORTED_HARDWARE_DECODE,
    SUPPORTED_SOFTWARE_DECODE,
    SUPPORTED_PASSTHROUGH,
    SUPPORTED_DEVICE_PROCESSING,
    SUPPORTED_CANDIDATE_EXTENSION,
    UNSUPPORTED,
    NOT_VERIFIED,
}

enum class HdrFormat {
    HDR10,
    HDR10_PLUS,
    HLG,
    DOLBY_VISION,
}

enum class AtmosOutputMode {
    PASSTHROUGH,
    DEVICE_PROCESSING,
    UNSUPPORTED,
    NOT_VERIFIED,
}

data class DeviceRuntimeInfo(
    val apiLevel: Int,
    val buildDisplay: String,
    val manufacturer: String,
    val model: String,
    val supportedAbis: List<String> = emptyList(),
)

data class VideoDecoderCapability(
    val name: String,
    val mimeType: String,
    val isHardwareAccelerated: Boolean,
    val isSoftwareOnly: Boolean,
    val maxWidth: Int = 0,
    val maxHeight: Int = 0,
    val maxFrameRate: Double = 0.0,
    val profiles: List<Int> = emptyList(),
    val levels: List<Int> = emptyList(),
    val supports10Bit: Boolean = false,
)

data class AudioDecoderCapability(
    val name: String,
    val mimeType: String,
    val isHardwareAccelerated: Boolean,
    val isSoftwareOnly: Boolean,
    val maxChannelCount: Int = 0,
)

data class AudioRouteInfo(
    val deviceType: Int,
    val deviceTypeName: String,
    val productName: String,
    val isHdmi: Boolean,
    val isBluetooth: Boolean,
    val channelCounts: List<Int> = emptyList(),
    val encodings: List<Int> = emptyList(),
)

data class AudioCapabilitySnapshot(
    val supportedEncodings: Set<Int> = emptySet(),
    val maxChannelCount: Int = 0,
    val passthroughByMime: Map<String, Boolean> = emptyMap(),
    val activeRoute: AudioRouteInfo? = null,
    val atmosMode: AtmosOutputMode = AtmosOutputMode.NOT_VERIFIED,
)

data class FormatSupportEntry(
    val format: String,
    val mimeType: String,
    val status: CapabilitySupportStatus,
    val decoderName: String? = null,
    val detail: String? = null,
)

data class ActiveDecoderSelection(
    val videoDecoderName: String? = null,
    val isVideoHardware: Boolean? = null,
    val audioDecoderName: String? = null,
    val isAudioPassthrough: Boolean? = null,
    val audioOutputEncoding: String? = null,
    val fallbackReason: String? = null,
)

/**
 * Immutable Phase 14.2 capability snapshot.
 *
 * Strictly read-only diagnostic state: never alters Media3 track selection,
 * LoadControl, or adaptive scheduler settings on its own.
 */
data class PlaybackCapabilities(
    val deviceInfo: DeviceRuntimeInfo,
    val videoDecoders: List<VideoDecoderCapability> = emptyList(),
    val audioDecoders: List<AudioDecoderCapability> = emptyList(),
    val supportedHdrFormats: Set<HdrFormat> = emptySet(),
    val dolbyVisionProfiles: List<Int> = emptyList(),
    val audio: AudioCapabilitySnapshot = AudioCapabilitySnapshot(),
    val ffmpegExtensionAvailable: Boolean = false,
    val ffmpegExtensionAbis: List<String> = emptyList(),
    val ffmpegExtensionMimeTypes: Set<String> = emptySet(),
    val activeSelection: ActiveDecoderSelection = ActiveDecoderSelection(),
    val observedAtMonotonicMs: Long = 0L,
    val hardwareVerified: Boolean = false,
) {
    fun withActiveVideoDecoder(
        decoderName: String,
        fallbackReason: String? = null,
    ): PlaybackCapabilities {
        val isHw = videoDecoders.firstOrNull { it.name.equals(decoderName, ignoreCase = true) }?.isHardwareAccelerated
            ?: !PlaybackCapabilityClassifier.isSoftwareDecoderName(decoderName, isSoftwareOnlyFlag = false)
        return copy(
            activeSelection = activeSelection.copy(
                videoDecoderName = decoderName,
                isVideoHardware = isHw,
                fallbackReason = fallbackReason ?: activeSelection.fallbackReason,
            ),
        )
    }

    fun withActiveAudioDecoder(
        decoderName: String,
        isPassthrough: Boolean? = null,
        outputEncoding: String? = null,
        fallbackReason: String? = null,
    ): PlaybackCapabilities = copy(
        activeSelection = activeSelection.copy(
            audioDecoderName = decoderName,
            isAudioPassthrough = isPassthrough ?: activeSelection.isAudioPassthrough,
            audioOutputEncoding = outputEncoding ?: activeSelection.audioOutputEncoding,
            fallbackReason = fallbackReason ?: activeSelection.fallbackReason,
        ),
    )

    fun toSanitizedJson(): JSONObject = JSONObject().apply {
        put("schema_version", 1)
        put("hardware_verified", hardwareVerified)
        put("observed_at_monotonic_ms", observedAtMonotonicMs)
        put(
            "device",
            JSONObject()
                .put("api_level", deviceInfo.apiLevel)
                .put("build_display", deviceInfo.buildDisplay)
                .put("manufacturer", deviceInfo.manufacturer)
                .put("model", deviceInfo.model)
                .put("supported_abis", JSONArray(deviceInfo.supportedAbis)),
        )
        put("video_decoder_count", videoDecoders.size)
        put("audio_decoder_count", audioDecoders.size)
        put("supported_hdr_formats", JSONArray(supportedHdrFormats.map { it.name }.sorted()))
        put("dolby_vision_profiles", JSONArray(dolbyVisionProfiles))
        put(
            "ffmpeg_extension",
            JSONObject()
                .put("available", ffmpegExtensionAvailable)
                .put("abis", JSONArray(ffmpegExtensionAbis))
                .put("supported_mimes", JSONArray(ffmpegExtensionMimeTypes.sorted())),
        )
        put(
            "audio",
            JSONObject()
                .put("max_channel_count", audio.maxChannelCount)
                .put("atmos_mode", audio.atmosMode.name)
                .put("supported_encoding_count", audio.supportedEncodings.size)
                .put(
                    "active_route",
                    audio.activeRoute?.let { r ->
                        JSONObject()
                            .put("type", r.deviceTypeName)
                            .put("is_hdmi", r.isHdmi)
                            .put("is_bluetooth", r.isBluetooth)
                    } ?: JSONObject.NULL,
                ),
        )
        put(
            "active_selection",
            JSONObject().apply {
                activeSelection.videoDecoderName?.let { put("video_decoder", it) }
                activeSelection.isVideoHardware?.let { put("video_hardware", it) }
                activeSelection.audioDecoderName?.let { put("audio_decoder", it) }
                activeSelection.isAudioPassthrough?.let { put("audio_passthrough", it) }
                activeSelection.audioOutputEncoding?.let { put("audio_output_encoding", it) }
                activeSelection.fallbackReason?.let { put("fallback_reason", it) }
            },
        )
    }
}

/**
 * Pure Kotlin classifier shared by runtime probe and JVM unit tests.
 */
object PlaybackCapabilityClassifier {

    /**
     * Classifies whether a codec name represents software decoding.
     * Used directly on API 26–28 where `MediaCodecInfo.isSoftwareOnly` is unavailable,
     * and combined with the platform flag on API 29+.
     */
    fun isSoftwareDecoderName(name: String, isSoftwareOnlyFlag: Boolean): Boolean {
        if (isSoftwareOnlyFlag) return true
        val lower = name.trim().lowercase()
        return lower.startsWith("c2.android.") ||
            lower.startsWith("omx.google.") ||
            lower.startsWith("omx.ffmpeg.") ||
            lower.contains(".sw.") ||
            lower.endsWith(".sw")
    }

    fun classifyVideoFormat(
        format: String,
        mimeType: String,
        requires10Bit: Boolean,
        hdrFormat: HdrFormat?,
        decoders: List<VideoDecoderCapability>,
        supportedHdrFormats: Set<HdrFormat>,
    ): FormatSupportEntry {
        if (decoders.isEmpty()) {
            return FormatSupportEntry(
                format = format,
                mimeType = mimeType,
                status = CapabilitySupportStatus.NOT_VERIFIED,
                detail = "no_codec_inventory_probed",
            )
        }
        val normMime = mimeType.trim().lowercase()
        val matching = decoders.filter { it.mimeType.trim().lowercase() == normMime }
        if (matching.isEmpty()) {
            return FormatSupportEntry(
                format = format,
                mimeType = mimeType,
                status = CapabilitySupportStatus.UNSUPPORTED,
                detail = "no_matching_decoder",
            )
        }
        if (hdrFormat != null && hdrFormat !in supportedHdrFormats) {
            return FormatSupportEntry(
                format = format,
                mimeType = mimeType,
                status = CapabilitySupportStatus.UNSUPPORTED,
                detail = "display_hdr_unsupported:${hdrFormat.name}",
            )
        }
        val eligible = if (requires10Bit) matching.filter { it.supports10Bit } else matching
        if (eligible.isEmpty()) {
            return FormatSupportEntry(
                format = format,
                mimeType = mimeType,
                status = CapabilitySupportStatus.UNSUPPORTED,
                detail = "10bit_profile_unavailable",
            )
        }
        val hw = eligible.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
        if (hw != null) {
            return FormatSupportEntry(
                format = format,
                mimeType = mimeType,
                status = CapabilitySupportStatus.SUPPORTED_HARDWARE_DECODE,
                decoderName = hw.name,
            )
        }
        val sw = eligible.first()
        return FormatSupportEntry(
            format = format,
            mimeType = mimeType,
            status = CapabilitySupportStatus.SUPPORTED_SOFTWARE_DECODE,
            decoderName = sw.name,
        )
    }

    fun classifyAudioFormat(
        format: String,
        mimeType: String,
        isAtmos: Boolean,
        audio: AudioCapabilitySnapshot,
        audioDecoders: List<AudioDecoderCapability>,
        ffmpegExtensionAvailable: Boolean,
        ffmpegSupportedMimes: Set<String>,
    ): FormatSupportEntry {
        val normMime = mimeType.trim().lowercase()
        val passthrough = audio.passthroughByMime[normMime] == true

        if (isAtmos) {
            return when {
                passthrough && audio.activeRoute?.isHdmi == true -> FormatSupportEntry(
                    format = format,
                    mimeType = mimeType,
                    status = CapabilitySupportStatus.SUPPORTED_PASSTHROUGH,
                    detail = "atmos_hdmi_passthrough",
                )
                audio.atmosMode == AtmosOutputMode.DEVICE_PROCESSING -> FormatSupportEntry(
                    format = format,
                    mimeType = mimeType,
                    status = CapabilitySupportStatus.SUPPORTED_DEVICE_PROCESSING,
                    detail = "atmos_device_processing",
                )
                else -> FormatSupportEntry(
                    format = format,
                    mimeType = mimeType,
                    status = if (audio.supportedEncodings.isEmpty() && audioDecoders.isEmpty()) {
                        CapabilitySupportStatus.NOT_VERIFIED
                    } else {
                        CapabilitySupportStatus.UNSUPPORTED
                    },
                    detail = "atmos_output_unavailable",
                )
            }
        }

        if (passthrough) {
            return FormatSupportEntry(
                format = format,
                mimeType = mimeType,
                status = CapabilitySupportStatus.SUPPORTED_PASSTHROUGH,
                detail = "sink_passthrough",
            )
        }

        val matchingDecoders = audioDecoders.filter { it.mimeType.trim().lowercase() == normMime }
        if (matchingDecoders.isNotEmpty()) {
            val hw = matchingDecoders.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
            return if (hw != null) {
                FormatSupportEntry(
                    format = format,
                    mimeType = mimeType,
                    status = CapabilitySupportStatus.SUPPORTED_HARDWARE_DECODE,
                    decoderName = hw.name,
                )
            } else {
                FormatSupportEntry(
                    format = format,
                    mimeType = mimeType,
                    status = CapabilitySupportStatus.SUPPORTED_SOFTWARE_DECODE,
                    decoderName = matchingDecoders.first().name,
                )
            }
        }

        // Only report FFmpeg extension support when the MIME was actually confirmed at runtime.
        if (ffmpegExtensionAvailable && ffmpegSupportedMimes.any { it.equals(normMime, ignoreCase = true) }) {
            return FormatSupportEntry(
                format = format,
                mimeType = mimeType,
                status = CapabilitySupportStatus.SUPPORTED_CANDIDATE_EXTENSION,
                decoderName = "ffmpeg_extension",
                detail = "registered_ffmpeg_mime_not_hardware_verified",
            )
        }

        return FormatSupportEntry(
            format = format,
            mimeType = mimeType,
            status = if (audio.supportedEncodings.isEmpty() && audioDecoders.isEmpty()) {
                CapabilitySupportStatus.NOT_VERIFIED
            } else {
                CapabilitySupportStatus.UNSUPPORTED
            },
            detail = "no_confirmed_decoder_or_passthrough",
        )
    }

    fun resolveAtmosMode(
        eac3JocSupported: Boolean,
        trueHdSupported: Boolean,
        activeRouteIsHdmi: Boolean,
        deviceSideProcessingReported: Boolean,
    ): AtmosOutputMode = when {
        (eac3JocSupported || trueHdSupported) && activeRouteIsHdmi -> AtmosOutputMode.PASSTHROUGH
        deviceSideProcessingReported -> AtmosOutputMode.DEVICE_PROCESSING
        else -> AtmosOutputMode.UNSUPPORTED
    }
}
