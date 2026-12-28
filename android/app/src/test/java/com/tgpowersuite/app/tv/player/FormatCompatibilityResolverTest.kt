package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic capability fixture tests for [FormatCompatibilityResolver].
 * These validate resolver logic on the host JVM — they are NOT physical Android TV tests.
 */
class FormatCompatibilityResolverTest {

    private val baseDevice = DeviceRuntimeInfo(
        apiLevel = 33,
        buildDisplay = "synthetic-tv",
        manufacturer = "Synthetic",
        model = "FixtureBox",
        supportedAbis = listOf("arm64-v8a"),
    )

    private val hdmiRoute = AudioRouteInfo(
        deviceType = 9,
        deviceTypeName = "HDMI_EARC",
        productName = "Synthetic AVR",
        isHdmi = true,
        isBluetooth = false,
        channelCounts = listOf(2, 6, 8),
    )

    private val btRoute = AudioRouteInfo(
        deviceType = 8,
        deviceTypeName = "BLUETOOTH_A2DP",
        productName = "BT Headphones",
        isHdmi = false,
        isBluetooth = true,
        channelCounts = listOf(2),
    )

    @Test
    fun videoHardwareVsSoftwareAnd4k10BitSwWarning() {
        val hwCaps = PlaybackCapabilities(
            deviceInfo = baseDevice,
            videoDecoders = listOf(
                VideoDecoderCapability(
                    name = "c2.vendor.hevc.decoder",
                    mimeType = "video/hevc",
                    isHardwareAccelerated = true,
                    isSoftwareOnly = false,
                    maxWidth = 3840,
                    maxHeight = 2160,
                    maxFrameRate = 60.0,
                    supports10Bit = true,
                ),
            ),
            supportedHdrFormats = setOf(HdrFormat.HDR10, HdrFormat.HLG),
        )
        val hevc4k10 = VideoFormatDescriptor(
            mimeType = "video/hevc",
            codecs = "hvc1.2.4.L150.B0",
            width = 3840,
            height = 2160,
            frameRate = 24.0,
            bitDepth = 10,
            hdrFormat = HdrFormat.HDR10,
        )
        val hwRes = FormatCompatibilityResolver.resolveVideo(hevc4k10, hwCaps)
        assertEquals(FormatCompatibilityState.NATIVE_HARDWARE, hwRes.state)
        assertEquals("HDR10", hwRes.hdrStatus)
        assertNull(hwRes.fallbackReason)

        // Software-only decoder for 4K 10-bit flags SOFTWARE_FALLBACK with explicit warning.
        val swCaps = hwCaps.copy(
            videoDecoders = listOf(
                VideoDecoderCapability(
                    name = "c2.android.hevc.decoder",
                    mimeType = "video/hevc",
                    isHardwareAccelerated = false,
                    isSoftwareOnly = true,
                    maxWidth = 3840,
                    maxHeight = 2160,
                    maxFrameRate = 60.0,
                    supports10Bit = true,
                ),
            ),
        )
        val swRes = FormatCompatibilityResolver.resolveVideo(hevc4k10, swCaps)
        assertEquals(FormatCompatibilityState.SOFTWARE_FALLBACK, swRes.state)
        assertEquals("4k_10bit_sw_not_recommended", swRes.fallbackReason)
    }

    @Test
    fun videoChecksBitDepthResolutionProfileAndHdrDisplayMismatch() {
        val caps = PlaybackCapabilities(
            deviceInfo = baseDevice,
            videoDecoders = listOf(
                VideoDecoderCapability(
                    name = "c2.vendor.vp9.decoder",
                    mimeType = "video/x-vnd.on2.vp9",
                    isHardwareAccelerated = true,
                    isSoftwareOnly = false,
                    maxWidth = 1920,
                    maxHeight = 1080,
                    maxFrameRate = 30.0,
                    profiles = listOf(1),
                    supports10Bit = false,
                ),
            ),
            supportedHdrFormats = emptySet(),
        )

        val need10Bit = FormatCompatibilityResolver.resolveVideo(
            VideoFormatDescriptor(mimeType = "video/x-vnd.on2.vp9", width = 1920, height = 1080, bitDepth = 10),
            caps,
        )
        assertEquals(FormatCompatibilityState.UNSUPPORTED, need10Bit.state)
        assertEquals("10bit_profile_unavailable", need10Bit.fallbackReason)

        val tooLarge = FormatCompatibilityResolver.resolveVideo(
            VideoFormatDescriptor(mimeType = "video/x-vnd.on2.vp9", width = 3840, height = 2160, bitDepth = 8),
            caps,
        )
        assertEquals(FormatCompatibilityState.UNSUPPORTED, tooLarge.state)
        assertEquals("resolution_or_fps_exceeds_decoder", tooLarge.fallbackReason)

        val hdrMismatch = FormatCompatibilityResolver.resolveVideo(
            VideoFormatDescriptor(mimeType = "video/x-vnd.on2.vp9", width = 1920, height = 1080, bitDepth = 8, hdrFormat = HdrFormat.HDR10_PLUS),
            caps,
        )
        assertEquals(FormatCompatibilityState.NATIVE_HARDWARE, hdrMismatch.state)
        assertEquals("HDR10_PLUS (UNSUPPORTED)", hdrMismatch.hdrStatus)
        assertEquals("display_hdr_unsupported", hdrMismatch.fallbackReason)
    }

    @Test
    fun dolbyVisionNativeVsBaseLayerFallbackClassification() {
        val hevcFallback = VideoDecoderCapability(
            name = "c2.vendor.hevc.decoder",
            mimeType = "video/hevc",
            isHardwareAccelerated = true,
            isSoftwareOnly = false,
            supports10Bit = true,
        )
        val dvDecoder = VideoDecoderCapability(
            name = "c2.vendor.dv.decoder",
            mimeType = "video/dolby-vision",
            isHardwareAccelerated = true,
            isSoftwareOnly = false,
            supports10Bit = true,
        )
        val dvSource = VideoFormatDescriptor(
            mimeType = "video/dolby-vision",
            width = 3840,
            height = 2160,
            bitDepth = 10,
            hdrFormat = HdrFormat.DOLBY_VISION,
            dolbyVisionProfile = 8,
        )

        val nativeCaps = PlaybackCapabilities(
            deviceInfo = baseDevice,
            videoDecoders = listOf(dvDecoder, hevcFallback),
            supportedHdrFormats = setOf(HdrFormat.DOLBY_VISION, HdrFormat.HDR10),
            dolbyVisionProfiles = listOf(5, 8),
        )
        val nativeRes = FormatCompatibilityResolver.resolveVideo(dvSource, nativeCaps)
        assertEquals(FormatCompatibilityState.NATIVE_HARDWARE, nativeRes.state)
        assertTrue(nativeRes.isDolbyVisionNative)
        assertEquals("DOLBY_VISION", nativeRes.hdrStatus)

        // Display lacks Dolby Vision -> explicit HDR10 base-layer fallback, never claims DV active.
        val noDisplayDv = nativeCaps.copy(supportedHdrFormats = setOf(HdrFormat.HDR10))
        val fbRes = FormatCompatibilityResolver.resolveVideo(dvSource, noDisplayDv)
        assertFalse(fbRes.isDolbyVisionNative)
        assertEquals("HDR10_FALLBACK", fbRes.hdrStatus)
        assertEquals("display_dv_unsupported", fbRes.fallbackReason)
    }

    @Test
    fun audioPassthroughAtmosMultichannelDownmixAndRouteChange() {
        val atmosSource = AudioFormatDescriptor(
            mimeType = "audio/eac3-joc",
            codecs = "ec+3",
            channelCount = 8,
            sampleRateHz = 48_000,
            isAtmos = true,
        )
        val hdmiCaps = PlaybackCapabilities(
            deviceInfo = baseDevice,
            audio = AudioCapabilitySnapshot(
                supportedEncodings = setOf(18),
                maxChannelCount = 8,
                passthroughByMime = mapOf("audio/eac3-joc" to true, "audio/ac3" to true),
                activeRoute = hdmiRoute,
                atmosMode = AtmosOutputMode.PASSTHROUGH,
            ),
            audioDecoders = listOf(
                AudioDecoderCapability("c2.android.eac3.decoder", "audio/eac3-joc", false, true, 8),
            ),
        )
        val ptRes = FormatCompatibilityResolver.resolveAudio(atmosSource, hdmiCaps)
        assertEquals(FormatCompatibilityState.AUDIO_PASSTHROUGH, ptRes.state)
        assertTrue(ptRes.passthroughActive)
        assertTrue(ptRes.atmosPreserved)
        assertEquals("7.1", ptRes.sourceChannelLayout)
        assertEquals("7.1", ptRes.outputChannelLayout)

        // Route switches to Bluetooth Stereo -> passthrough gone, Atmos lost, downmix 7.1 -> Stereo.
        val btCaps = hdmiCaps.copy(
            audio = AudioCapabilitySnapshot(
                supportedEncodings = setOf(2),
                maxChannelCount = 2,
                passthroughByMime = emptyMap(),
                activeRoute = btRoute,
                atmosMode = AtmosOutputMode.UNSUPPORTED,
            ),
        )
        val btRes = FormatCompatibilityResolver.resolveAudio(atmosSource, btCaps)
        assertEquals(FormatCompatibilityState.PCM_DECODE, btRes.state)
        assertFalse(btRes.passthroughActive)
        assertFalse(btRes.atmosPreserved)
        assertTrue(btRes.downmixRequired)
        assertEquals("7.1", btRes.sourceChannelLayout)
        assertEquals("Stereo", btRes.outputChannelLayout)
        assertEquals("atmos_lost_pcm_decode", btRes.fallbackReason)
    }

    @Test
    fun confirmedFfmpegVsUnconfirmedMimeAndDiagnosticsHonesty() {
        val caps = PlaybackCapabilities(
            deviceInfo = baseDevice,
            audio = AudioCapabilitySnapshot(supportedEncodings = setOf(2), maxChannelCount = 2),
            ffmpegExtensionAvailable = true,
            ffmpegExtensionMimeTypes = setOf("audio/vnd.dts"),
        )
        val dts = AudioFormatDescriptor(mimeType = "audio/vnd.dts", channelCount = 6)
        val dtsRes = FormatCompatibilityResolver.resolveAudio(dts, caps)
        assertEquals(FormatCompatibilityState.PCM_DECODE, dtsRes.state)
        assertEquals("ffmpeg_extension", dtsRes.decoderName)
        assertEquals("ffmpeg_extension_decode", dtsRes.fallbackReason)

        val trueHd = AudioFormatDescriptor(mimeType = "audio/true-hd", channelCount = 8, isAtmos = true)
        val trueHdRes = FormatCompatibilityResolver.resolveAudio(trueHd, caps)
        assertEquals(FormatCompatibilityState.UNSUPPORTED, trueHdRes.state)

        // Diagnostics snapshot never prints ATMOS when Atmos is lost or unsupported.
        val diag = FormatCompatibilityResolver.buildDiagnosticsSnapshot(
            container = "mkv",
            videoFormat = VideoFormatDescriptor(mimeType = "video/hevc", width = 3840, height = 2160, bitDepth = 10, hdrFormat = HdrFormat.HDR10),
            audioFormat = trueHd,
            capabilities = caps,
        )
        assertEquals("LOST_OR_UNSUPPORTED", diag.atmosStatus)
        val summary = diag.toCompactSummary()
        assertFalse(summary.contains("ATMOS"))
        assertTrue(summary.contains("NOT_VERIFIED"))
    }
}
