package com.tgpowersuite.app.tv.player

import kotlin.math.roundToInt

/**
 * Explicit Phase 14.3 format compatibility states.
 *
 * Never inferred from file names or extensions alone; always derived from
 * source Format metadata + device-reported [PlaybackCapabilities].
 */
enum class FormatCompatibilityState {
    NATIVE_HARDWARE,
    SOFTWARE_FALLBACK,
    AUDIO_PASSTHROUGH,
    PCM_DECODE,
    DEVICE_PROCESSING,
    UNSUPPORTED,
    NOT_VERIFIED,
}

data class VideoFormatDescriptor(
    val mimeType: String,
    val codecs: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val frameRate: Double = 0.0,
    val bitDepth: Int = 8,
    val chromaFormat: String? = null,
    val hdrFormat: HdrFormat? = null,
    val dolbyVisionProfile: Int? = null,
    val profile: Int? = null,
    val level: Int? = null,
)

data class AudioFormatDescriptor(
    val mimeType: String,
    val codecs: String? = null,
    val channelCount: Int = 0,
    val channelLayout: String? = null,
    val sampleRateHz: Int = 0,
    val isAtmos: Boolean = false,
)

data class VideoCompatibilityResult(
    val state: FormatCompatibilityState,
    val decoderName: String? = null,
    val hdrStatus: String = "SDR",
    val isDolbyVisionNative: Boolean = false,
    val fallbackReason: String? = null,
    val detail: String? = null,
)

data class AudioCompatibilityResult(
    val state: FormatCompatibilityState,
    val decoderName: String? = null,
    val sourceChannelLayout: String = "Unknown",
    val outputChannelLayout: String = "Unknown",
    val passthroughActive: Boolean = false,
    val atmosPreserved: Boolean = false,
    val downmixRequired: Boolean = false,
    val fallbackReason: String? = null,
    val detail: String? = null,
)

data class PlaybackDiagnosticsSnapshot(
    val container: String? = null,
    val videoCodecProfile: String? = null,
    val bitDepth: Int? = null,
    val resolutionFps: String? = null,
    val videoDecoderName: String? = null,
    val videoDecoderStatus: String = "NOT_VERIFIED",
    val hdrStatus: String = "SDR",
    val audioCodec: String? = null,
    val sourceChannelLayout: String = "Unknown",
    val outputChannelLayout: String = "Unknown",
    val passthroughStatus: String = "NOT_VERIFIED",
    val atmosStatus: String = "NONE",
    val fallbackReason: String? = null,
) {
    /**
     * Compact single-line HUD summary that never advertises unverified or
     * unsupported HDR/Dolby Vision/Atmos as active.
     */
    fun toCompactSummary(): String = buildList {
        resolutionFps?.takeIf { it.isNotBlank() }?.let { add(it) }
        videoCodecProfile?.takeIf { it.isNotBlank() }?.let { add(it) }
        bitDepth?.takeIf { it > 0 }?.let { add("${it}-bit") }
        add(videoDecoderStatus)
        if (hdrStatus != "SDR") add(hdrStatus)
        audioCodec?.takeIf { it.isNotBlank() }?.let { add(it) }
        if (sourceChannelLayout != "Unknown") {
            val ch = if (outputChannelLayout != "Unknown" && outputChannelLayout != sourceChannelLayout) {
                "$sourceChannelLayout→$outputChannelLayout"
            } else {
                sourceChannelLayout
            }
            add(ch)
        }
        if (passthroughStatus == "AUDIO_PASSTHROUGH") add("PASSTHROUGH")
        if (atmosStatus == "PASSTHROUGH") add("ATMOS")
        fallbackReason?.takeIf { it.isNotBlank() }?.let { add("fb:$it") }
    }.joinToString(" · ")
}

/**
 * Phase 14.3 — Central format-aware video, HDR, Dolby Vision, audio, and
 * multichannel compatibility resolver.
 *
 * Pure Kotlin (no Android framework dependencies) so all classification logic
 * is deterministically testable with synthetic capability fixtures.
 */
object FormatCompatibilityResolver {

    fun formatChannelLayout(channelCount: Int): String = when {
        channelCount <= 0 -> "Unknown"
        channelCount == 1 -> "Mono"
        channelCount == 2 -> "Stereo"
        channelCount == 3 -> "2.1"
        channelCount == 6 -> "5.1"
        channelCount == 8 -> "7.1"
        else -> "${channelCount}ch"
    }

    fun resolveVideo(
        source: VideoFormatDescriptor,
        capabilities: PlaybackCapabilities,
    ): VideoCompatibilityResult {
        val normMime = source.mimeType.trim().lowercase()
        if (normMime.isBlank() || capabilities.videoDecoders.isEmpty()) {
            return VideoCompatibilityResult(
                state = FormatCompatibilityState.NOT_VERIFIED,
                hdrStatus = if (source.hdrFormat != null) "${source.hdrFormat.name} (NOT_VERIFIED)" else "SDR",
                detail = if (normMime.isBlank()) "missing_mime" else "no_codec_inventory_probed",
            )
        }

        val matching = capabilities.videoDecoders.filter {
            it.mimeType.trim().lowercase() == normMime
        }

        // Dolby Vision requires both a DV-capable decoder AND display DV support for native output.
        val isDvSource = source.hdrFormat == HdrFormat.DOLBY_VISION || normMime == "video/dolby-vision"
        if (isDvSource) {
            val displayDv = HdrFormat.DOLBY_VISION in capabilities.supportedHdrFormats
            val profileOk = source.dolbyVisionProfile == null ||
                capabilities.dolbyVisionProfiles.isEmpty() ||
                source.dolbyVisionProfile in capabilities.dolbyVisionProfiles
            val dvHw = matching.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
            if (dvHw != null && displayDv && profileOk) {
                return VideoCompatibilityResult(
                    state = FormatCompatibilityState.NATIVE_HARDWARE,
                    decoderName = dvHw.name,
                    hdrStatus = "DOLBY_VISION",
                    isDolbyVisionNative = true,
                    detail = "native_dv_decoder_and_display",
                )
            }
            // Check base-layer HEVC/HDR10 fallback when native DV is unavailable.
            val hevcDecoders = capabilities.videoDecoders.filter {
                it.mimeType.trim().lowercase() == "video/hevc" && it.supports10Bit
            }
            val hevcHw = hevcDecoders.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
            val fallbackReason = when {
                dvHw == null -> "dv_decoder_unavailable"
                !displayDv -> "display_dv_unsupported"
                else -> "dv_profile_unsupported"
            }
            if (hevcHw != null) {
                val baseHdr = if (HdrFormat.HDR10 in capabilities.supportedHdrFormats) "HDR10_FALLBACK" else "SDR_FALLBACK"
                return VideoCompatibilityResult(
                    state = FormatCompatibilityState.NATIVE_HARDWARE,
                    decoderName = hevcHw.name,
                    hdrStatus = baseHdr,
                    isDolbyVisionNative = false,
                    fallbackReason = fallbackReason,
                    detail = "dv_base_layer_fallback",
                )
            }
            return VideoCompatibilityResult(
                state = FormatCompatibilityState.UNSUPPORTED,
                hdrStatus = "DOLBY_VISION (UNSUPPORTED)",
                isDolbyVisionNative = false,
                fallbackReason = fallbackReason,
                detail = "no_dv_or_hevc_fallback",
            )
        }

        if (matching.isEmpty()) {
            return VideoCompatibilityResult(
                state = FormatCompatibilityState.UNSUPPORTED,
                hdrStatus = source.hdrFormat?.let { "${it.name} (UNSUPPORTED)" } ?: "SDR",
                fallbackReason = "no_matching_decoder",
                detail = "no_decoder_for_mime:$normMime",
            )
        }

        // Verify display HDR support before claiming HDR output is active.
        val hdrStatus = when (val hdr = source.hdrFormat) {
            null -> "SDR"
            else -> if (hdr in capabilities.supportedHdrFormats) {
                hdr.name
            } else {
                "${hdr.name} (UNSUPPORTED)"
            }
        }
        val hdrUnsupported = source.hdrFormat != null && source.hdrFormat !in capabilities.supportedHdrFormats

        val requires10Bit = source.bitDepth >= 10
        val bitDepthOk = if (requires10Bit) matching.filter { it.supports10Bit } else matching
        if (bitDepthOk.isEmpty()) {
            return VideoCompatibilityResult(
                state = FormatCompatibilityState.UNSUPPORTED,
                hdrStatus = hdrStatus,
                fallbackReason = "10bit_profile_unavailable",
                detail = "requires_${source.bitDepth}bit",
            )
        }

        val profileOk = if (source.profile != null) {
            bitDepthOk.filter { it.profiles.isEmpty() || source.profile in it.profiles }
                .ifEmpty { return VideoCompatibilityResult(
                    state = FormatCompatibilityState.UNSUPPORTED,
                    hdrStatus = hdrStatus,
                    fallbackReason = "profile_unsupported",
                    detail = "profile_${source.profile}_unavailable",
                ) }
        } else {
            bitDepthOk
        }

        val resOk = profileOk.filter { dec ->
            val wOk = dec.maxWidth <= 0 || source.width <= 0 || source.width <= dec.maxWidth
            val hOk = dec.maxHeight <= 0 || source.height <= 0 || source.height <= dec.maxHeight
            val fpsOk = dec.maxFrameRate <= 0.0 || source.frameRate <= 0.0 || source.frameRate <= dec.maxFrameRate + 1.0
            wOk && hOk && fpsOk
        }
        val candidates = resOk.ifEmpty {
            return VideoCompatibilityResult(
                state = FormatCompatibilityState.UNSUPPORTED,
                hdrStatus = hdrStatus,
                fallbackReason = "resolution_or_fps_exceeds_decoder",
                detail = "${source.width}x${source.height}@${source.frameRate.roundToInt()}",
            )
        }

        val is4k10Bit = source.width >= 3840 && source.bitDepth >= 10
        val hw = candidates.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
        if (hw != null) {
            return VideoCompatibilityResult(
                state = FormatCompatibilityState.NATIVE_HARDWARE,
                decoderName = hw.name,
                hdrStatus = hdrStatus,
                fallbackReason = if (hdrUnsupported) "display_hdr_unsupported" else null,
                detail = if (hdrUnsupported) "decoder_ok_display_mismatch" else "hw_profile_matched",
            )
        }

        val sw = candidates.first()
        val swReason = when {
            is4k10Bit -> "4k_10bit_sw_not_recommended"
            hdrUnsupported -> "display_hdr_unsupported"
            else -> "no_hw_decoder"
        }
        return VideoCompatibilityResult(
            state = FormatCompatibilityState.SOFTWARE_FALLBACK,
            decoderName = sw.name,
            hdrStatus = hdrStatus,
            fallbackReason = swReason,
            detail = "software_decode",
        )
    }

    fun resolveAudio(
        source: AudioFormatDescriptor,
        capabilities: PlaybackCapabilities,
    ): AudioCompatibilityResult {
        val normMime = source.mimeType.trim().lowercase()
        val sourceLayout = source.channelLayout?.takeIf { it.isNotBlank() }
            ?: formatChannelLayout(source.channelCount)
        val sinkMaxCh = capabilities.audio.maxChannelCount
        val downmixRequired = source.channelCount > 0 && sinkMaxCh > 0 && source.channelCount > sinkMaxCh
        val outputLayout = when {
            source.channelCount <= 0 -> "Unknown"
            sinkMaxCh <= 0 -> sourceLayout
            downmixRequired -> formatChannelLayout(sinkMaxCh)
            else -> sourceLayout
        }

        if (normMime.isBlank() ||
            (capabilities.audio.supportedEncodings.isEmpty() && capabilities.audioDecoders.isEmpty() && !capabilities.ffmpegExtensionAvailable)
        ) {
            return AudioCompatibilityResult(
                state = FormatCompatibilityState.NOT_VERIFIED,
                sourceChannelLayout = sourceLayout,
                outputChannelLayout = outputLayout,
                downmixRequired = downmixRequired,
                detail = if (normMime.isBlank()) "missing_mime" else "no_audio_inventory_probed",
            )
        }

        val passthroughSupported = capabilities.audio.passthroughByMime[normMime] == true &&
            capabilities.audio.activeRoute?.isHdmi == true

        // Atmos: never advertise Atmos if the active path loses spatial metadata.
        if (source.isAtmos) {
            if (passthroughSupported) {
                return AudioCompatibilityResult(
                    state = FormatCompatibilityState.AUDIO_PASSTHROUGH,
                    sourceChannelLayout = sourceLayout,
                    outputChannelLayout = sourceLayout,
                    passthroughActive = true,
                    atmosPreserved = true,
                    downmixRequired = false,
                    detail = "atmos_hdmi_passthrough",
                )
            }
            if (capabilities.audio.atmosMode == AtmosOutputMode.DEVICE_PROCESSING) {
                return AudioCompatibilityResult(
                    state = FormatCompatibilityState.DEVICE_PROCESSING,
                    sourceChannelLayout = sourceLayout,
                    outputChannelLayout = outputLayout,
                    passthroughActive = false,
                    atmosPreserved = false,
                    downmixRequired = downmixRequired,
                    fallbackReason = "atmos_device_processing_not_passthrough",
                    detail = "device_side_atmos_processing",
                )
            }
        }

        if (passthroughSupported) {
            return AudioCompatibilityResult(
                state = FormatCompatibilityState.AUDIO_PASSTHROUGH,
                sourceChannelLayout = sourceLayout,
                outputChannelLayout = sourceLayout,
                passthroughActive = true,
                atmosPreserved = false,
                downmixRequired = false,
                detail = "hdmi_passthrough",
            )
        }

        val matchingDecoders = capabilities.audioDecoders.filter {
            it.mimeType.trim().lowercase() == normMime
        }
        if (matchingDecoders.isNotEmpty()) {
            val hw = matchingDecoders.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }
            val chosen = hw ?: matchingDecoders.first()
            return AudioCompatibilityResult(
                state = if (hw != null) FormatCompatibilityState.PCM_DECODE else FormatCompatibilityState.PCM_DECODE,
                decoderName = chosen.name,
                sourceChannelLayout = sourceLayout,
                outputChannelLayout = outputLayout,
                passthroughActive = false,
                atmosPreserved = false,
                downmixRequired = downmixRequired,
                fallbackReason = when {
                    source.isAtmos -> "atmos_lost_pcm_decode"
                    downmixRequired -> "downmix_${sourceLayout}_to_$outputLayout"
                    hw == null -> "sw_audio_decode"
                    else -> null
                },
                detail = if (hw != null) "hw_pcm_decode" else "sw_pcm_decode",
            )
        }

        // Only use FFmpeg extension when its MIME support was confirmed at runtime.
        if (capabilities.ffmpegExtensionAvailable &&
            capabilities.ffmpegExtensionMimeTypes.any { it.equals(normMime, ignoreCase = true) }
        ) {
            return AudioCompatibilityResult(
                state = FormatCompatibilityState.PCM_DECODE,
                decoderName = "ffmpeg_extension",
                sourceChannelLayout = sourceLayout,
                outputChannelLayout = outputLayout,
                passthroughActive = false,
                atmosPreserved = false,
                downmixRequired = downmixRequired,
                fallbackReason = if (source.isAtmos) "atmos_lost_ffmpeg_decode" else "ffmpeg_extension_decode",
                detail = "confirmed_ffmpeg_mime",
            )
        }

        return AudioCompatibilityResult(
            state = FormatCompatibilityState.UNSUPPORTED,
            sourceChannelLayout = sourceLayout,
            outputChannelLayout = outputLayout,
            passthroughActive = false,
            atmosPreserved = false,
            downmixRequired = downmixRequired,
            fallbackReason = "no_decoder_or_passthrough",
            detail = "no_audio_path:$normMime",
        )
    }

    fun buildDiagnosticsSnapshot(
        container: String?,
        videoFormat: VideoFormatDescriptor?,
        audioFormat: AudioFormatDescriptor?,
        capabilities: PlaybackCapabilities,
    ): PlaybackDiagnosticsSnapshot {
        val videoResult = videoFormat?.let { resolveVideo(it, capabilities) }
        val audioResult = audioFormat?.let { resolveAudio(it, capabilities) }

        val resFps = videoFormat?.let { vf ->
            if (vf.width > 0 && vf.height > 0) {
                if (vf.frameRate > 0.0) "${vf.width}x${vf.height}@${vf.frameRate.roundToInt()}" else "${vf.width}x${vf.height}"
            } else {
                null
            }
        }
        val atmosStatus = when {
            audioFormat?.isAtmos != true -> "NONE"
            audioResult?.atmosPreserved == true -> "PASSTHROUGH"
            audioResult?.state == FormatCompatibilityState.DEVICE_PROCESSING -> "DEVICE_PROCESSING"
            else -> "LOST_OR_UNSUPPORTED"
        }

        return PlaybackDiagnosticsSnapshot(
            container = container,
            videoCodecProfile = videoFormat?.codecs ?: videoFormat?.mimeType?.substringAfter('/'),
            bitDepth = videoFormat?.bitDepth,
            resolutionFps = resFps,
            videoDecoderName = capabilities.activeSelection.videoDecoderName ?: videoResult?.decoderName,
            videoDecoderStatus = videoResult?.state?.name ?: "NOT_VERIFIED",
            hdrStatus = videoResult?.hdrStatus ?: "SDR",
            audioCodec = audioFormat?.codecs ?: audioFormat?.mimeType?.substringAfter('/'),
            sourceChannelLayout = audioResult?.sourceChannelLayout ?: "Unknown",
            outputChannelLayout = audioResult?.outputChannelLayout ?: "Unknown",
            passthroughStatus = if (audioResult?.passthroughActive == true) {
                "AUDIO_PASSTHROUGH"
            } else {
                audioResult?.state?.name ?: "NOT_VERIFIED"
            },
            atmosStatus = atmosStatus,
            fallbackReason = capabilities.activeSelection.fallbackReason
                ?: videoResult?.fallbackReason
                ?: audioResult?.fallbackReason,
        )
    }
}
