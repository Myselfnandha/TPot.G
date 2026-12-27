package com.tgpowersuite.app.service

import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPlayerLauncherTest {

    @Test
    fun isLocalCoreUrlDetectsLoopbackHttpAndRejectsRemote() {
        assertTrue(ExternalPlayerLauncher.isLocalCoreUrl("http://127.0.0.1:8080/stream/abc/1/2/video.mp4"))
        assertTrue(ExternalPlayerLauncher.isLocalCoreUrl("http://localhost:9000/stream/abc/1/2/video.mp4"))
        assertTrue(ExternalPlayerLauncher.isLocalCoreUrl("https://127.0.0.1:8443/stream/abc/1/2/video.mp4"))
        assertFalse(ExternalPlayerLauncher.isLocalCoreUrl("https://cdn.example.com/video.mp4"))
        assertFalse(ExternalPlayerLauncher.isLocalCoreUrl("not a url"))
    }

    @Test
    fun stripMasterTokenHeaderRemovesXCoreTokenCaseInsensitively() {
        val cleaned = ExternalPlayerLauncher.stripMasterTokenHeader(
            mapOf(
                "X-Core-Token" to "master-secret",
                "x-core-token" to "master-secret-2",
                "X-Other" to "keep-me",
            )
        )
        assertEquals(mapOf("X-Other" to "keep-me"), cleaned)
        assertTrue(ExternalPlayerLauncher.stripMasterTokenHeader(emptyMap()).isEmpty())
    }

    @Test
    fun launchForResultFailsClosedForLocalCoreUrlWithoutStreamToken() {
        val launcher = object : ActivityResultLauncher<Intent>() {
            override fun launch(input: Intent, options: ActivityOptionsCompat?) {
                throw AssertionError("Player must not launch without scoped stream token")
            }

            override fun unregister() {}

            override val contract: ActivityResultContract<Intent, *>
                get() = throw UnsupportedOperationException()
        }
        val playback = PlaybackContext(
            chatId = 100L,
            messageId = 200L,
            title = "Sample",
            filename = "sample.mp4",
        )
        val resultNull = ExternalPlayerLauncher.launchForResult(
            context = ContextWrapper(null),
            launcher = launcher,
            streamUrl = "http://127.0.0.1:8080/stream/proc_token/100/200/sample.mp4",
            playback = playback,
            streamToken = null,
        )
        assertTrue(resultNull.isFailure)

        val resultBlank = ExternalPlayerLauncher.launchForResult(
            context = ContextWrapper(null),
            launcher = launcher,
            streamUrl = "http://localhost:8080/stream/proc_token/100/200/sample.mp4",
            playback = playback,
            streamToken = "   ",
        )
        assertTrue(resultBlank.isFailure)
    }
}
