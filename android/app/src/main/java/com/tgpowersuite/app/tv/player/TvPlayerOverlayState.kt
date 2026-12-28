package com.tgpowersuite.app.tv.player

/**
 * Pure Kotlin playback HUD / overlay state model (Phase 8).
 *
 * Keeps overlay visibility, status communication, and Back-button resolution
 * consistent with actual Media3 player state and recovery state without
 * introducing duplicate player state or requiring a running Activity for tests.
 */
enum class PlayerStatusBadge(val label: String) {
    STARTING("Starting…"),
    PLAYING("Playing"),
    PAUSED("Paused"),
    BUFFERING("Buffering…"),
    SEEKING("Seeking…"),
    RECOVERING("Recovering…"),
    COMPLETED("Completed"),
    ERROR("Playback error"),
}

enum class PlayerBackAction {
    DISMISS_DIALOG,
    CANCEL_SCRUB,
    HIDE_HUD,
    EXIT_PLAYER,
}

object TvPlayerOverlayState {
    /**
     * Resolves the user-facing playback status label from real Media3 and
     * recovery states. Never mislabels seeking or recovery as generic buffering.
     */
    fun resolveStatusBadge(
        hasError: Boolean,
        isEnded: Boolean,
        isSeeking: Boolean,
        recoveryState: RecoveryState,
        hasStartedPlaying: Boolean,
        isBuffering: Boolean,
        playWhenReady: Boolean,
        isPlaying: Boolean,
    ): PlayerStatusBadge = when {
        hasError -> PlayerStatusBadge.ERROR
        isEnded -> PlayerStatusBadge.COMPLETED
        isSeeking -> PlayerStatusBadge.SEEKING
        recoveryState == RecoveryState.NETWORK_RECOVERY ||
            recoveryState == RecoveryState.TELEGRAM_RECOVERY ||
            recoveryState == RecoveryState.DECODER_RECOVERY ||
            recoveryState == RecoveryState.PLAYBACK_RESUMING -> PlayerStatusBadge.RECOVERING
        !playWhenReady -> PlayerStatusBadge.PAUSED
        !hasStartedPlaying && isBuffering -> PlayerStatusBadge.STARTING
        isBuffering -> PlayerStatusBadge.BUFFERING
        isPlaying -> PlayerStatusBadge.PLAYING
        else -> PlayerStatusBadge.STARTING
    }

    /**
     * Determines whether the control overlay may auto-hide after the inactivity
     * interval. Keeps controls visible during pause, buffering, seeking, active
     * recovery, scrubbing, open menus/dialogs, or playback errors.
     */
    fun shouldAutoHideHud(
        hudVisible: Boolean,
        isPlaying: Boolean,
        playWhenReady: Boolean,
        isBuffering: Boolean,
        hasPendingSeek: Boolean,
        isScrubbing: Boolean,
        anyDialogOpen: Boolean,
        hasError: Boolean,
        recoveryState: RecoveryState,
    ): Boolean {
        if (!hudVisible || !isPlaying || !playWhenReady) return false
        if (isBuffering || hasPendingSeek || isScrubbing || anyDialogOpen || hasError) return false
        return recoveryState == RecoveryState.NORMAL_PLAYBACK ||
            recoveryState == RecoveryState.RECOVERY_COMPLETE
    }

    /**
     * Deterministic Back-button priority:
     * 1. Dismiss open dialog/menu.
     * 2. Cancel active timeline scrubbing.
     * 3. Hide visible HUD overlay.
     * 4. Exit playback (saving progress & flushing pending seek).
     */
    fun resolveBackAction(
        hasError: Boolean,
        anyDialogOpen: Boolean,
        isScrubbing: Boolean,
        hudVisible: Boolean,
    ): PlayerBackAction = when {
        hasError -> PlayerBackAction.EXIT_PLAYER
        anyDialogOpen -> PlayerBackAction.DISMISS_DIALOG
        isScrubbing -> PlayerBackAction.CANCEL_SCRUB
        hudVisible -> PlayerBackAction.HIDE_HUD
        else -> PlayerBackAction.EXIT_PLAYER
    }
}
