package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackCapabilitiesTest {

    private val baseDevice = DeviceRuntimeInfo(
        apiLevel = 28,
        buildDisplay = "test-build",
        manufacturer = "TestTV",
        model = "ModelX",
        supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
    )

    @Test
    fun softwareDecoderNameFallbackWorksOnPreApi29() {
        assertTrue(PlaybackCapabilityClassifier.isSoftwareDecoderName("c2.android.hevc.decoder", isSoftwareOnlyFlag = false))
        assertTrue(PlaybackCapabilityClassifier.isSoftwareDecoderName("OMX.google.h264.decoder", isSoftwareOnlyFlag = false))
        assertTrue(PlaybackCapabilityClassifier.isSoftwareDecoderName("OMX.ffmpeg.ac3.decoder", isSoftwareOnlyFlag = false))
        assertFalse(PlaybackCapabilityClassifier.isSoftwareDecoderName("c2.amlogic.hevc.decoder", isSoftwareOnlyFlag = false))
        assertTrue(PlaybackCapabilityClassifier.isSoftwareDecoderName("custom.hw.decoder", isSoftwareOnlyFlag = true))
    }

    @Test
    fun videoClassificationDistinguishesHwSw10BitAndDisplayHdr() {
        val decoders = listOf(
            VideoDecoderCapability(
                name = "c2.vendor.hevc.decoder",
                mimeType = "video/hevc",
                isHardwareAccelerated = true,
                isSoftwareOnly = false,
                maxWidth = 3840,
                maxHeight = 2160,
                supports10Bit = true,
            ),
            VideoDecoderCapability(
                name = "c2.android.av1.decoder",
                mimeType = "video/av01",
                isHardwareAccelerated = false,
                isSoftwareOnly = true,
                maxWidth = 1920,
                maxHeight = 1080,
                supports10Bit = false,
            ),
        )

        val hdr10Ok = PlaybackCapabilityClassifier.classifyVideoFormat(
            format = "HEVC Main 10 HDR10",
            mimeType = "video/hevc",
            requires10Bit = true,
            hdrFormat = HdrFormat.HDR10,
            decoders = decoders,
            supportedHdrFormats = setOf(HdrFormat.HDR10, HdrFormat.HLG),
        )
        assertEquals(CapabilitySupportStatus.SUPPORTED_HARDWARE_DECODE, hdr10Ok.status)
        assertEquals("c2.vendor.hevc.decoder", hdr10Ok.decoderName)

        // Decoder supports HDR10 but display does not -> UNSUPPORTED.
        val dvDisplayMissing = PlaybackCapabilityClassifier.classifyVideoFormat(
            format = "HEVC DV",
            mimeType = "video/hevc",
            requires10Bit = true,
            hdrFormat = HdrFormat.DOLBY_VISION,
            decoders = decoders,
            supportedHdrFormats = setOf(HdrFormat.HDR10),
        )
        assertEquals(CapabilitySupportStatus.UNSUPPORTED, dvDisplayMissing.status)
        assertEquals("display_hdr_unsupported:DOLBY_VISION", dvDisplayMissing.detail)

        val av1Sw = PlaybackCapabilityClassifier.classifyVideoFormat(
            format = "AV1 8-bit",
            mimeType = "video/av01",
            requires10Bit = false,
            hdrFormat = null,
            decoders = decoders,
            supportedHdrFormats = emptySet(),
        )
        assertEquals(CapabilitySupportStatus.SUPPORTED_SOFTWARE_DECODE, av1Sw.status)

        // Empty codec inventory -> NOT_VERIFIED (never falsely claims UNSUPPORTED).
        val unprobed = PlaybackCapabilityClassifier.classifyVideoFormat(
            format = "HEVC",
            mimeType = "video/hevc",
            requires10Bit = false,
            hdrFormat = null,
            decoders = emptyList(),
            supportedHdrFormats = emptySet(),
        )
        assertEquals(CapabilitySupportStatus.NOT_VERIFIED, unprobed.status)
    }

    @Test
    fun audioDistinguishesAtmosPassthroughDeviceProcessingAndCandidateFfmpeg() {
        val hdmiRoute = AudioRouteInfo(
            deviceType = 9,
            deviceTypeName = "HDMI_EARC",
            productName = "AVR",
            isHdmi = true,
            isBluetooth = false,
        )
        val audioPassthrough = AudioCapabilitySnapshot(
            supportedEncodings = setOf(18),
            maxChannelCount = 8,
            passthroughByMime = mapOf("audio/eac3-joc" to true, "audio/ac3" to true),
            activeRoute = hdmiRoute,
            atmosMode = AtmosOutputMode.PASSTHROUGH,
        )

        val atmosPt = PlaybackCapabilityClassifier.classifyAudioFormat(
            format = "E-AC-3 JOC Atmos",
            mimeType = "audio/eac3-joc",
            isAtmos = true,
            audio = audioPassthrough,
            audioDecoders = emptyList(),
            ffmpegExtensionAvailable = false,
            ffmpegSupportedMimes = emptySet(),
        )
        assertEquals(CapabilitySupportStatus.SUPPORTED_PASSTHROUGH, atmosPt.status)

        val audioProc = audioPassthrough.copy(
            passthroughByMime = emptyMap(),
            activeRoute = hdmiRoute.copy(isHdmi = false),
            atmosMode = AtmosOutputMode.DEVICE_PROCESSING,
        )
        val atmosProc = PlaybackCapabilityClassifier.classifyAudioFormat(
            format = "E-AC-3 JOC Atmos",
            mimeType = "audio/eac3-joc",
            isAtmos = true,
            audio = audioProc,
            audioDecoders = emptyList(),
            ffmpegExtensionAvailable = false,
            ffmpegSupportedMimes = emptySet(),
        )
        assertEquals(CapabilitySupportStatus.SUPPORTED_DEVICE_PROCESSING, atmosProc.status)

        // FFmpeg only yields candidate status when MIME is actually registered at runtime.
        val ffmpegConfirmed = PlaybackCapabilityClassifier.classifyAudioFormat(
            format = "DTS",
            mimeType = "audio/vnd.dts",
            isAtmos = false,
            audio = AudioCapabilitySnapshot(supportedEncodings = setOf(2)),
            audioDecoders = emptyList(),
            ffmpegExtensionAvailable = true,
            ffmpegSupportedMimes = setOf("audio/vnd.dts"),
        )
        assertEquals(CapabilitySupportStatus.SUPPORTED_CANDIDATE_EXTENSION, ffmpegConfirmed.status)

        val ffmpegUnconfirmed = PlaybackCapabilityClassifier.classifyAudioFormat(
            format = "TrueHD",
            mimeType = "audio/true-hd",
            isAtmos = false,
            audio = AudioCapabilitySnapshot(supportedEncodings = setOf(2)),
            audioDecoders = emptyList(),
            ffmpegExtensionAvailable = true,
            ffmpegSupportedMimes = setOf("audio/vnd.dts"),
        )
        assertEquals(CapabilitySupportStatus.UNSUPPORTED, ffmpegUnconfirmed.status)
    }

    @Test
    fun immutableActiveSelectionAndSanitizedJsonPreserveHardwareVerifiedFalse() {
        val initial = PlaybackCapabilities(
            deviceInfo = baseDevice,
            videoDecoders = listOf(
                VideoDecoderCapability(
                    name = "c2.vendor.h264.decoder",
                    mimeType = "video/avc",
                    isHardwareAccelerated = true,
                    isSoftwareOnly = false,
                ),
            ),
            supportedHdrFormats = setOf(HdrFormat.HDR10),
            ffmpegExtensionAvailable = false,
            observedAtMonotonicMs = 1_234L,
            hardwareVerified = false,
        )

        val updated = initial
            .withActiveVideoDecoder("c2.vendor.h264.decoder")
            .withActiveAudioDecoder("c2.android.aac.decoder", isPassthrough = false, outputEncoding = "PCM_16BIT")

        assertNull(initial.activeSelection.videoDecoderName)
        assertEquals("c2.vendor.h264.decoder", updated.activeSelection.videoDecoderName)
        assertEquals(true, updated.activeSelection.isVideoHardware)
        assertEquals("c2.android.aac.decoder", updated.activeSelection.audioDecoderName)
        assertEquals(false, updated.activeSelection.isAudioPassthrough)

        val json = updated.toSanitizedJson()
        assertFalse(json.getBoolean("hardware_verified"))
        assertEquals(28, json.getJSONObject("device").getInt("api_level"))
        val raw = json.toString()
        assertFalse(raw.contains("X-Core-Token"))
        assertFalse(raw.contains("file_reference"))
    }
}
