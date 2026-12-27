package com.tgpowersuite.app.tv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackErrorFormatterTest {

    @Test
    fun hevcMain10Hvc1IncludesResolution() {
        assertEquals(
            "10-bit HEVC Main 10 (3840×1920) is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("video/hevc", "hvc1.2.4.L150.90", 3840, 1920),
        )
    }

    @Test
    fun hevcMain10Hev1IsCaseInsensitiveAndIncludesResolution() {
        assertEquals(
            "10-bit HEVC Main 10 (1920×960) is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("video/hevc", "hev1.2.4.L120.90", 1920, 960),
        )
        assertEquals(
            "10-bit HEVC Main 10 (1920×960) is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("VIDEO/HEVC", "HEV1.2.4.L120.90", 1920, 960),
        )
    }

    @Test
    fun genericHevcWhenCodecOtherOrUnspecified() {
        assertEquals(
            "HEVC is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("video/hevc", null, 0, 0),
        )
        assertEquals(
            "HEVC (1920×1080) is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("video/hevc", "hvc1.1.6.L120.90", 1920, 1080),
        )
    }

    @Test
    fun av1Vp9AndH264VideoFormats() {
        assertEquals(
            "AV1 (3840×2160) is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("video/av01", "av01.0.12M.10", 3840, 2160),
        )
        assertEquals(
            "VP9 (2560×1440) is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("video/x-vnd.on2.vp9", "vp09.02.51.10", 2560, 1440),
        )
        assertEquals(
            "H.264 is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("video/avc", "avc1.640028", -1, -1),
        )
    }

    @Test
    fun audioFormatsMapToFriendlyLabelsWithoutResolution() {
        assertEquals(
            "DTS is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("audio/vnd.dts", null, 0, 0),
        )
        assertEquals(
            "DTS is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("audio/vnd.dts.hd", null, 1920, 1080),
        )
        assertEquals(
            "DTS is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("audio/vnd.dts.uhd", null, -1, -1),
        )
        assertEquals(
            "TrueHD is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("audio/true-hd", null, 0, 0),
        )
        assertEquals(
            "E-AC-3 is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("audio/eac3", null, 0, 0),
        )
        assertEquals(
            "E-AC-3 is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("audio/eac3-joc", null, 0, 0),
        )
        assertEquals(
            "AC-3 is not supported by this device's decoder. Try opening in VLC.",
            formatDecoderErrorMessage("audio/ac3", null, 0, 0),
        )
    }

    @Test
    fun nullAndUnknownFormatsFallBackToGenericMessages() {
        assertEquals(
            "This device cannot decode the video format. Try opening in VLC.",
            formatDecoderErrorMessage(null, null, 0, 0),
        )
        assertEquals(
            "This device cannot decode the video format. Try opening in VLC.",
            formatDecoderErrorMessage("video/unknown", null, 1920, 1080),
        )
        assertEquals(
            "This device cannot decode the audio format. Try opening in VLC.",
            formatDecoderErrorMessage("audio/opus", null, 0, 0),
        )
    }
}
