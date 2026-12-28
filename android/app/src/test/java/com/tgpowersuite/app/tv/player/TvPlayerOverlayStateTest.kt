package com.tgpowersuite.app.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPlayerOverlayStateTest {

    @Test
    fun statusBadgeDistinguishesStartupSeekRecoveryBufferingPauseErrorAndComplete() {
        assertEquals(
            PlayerStatusBadge.ERROR,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = true, isEnded = false, isSeeking = true,
                recoveryState = RecoveryState.NETWORK_RECOVERY,
                hasStartedPlaying = true, isBuffering = true, playWhenReady = true, isPlaying = false,
            ),
        )
        assertEquals(
            PlayerStatusBadge.COMPLETED,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = false, isEnded = true, isSeeking = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
                hasStartedPlaying = true, isBuffering = false, playWhenReady = true, isPlaying = false,
            ),
        )
        assertEquals(
            PlayerStatusBadge.SEEKING,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = false, isEnded = false, isSeeking = true,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
                hasStartedPlaying = true, isBuffering = true, playWhenReady = true, isPlaying = false,
            ),
        )
        assertEquals(
            PlayerStatusBadge.RECOVERING,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = false, isEnded = false, isSeeking = false,
                recoveryState = RecoveryState.NETWORK_RECOVERY,
                hasStartedPlaying = true, isBuffering = true, playWhenReady = true, isPlaying = false,
            ),
        )
        assertEquals(
            PlayerStatusBadge.PAUSED,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = false, isEnded = false, isSeeking = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
                hasStartedPlaying = true, isBuffering = false, playWhenReady = false, isPlaying = false,
            ),
        )
        assertEquals(
            PlayerStatusBadge.STARTING,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = false, isEnded = false, isSeeking = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
                hasStartedPlaying = false, isBuffering = true, playWhenReady = true, isPlaying = false,
            ),
        )
        assertEquals(
            PlayerStatusBadge.BUFFERING,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = false, isEnded = false, isSeeking = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
                hasStartedPlaying = true, isBuffering = true, playWhenReady = true, isPlaying = false,
            ),
        )
        assertEquals(
            PlayerStatusBadge.PLAYING,
            TvPlayerOverlayState.resolveStatusBadge(
                hasError = false, isEnded = false, isSeeking = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
                hasStartedPlaying = true, isBuffering = false, playWhenReady = true, isPlaying = true,
            ),
        )
    }

    @Test
    fun autoHideHudOnlyWhenActivelyPlayingAndUnobstructed() {
        assertTrue(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = true, playWhenReady = true,
                isBuffering = false, hasPendingSeek = false, isScrubbing = false,
                anyDialogOpen = false, hasError = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
            ),
        )
        assertFalse(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = true, playWhenReady = true,
                isBuffering = false, hasPendingSeek = true, isScrubbing = false,
                anyDialogOpen = false, hasError = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
            ),
        )
        assertTrue(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = true, playWhenReady = true,
                isBuffering = true, hasPendingSeek = false, isScrubbing = false,
                anyDialogOpen = false, hasError = false,
                recoveryState = RecoveryState.NETWORK_RECOVERY,
            ),
        )
        assertTrue(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = false, playWhenReady = true,
                isBuffering = true, hasPendingSeek = false, isScrubbing = false,
                anyDialogOpen = false, hasError = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
            ),
        )
        assertFalse(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = true, playWhenReady = true,
                isBuffering = false, hasPendingSeek = false, isScrubbing = true,
                anyDialogOpen = false, hasError = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
            ),
        )
        assertFalse(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = true, playWhenReady = true,
                isBuffering = false, hasPendingSeek = false, isScrubbing = false,
                anyDialogOpen = false, hasError = true,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
            ),
        )
        assertFalse(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = true, playWhenReady = true,
                isBuffering = false, hasPendingSeek = false, isScrubbing = false,
                anyDialogOpen = true, hasError = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
            ),
        )
        assertFalse(
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = true, isPlaying = false, playWhenReady = false,
                isBuffering = false, hasPendingSeek = false, isScrubbing = false,
                anyDialogOpen = false, hasError = false,
                recoveryState = RecoveryState.NORMAL_PLAYBACK,
            ),
        )
    }

    @Test
    fun backButtonDismissesOverlaysBeforeExitingPlayer() {
        assertEquals(
            PlayerBackAction.EXIT_PLAYER,
            TvPlayerOverlayState.resolveBackAction(hasError = true, anyDialogOpen = true, isScrubbing = true, hudVisible = true),
        )
        assertEquals(
            PlayerBackAction.DISMISS_DIALOG,
            TvPlayerOverlayState.resolveBackAction(hasError = false, anyDialogOpen = true, isScrubbing = true, hudVisible = true),
        )
        assertEquals(
            PlayerBackAction.CANCEL_SCRUB,
            TvPlayerOverlayState.resolveBackAction(hasError = false, anyDialogOpen = false, isScrubbing = true, hudVisible = true),
        )
        assertEquals(
            PlayerBackAction.HIDE_HUD,
            TvPlayerOverlayState.resolveBackAction(hasError = false, anyDialogOpen = false, isScrubbing = false, hudVisible = true),
        )
        assertEquals(
            PlayerBackAction.EXIT_PLAYER,
            TvPlayerOverlayState.resolveBackAction(hasError = false, anyDialogOpen = false, isScrubbing = false, hudVisible = false),
        )
    }
}
