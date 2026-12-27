package com.tgpowersuite.app.tv.ui

import android.app.Activity
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.CoreMessage
import com.tgpowersuite.app.core.PrewarmHelper
import com.tgpowersuite.app.core.RustCoreBridge
import com.tgpowersuite.app.core.TelemetryClient
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.service.PlaybackContext
import com.tgpowersuite.app.service.StreamingForegroundService
import com.tgpowersuite.app.tv.player.StreamAuthHeaders
import com.tgpowersuite.app.ui.GateState
import com.tgpowersuite.app.ui.MainSessionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class TvMainActivity : ComponentActivity() {

    private val sessionVm: MainSessionViewModel by viewModels()
    private var pendingVlcContext: PlaybackContext? = null
    private var lastVlcLaunchElapsedMs = 0L
    private var dpadFocusRecoveryHandler: (() -> Boolean)? = null
    private var backDownIntercepted = false
    private var dpadRecoveryStartMs = 0L

    private val vlcLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val ctx = pendingVlcContext
        pendingVlcContext = null
        StreamingForegroundService.stopStreamingSession(this)
        if (ctx != null && result.resultCode != Activity.RESULT_CANCELED) {
            lifecycleScope.launch {
                ExternalPlayerLauncher.extractAndSavePlaybackResult(
                    db = TgPowerApp.instance.localDb,
                    data = result.data,
                    playback = ctx,
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            TelemetryClient.track(this, "app_open")
            lifecycleScope.launch(Dispatchers.IO) {
                TvTempCacheCleaner.clearTemporaryCache(
                    context = applicationContext,
                    ensureCore = false,
                )
            }
        }
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_VLC_MESSAGE_ID)) {
            pendingVlcContext = PlaybackContext(
                chatId = savedInstanceState.getLong(KEY_VLC_CHAT_ID),
                messageId = savedInstanceState.getLong(KEY_VLC_MESSAGE_ID),
                title = savedInstanceState.getString(KEY_VLC_TITLE, ""),
                filename = savedInstanceState.getString(KEY_VLC_FILENAME, ""),
                knownDurationMs = savedInstanceState.getLong(KEY_VLC_DURATION_MS, 0L),
            )
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (sessionVm.gateState.value !is GateState.Ready) {
            sessionVm.evaluateStartupGate()
        }

        setContent {
            TvAppShell(
                sessionVm = sessionVm,
                useFixedCanvas = true,
                applySystemBarInsets = false,
                onLaunchExternalVlc = { msg, streamUrl, resumeMs ->
                    launchExternalVlc(msg, streamUrl, resumeMs)
                },
                onRegisterDpadFocusRecovery = { handler ->
                    dpadFocusRecoveryHandler = handler
                },
            )
        }
    }

    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            // compose 1.7 focusGroup can swallow the first BACK press to clear leaf focus
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount > 0) {
                    if (backDownIntercepted) {
                        return true
                    }
                } else if (onBackPressedDispatcher.hasEnabledCallbacks()) {
                    backDownIntercepted = true
                    if (com.tgpowersuite.app.BuildConfig.DEBUG) {
                        android.util.Log.d("TvFocusTrace", "act_back_intercepted down")
                    }
                    return true
                } else {
                    backDownIntercepted = false
                }
            } else if (event.action == KeyEvent.ACTION_UP && backDownIntercepted) {
                backDownIntercepted = false
                if (!event.isCanceled && onBackPressedDispatcher.hasEnabledCallbacks()) {
                    if (com.tgpowersuite.app.BuildConfig.DEBUG) {
                        android.util.Log.d("TvFocusTrace", "act_back_intercepted up->dispatch")
                    }
                    onBackPressedDispatcher.onBackPressed()
                }
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                -> {
                    val handler = dpadFocusRecoveryHandler
                    if (handler != null) {
                        val now = SystemClock.elapsedRealtime()
                        if (dpadRecoveryStartMs == 0L) {
                            dpadRecoveryStartMs = now
                        }
                        if (now - dpadRecoveryStartMs > DPAD_FOCUS_RECOVERY_TIMEOUT_MS) {
                            // Recovery stalled: stop trapping and dispatch normally so D-pad
                            // is never blocked indefinitely.
                            dpadFocusRecoveryHandler = null
                            dpadRecoveryStartMs = 0L
                        } else if (handler.invoke()) {
                            dpadRecoveryStartMs = 0L
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Config change (and process death, which recreates the activity) must not leave
        // a stale intercepted BACK state or a stuck D-pad recovery timer behind.
        backDownIntercepted = false
        dpadRecoveryStartMs = 0L
    }

    private fun launchExternalVlc(msg: CoreMessage, streamUrl: String, resumePositionMs: Long) {
        val nowMs = SystemClock.elapsedRealtime()
        if (pendingVlcContext != null && (nowMs - lastVlcLaunchElapsedMs) < 1_500L) {
            return
        }
        lastVlcLaunchElapsedMs = nowMs
        val title = msg.media?.filename?.takeIf { it.isNotBlank() }
            ?: msg.text.ifBlank { "Video #${msg.messageId}" }
        val pbCtx = PlaybackContext(
            chatId = msg.chatId,
            messageId = msg.messageId,
            title = title,
            filename = msg.media?.filename ?: "video_${msg.messageId}.mp4",
            knownDurationMs = (msg.media?.durationSecs ?: 0) * 1000L,
        )
        pendingVlcContext = pbCtx
        val installedPlayers = ExternalPlayerLauncher.getInstalledPlayers(this)
        val preferredPkg = TgPowerApp.instance.credentialStore.preferredPlayerPackage
        val targetPackage = preferredPkg
            ?.takeIf { it.isNotBlank() }
            ?.let { pkg -> installedPlayers.firstOrNull { it.packageName == pkg }?.packageName }
            ?: installedPlayers.firstOrNull()?.packageName
        val isLocalCore = StreamAuthHeaders.isLocalCoreUrl(streamUrl)
        val authToken = if (isLocalCore) RustCoreBridge.authToken else TgPowerApp.instance.credentialStore.backendAuthToken
        val headers = StreamAuthHeaders.buildHeaderMap(streamUrl, authToken)
        val streamToken = if (isLocalCore) {
            RustCoreBridge.mintStreamToken(msg.chatId, msg.messageId)
        } else {
            null
        }
        PrewarmHelper.cancelPending()
        ExternalPlayerLauncher.launchForResult(
            context = this,
            launcher = vlcLauncher,
            streamUrl = streamUrl,
            playback = pbCtx,
            mimeType = msg.media?.mimeType,
            resumePositionMs = resumePositionMs,
            targetPackage = targetPackage,
            headers = headers,
            streamToken = streamToken,
        )
    }

    override fun onDestroy() {
        if (isFinishing && !StreamingForegroundService.state.value.isRunning && pendingVlcContext == null) {
            val appCacheDir = applicationContext.cacheDir
            Thread({
                runCatching {
                    if (RustCoreBridge.isRunning) {
                        RustCoreBridge.clearCache()
                    }
                }
                TvTempCacheCleaner.clearTemporaryCacheDirs(cacheDir = appCacheDir)
            }, "tv-cache-cleanup").apply {
                isDaemon = true
                start()
            }
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingVlcContext?.let { ctx ->
            outState.putLong(KEY_VLC_CHAT_ID, ctx.chatId)
            outState.putLong(KEY_VLC_MESSAGE_ID, ctx.messageId)
            outState.putString(KEY_VLC_TITLE, ctx.title)
            outState.putString(KEY_VLC_FILENAME, ctx.filename)
            outState.putLong(KEY_VLC_DURATION_MS, ctx.knownDurationMs)
        }
    }

    companion object {
        private const val KEY_VLC_CHAT_ID = "pending_vlc_chat_id"
        private const val KEY_VLC_MESSAGE_ID = "pending_vlc_message_id"
        private const val KEY_VLC_TITLE = "pending_vlc_title"
        private const val KEY_VLC_FILENAME = "pending_vlc_filename"
        private const val KEY_VLC_DURATION_MS = "pending_vlc_duration_ms"
        private const val DPAD_FOCUS_RECOVERY_TIMEOUT_MS = 500L
    }
}
