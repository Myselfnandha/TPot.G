package com.tgpowersuite.app.tv.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import java.io.Closeable

/**
 * Phase 14.2 — Read-only Android TV device capability probe.
 *
 * Inspects Android platform APIs (`MediaCodecList`, `Display.getHdrCapabilities()`,
 * `AudioManager`, `AudioCapabilities`, and registered Media3 FFmpeg library support)
 * without altering playback behavior, track selection, or decoder configuration.
 *
 * Note: API-reported capabilities remain `hardwareVerified = false` until confirmed
 * on physical Android TV hardware with actual media streams.
 */
@UnstableApi
class DeviceCapabilityProbe(private val context: Context) {

    private val candidateAudioMimes = listOf(
        MimeTypes.AUDIO_AAC,
        MimeTypes.AUDIO_AC3,
        MimeTypes.AUDIO_E_AC3,
        MimeTypes.AUDIO_E_AC3_JOC,
        MimeTypes.AUDIO_TRUEHD,
        MimeTypes.AUDIO_DTS,
        MimeTypes.AUDIO_DTS_HD,
        MimeTypes.AUDIO_DTS_EXPRESS,
        MimeTypes.AUDIO_FLAC,
        MimeTypes.AUDIO_OPUS,
        MimeTypes.AUDIO_MPEG,
    )

    fun probe(): PlaybackCapabilities {
        val deviceInfo = DeviceRuntimeInfo(
            apiLevel = Build.VERSION.SDK_INT,
            buildDisplay = Build.DISPLAY.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
        )

        val videoDecoders = mutableListOf<VideoDecoderCapability>()
        val audioDecoders = mutableListOf<AudioDecoderCapability>()
        val dvProfiles = mutableListOf<Int>()

        runCatching {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            for (info in codecList.codecInfos) {
                if (info.isEncoder) continue
                val isSwFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    false
                }
                val isSw = PlaybackCapabilityClassifier.isSoftwareDecoderName(info.name, isSwFlag)
                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated && !isSw
                } else {
                    !isSw
                }
                for (type in info.supportedTypes) {
                    val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull() ?: continue
                    if (type.startsWith("video/", ignoreCase = true)) {
                        val vc = caps.videoCapabilities
                        val profileLevels = caps.profileLevels.orEmpty()
                        val profiles = profileLevels.map { it.profile }.distinct()
                        val levels = profileLevels.map { it.level }.distinct()
                        if (type.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
                            dvProfiles.addAll(profiles)
                        }
                        val supports10Bit = has10BitProfile(type, profiles)
                        videoDecoders += VideoDecoderCapability(
                            name = info.name,
                            mimeType = type,
                            isHardwareAccelerated = isHw,
                            isSoftwareOnly = isSw,
                            maxWidth = vc?.supportedWidths?.upper ?: 0,
                            maxHeight = vc?.supportedHeights?.upper ?: 0,
                            maxFrameRate = vc?.supportedFrameRates?.upper?.toDouble() ?: 0.0,
                            profiles = profiles,
                            levels = levels,
                            supports10Bit = supports10Bit,
                        )
                    } else if (type.startsWith("audio/", ignoreCase = true)) {
                        val ac = caps.audioCapabilities
                        audioDecoders += AudioDecoderCapability(
                            name = info.name,
                            mimeType = type,
                            isHardwareAccelerated = isHw,
                            isSoftwareOnly = isSw,
                            maxChannelCount = ac?.maxInputChannelCount ?: 0,
                        )
                    }
                }
            }
        }

        val supportedHdrFormats = probeDisplayHdrFormats()
        val audioSnapshot = probeAudioCapabilities()
        val (ffmpegAvail, ffmpegMimes) = probeFfmpegExtension()

        return PlaybackCapabilities(
            deviceInfo = deviceInfo,
            videoDecoders = videoDecoders,
            audioDecoders = audioDecoders,
            supportedHdrFormats = supportedHdrFormats,
            dolbyVisionProfiles = dvProfiles.distinct().sorted(),
            audio = audioSnapshot,
            ffmpegExtensionAvailable = ffmpegAvail,
            ffmpegExtensionAbis = if (ffmpegAvail) listOf("armeabi-v7a", "arm64-v8a") else emptyList(),
            ffmpegExtensionMimeTypes = ffmpegMimes,
            observedAtMonotonicMs = SystemClock.elapsedRealtime(),
            hardwareVerified = false,
        )
    }

    /**
     * Registers display and audio-route change listeners so the caller can refresh
     * the read-only capability snapshot without recreating ExoPlayer.
     */
    fun registerListeners(onChanged: (PlaybackCapabilities) -> Unit): Closeable {
        val handler = Handler(Looper.getMainLooper())
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = onChanged(probe())
            override fun onDisplayRemoved(displayId: Int) = onChanged(probe())
            override fun onDisplayChanged(displayId: Int) = onChanged(probe())
        }
        val audioCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onChanged(probe())
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onChanged(probe())
        }

        runCatching { displayManager?.registerDisplayListener(displayListener, handler) }
        runCatching { audioManager?.registerAudioDeviceCallback(audioCallback, handler) }

        return Closeable {
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
            runCatching { audioManager?.unregisterAudioDeviceCallback(audioCallback) }
        }
    }

    @Suppress("DEPRECATION")
    private fun probeDisplayHdrFormats(): Set<HdrFormat> {
        val result = mutableSetOf<HdrFormat>()
        runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return@runCatching
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching
            val hdrTypes = display.hdrCapabilities?.supportedHdrTypes ?: return@runCatching
            for (t in hdrTypes) {
                when (t) {
                    Display.HdrCapabilities.HDR_TYPE_HDR10 -> result += HdrFormat.HDR10
                    Display.HdrCapabilities.HDR_TYPE_HLG -> result += HdrFormat.HLG
                    Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> result += HdrFormat.DOLBY_VISION
                    Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> result += HdrFormat.HDR10_PLUS
                }
            }
        }
        return result
    }

    private fun probeAudioCapabilities(): AudioCapabilitySnapshot {
        val encodings = mutableSetOf<Int>()
        var maxChannels = 0
        var activeRoute: AudioRouteInfo? = null

        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val outputs = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            val preferred = outputs.firstOrNull { isHdmiDevice(it.type) }
                ?: outputs.firstOrNull { isBluetoothDevice(it.type) }
                ?: outputs.firstOrNull()
            for (dev in outputs) {
                encodings.addAll(dev.encodings.toList())
                dev.channelCounts.maxOrNull()?.let { if (it > maxChannels) maxChannels = it }
            }
            if (preferred != null) {
                activeRoute = AudioRouteInfo(
                    deviceType = preferred.type,
                    deviceTypeName = audioDeviceTypeName(preferred.type),
                    productName = preferred.productName?.toString().orEmpty(),
                    isHdmi = isHdmiDevice(preferred.type),
                    isBluetooth = isBluetoothDevice(preferred.type),
                    channelCounts = preferred.channelCounts.toList(),
                    encodings = preferred.encodings.toList(),
                )
            }
        }

        val media3Caps = runCatching { AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null) }.getOrNull()
        if (media3Caps != null && media3Caps.maxChannelCount > maxChannels) {
            maxChannels = media3Caps.maxChannelCount
        }

        val passthrough = mutableMapOf<String, Boolean>()
        passthrough[MimeTypes.AUDIO_AC3] = encodings.contains(AudioFormat.ENCODING_AC3) ||
            (media3Caps?.supportsEncoding(AudioFormat.ENCODING_AC3) == true)
        passthrough[MimeTypes.AUDIO_E_AC3] = encodings.contains(AudioFormat.ENCODING_E_AC3) ||
            (media3Caps?.supportsEncoding(AudioFormat.ENCODING_E_AC3) == true)
        passthrough[MimeTypes.AUDIO_E_AC3_JOC] = encodings.contains(AudioFormat.ENCODING_E_AC3_JOC) ||
            (media3Caps?.supportsEncoding(AudioFormat.ENCODING_E_AC3_JOC) == true)
        passthrough[MimeTypes.AUDIO_TRUEHD] = encodings.contains(AudioFormat.ENCODING_DOLBY_TRUEHD) ||
            (media3Caps?.supportsEncoding(AudioFormat.ENCODING_DOLBY_TRUEHD) == true)
        passthrough[MimeTypes.AUDIO_DTS] = encodings.contains(AudioFormat.ENCODING_DTS) ||
            (media3Caps?.supportsEncoding(AudioFormat.ENCODING_DTS) == true)
        passthrough[MimeTypes.AUDIO_DTS_HD] = encodings.contains(AudioFormat.ENCODING_DTS_HD) ||
            (media3Caps?.supportsEncoding(AudioFormat.ENCODING_DTS_HD) == true)

        val atmosMode = PlaybackCapabilityClassifier.resolveAtmosMode(
            eac3JocSupported = passthrough[MimeTypes.AUDIO_E_AC3_JOC] == true,
            trueHdSupported = passthrough[MimeTypes.AUDIO_TRUEHD] == true,
            activeRouteIsHdmi = activeRoute?.isHdmi == true,
            deviceSideProcessingReported = false,
        )

        return AudioCapabilitySnapshot(
            supportedEncodings = encodings,
            maxChannelCount = maxChannels,
            passthroughByMime = passthrough,
            activeRoute = activeRoute,
            atmosMode = atmosMode,
        )
    }

    /**
     * Reflectively checks `FfmpegLibrary.isAvailable()` and `supportsFormat(mime)` so we
     * never assume an audio codec is supported merely because the FFmpeg AAR is bundled.
     */
    private fun probeFfmpegExtension(): Pair<Boolean, Set<String>> = runCatching<Pair<Boolean, Set<String>>> {
        val cls = Class.forName("androidx.media3.decoder.ffmpeg.FfmpegLibrary")
        val isAvail = cls.getMethod("isAvailable").invoke(null) as? Boolean ?: false
        if (!isAvail) return@runCatching false to emptySet<String>()
        val supportsMethod = cls.getMethod("supportsFormat", String::class.java)
        val supported = mutableSetOf<String>()
        for (mime in candidateAudioMimes) {
            val ok = runCatching { supportsMethod.invoke(null, mime) as? Boolean ?: false }.getOrDefault(false)
            if (ok) supported += mime
        }
        true to supported.toSet()
    }.getOrDefault(false to emptySet<String>())

    private fun has10BitProfile(mime: String, profiles: List<Int>): Boolean = when {
        mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) ->
            profiles.any {
                it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
            }
        mime.equals(MimeTypes.VIDEO_VP9, ignoreCase = true) ->
            profiles.any {
                it == MediaCodecInfo.CodecProfileLevel.VP9Profile2 ||
                    it == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        it == MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus)
            }
        mime.equals(MimeTypes.VIDEO_AV1, ignoreCase = true) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            profiles.any {
                it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 ||
                    it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10 ||
                    it == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus
            }
        mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) -> true
        else -> false
    }

    private fun isHdmiDevice(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_HDMI ||
            type == AudioDeviceInfo.TYPE_HDMI_ARC ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_HDMI_EARC)

    private fun isBluetoothDevice(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    private fun audioDeviceTypeName(type: Int): String = when {
        type == AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        type == AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI_EARC"
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        type == AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        else -> "TYPE_$type"
    }
}
