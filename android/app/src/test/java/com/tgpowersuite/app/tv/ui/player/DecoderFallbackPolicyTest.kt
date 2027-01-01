package com.tgpowersuite.app.tv.ui.player

import androidx.media3.common.PlaybackException
import com.tgpowersuite.app.data.CredentialStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecoderFallbackPolicyTest {

    @Test
    fun buildSignatureNormalizesCaseWhitespaceAndNegativeDimensions() {
        assertEquals(
            "video/hevc|hvc1.2.4.l150.90|3840x2160",
            buildDecoderFallbackSignature(" VIDEO/HEVC ", " HVC1.2.4.L150.90 ", 3840, 2160),
        )
        assertEquals(
            "unknown|unknown|0x0",
            buildDecoderFallbackSignature(null, "  ", -1, -100),
        )
    }

    @Test
    fun allowsSingleAutoFallbackFromHwOrHwPlusOnDecodingOrInitFailure() {
        val sig = buildDecoderFallbackSignature("video/hevc", "hvc1.2.4.L150.90", 3840, 2160)
        assertTrue(
            shouldAutoFallbackToSoftware(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                currentDecoderMode = CredentialStore.TV_DECODER_HW_PLUS,
                signature = sig,
                attemptedSignatures = emptySet(),
            ),
        )
        assertTrue(
            shouldAutoFallbackToSoftware(
                errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                currentDecoderMode = CredentialStore.TV_DECODER_HW,
                signature = sig,
                attemptedSignatures = emptySet(),
            ),
        )
    }

    @Test
    fun blocksFallbackWhenAlreadySwOrSignatureAlreadyAttempted() {
        val sig = buildDecoderFallbackSignature("video/hevc", "hvc1.2.4.L150.90", 3840, 2160)
        assertFalse(
            shouldAutoFallbackToSoftware(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                currentDecoderMode = CredentialStore.TV_DECODER_SW,
                signature = sig,
                attemptedSignatures = emptySet(),
            ),
        )
        assertFalse(
            shouldAutoFallbackToSoftware(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                currentDecoderMode = CredentialStore.TV_DECODER_HW_PLUS,
                signature = sig,
                attemptedSignatures = setOf(sig),
            ),
        )
    }

    @Test
    fun blocksFallbackForNonDecoderErrors() {
        val sig = buildDecoderFallbackSignature("video/avc", "avc1.640028", 1920, 1080)
        assertFalse(
            shouldAutoFallbackToSoftware(
                errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                currentDecoderMode = CredentialStore.TV_DECODER_HW_PLUS,
                signature = sig,
                attemptedSignatures = emptySet(),
            ),
        )
        assertFalse(
            shouldAutoFallbackToSoftware(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                currentDecoderMode = CredentialStore.TV_DECODER_HW,
                signature = sig,
                attemptedSignatures = emptySet(),
            ),
        )
    }
}
