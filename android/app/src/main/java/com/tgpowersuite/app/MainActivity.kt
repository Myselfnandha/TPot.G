package com.tgpowersuite.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.tgpowersuite.app.core.AppUpdater
import com.tgpowersuite.app.core.CoreMedia
import com.tgpowersuite.app.core.CoreMessage
import com.tgpowersuite.app.core.TelemetryClient
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.service.PlaybackContext
import com.tgpowersuite.app.service.StreamingForegroundService
import com.tgpowersuite.app.tv.ui.auth.TvAuthGateScreen
import com.tgpowersuite.app.tv.ui.components.TvFixedCanvas
import com.tgpowersuite.app.tv.ui.components.TvMtprotoBootingScreen
import com.tgpowersuite.app.tv.ui.components.TvNavTab
import com.tgpowersuite.app.tv.ui.components.TvTopHeader
import com.tgpowersuite.app.tv.ui.components.TvUpdatePromptDialog
import com.tgpowersuite.app.tv.ui.player.TvPlayerRequest
import com.tgpowersuite.app.tv.ui.player.TvPlayerRequestSaver
import com.tgpowersuite.app.tv.ui.player.TvPlayerScreen
import com.tgpowersuite.app.tv.ui.screens.TvCinemaScreen
import com.tgpowersuite.app.tv.ui.screens.TvDashboardScreen
import com.tgpowersuite.app.tv.ui.screens.TvSettingsScreen
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import com.tgpowersuite.app.tv.ui.theme.TPotTheme
import com.tgpowersuite.app.tv.ui.theme.TPotThemeMode
import com.tgpowersuite.app.tv.ui.theme.isDaytimeNow
import com.tgpowersuite.app.tv.ui.theme.resolveAdaptiveTheme
import com.tgpowersuite.app.ui.GateState
import com.tgpowersuite.app.ui.MainSessionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val sessionVm: MainSessionViewModel by viewModels()
    private var pendingVlcContext: PlaybackContext? = null
    private var askedNotificationPermission = false

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Permission decision recorded; notifications degrade gracefully if denied.
    }

    private val vlcLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val ctx = pendingVlcContext
        pendingVlcContext = null
        StreamingForegroundService.stopStreamingSession(this)
        if (ctx != null && result.resultCode != Activity.RESULT_CANCELED) {
            ExternalPlayerLauncher.extractAndSavePlaybackResult(
                db = TgPowerApp.instance.localDb,
                data = result.data,
                playback = ctx,
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            TelemetryClient.track(this, "app_open")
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
            val updateScope = rememberCoroutineScope()
            var availableRelease by remember { mutableStateOf<AppUpdater.ReleaseInfo?>(null) }
            var showUpdatePrompt by remember { mutableStateOf(false) }
            var updateDownloadPct by remember { mutableStateOf<Int?>(null) }
            var updateError by remember { mutableStateOf<String?>(null) }

            LaunchedEffect(Unit) {
                if (AppUpdater.isAutoCheckEnabled(this@MainActivity)) {
                    val res = AppUpdater.checkForUpdates(this@MainActivity)
                    if (res is AppUpdater.UpdateCheckResult.UpdateAvailable) {
                        availableRelease = res.release
                    }
                }
            }

            val creds = TgPowerApp.instance.credentialStore
            val uiPrefs = remember { getSharedPreferences("tv_ui_prefs", MODE_PRIVATE) }
            var themeMode by remember { mutableStateOf(TPotThemeMode.fromKey(creds.suiteTheme)) }
            var autoTimeTheme by remember { mutableStateOf(uiPrefs.getBoolean("auto_time_theme", true)) }
            var dayTheme by remember { mutableStateOf(TPotThemeMode.fromKey(uiPrefs.getString("day_theme", TPotThemeMode.LIGHT.key))) }
            var nightTheme by remember { mutableStateOf(TPotThemeMode.fromKey(uiPrefs.getString("night_theme", TPotThemeMode.CYBER_EMERALD.key))) }
            var isDayClock by remember { mutableStateOf(isDaytimeNow()) }

            LaunchedEffect(autoTimeTheme) {
                while (autoTimeTheme) {
                    isDayClock = isDaytimeNow()
                    delay(60_000L)
                }
            }

            val effectiveTheme = resolveAdaptiveTheme(autoTimeTheme, themeMode, dayTheme, nightTheme, isDayClock)
            val gateState by sessionVm.gateState.collectAsState()
            val svcState by StreamingForegroundService.state.collectAsState()

            LaunchedEffect(gateState) {
                if (gateState is GateState.Ready) {
                    requestNotificationPermissionIfNeeded()
                }
            }

            var activeTab by remember {
                mutableStateOf(
                    runCatching { TvNavTab.valueOf(uiPrefs.getString("active_tab", TvNavTab.CINEMA.name)!!) }
                        .getOrDefault(TvNavTab.CINEMA),
                )
            }
            var playerRequest by rememberSaveable(stateSaver = TvPlayerRequestSaver) {
                mutableStateOf<TvPlayerRequest?>(null)
            }
            var needsStreamRefresh by remember { mutableStateOf(playerRequest != null) }
            var failedCount by remember { mutableIntStateOf(0) }

            LaunchedEffect(svcState.activeTransfers.size) {
                failedCount = withContext(Dispatchers.IO) {
                    runCatching {
                        TgPowerApp.instance.localDb.getTransferHistory(limit = 100)
                            .count { it.status.equals("failed", ignoreCase = true) }
                    }.getOrDefault(0)
                }
            }

            fun launchVlc(msg: CoreMessage, streamUrl: String, resumePositionMs: Long = 0L) {
                val title = msg.media?.filename?.takeIf { it.isNotBlank() } ?: msg.text.ifBlank { "Video #${msg.messageId}" }
                val pbCtx = PlaybackContext(
                    chatId = msg.chatId,
                    messageId = msg.messageId,
                    title = title,
                    filename = msg.media?.filename ?: "video_${msg.messageId}.mp4",
                    knownDurationMs = (msg.media?.durationSecs ?: 0) * 1000L,
                )
                val players = ExternalPlayerLauncher.getInstalledPlayers(this@MainActivity)
                if (players.isEmpty()) {
                    Toast.makeText(this@MainActivity, "VLC not installed; opening built-in Media3 player", Toast.LENGTH_SHORT).show()
                    playerRequest = TvPlayerRequest(
                        title = title,
                        streamUrl = streamUrl,
                        chatId = msg.chatId,
                        messageId = msg.messageId,
                        durationSec = msg.media?.durationSecs ?: 0,
                        resumePositionMs = resumePositionMs,
                        fileSize = msg.media?.sizeBytes ?: 0L,
                        mimeType = msg.media?.mimeType,
                    )
                } else {
                    pendingVlcContext = pbCtx
                    ExternalPlayerLauncher.launchForResult(
                        context = this@MainActivity,
                        launcher = vlcLauncher,
                        streamUrl = streamUrl,
                        playback = pbCtx,
                        mimeType = msg.media?.mimeType,
                        resumePositionMs = resumePositionMs,
                        targetPackage = players.first().packageName,
                    )
                }
            }

            TPotTheme(mode = effectiveTheme) {
                val p = LocalTPotPalette.current
                val activePlayer = playerRequest
                val baseDensity = LocalDensity.current

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(p.bgRoot)
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding(),
                ) {
                    val useWideCanvas = maxWidth > maxHeight && (maxWidth.value * baseDensity.density) >= 1280f
                    val renderContent: @Composable () -> Unit = {
                        Box(modifier = Modifier.fillMaxSize()) {
                    when {
                        gateState is GateState.Checking || gateState is GateState.StartingCore -> {
                            TvMtprotoBootingScreen(
                                statusText = if (gateState is GateState.Checking) "Restoring Telegram session..." else "Booting MTProto Engine...",
                            )
                        }

                        gateState !is GateState.Ready -> {
                            TvAuthGateScreen(
                                gateState = gateState,
                                sessionVm = sessionVm,
                            )
                        }

                        else -> {
                            val slot0 = creds.getAccountMetadata(0)
                            val userLabel = slot0?.username?.let { "@$it" }
                                ?: slot0?.name?.takeIf { it.isNotBlank() }
                                ?: "Authorized"
                            val userStatus = when (activeTab) {
                                TvNavTab.CINEMA -> "4K Cinema Vault"
                                TvNavTab.DASHBOARD -> "Sniffer · History"
                                TvNavTab.SETTINGS -> "Keystore Active"
                            }

                            Column(modifier = Modifier.fillMaxSize()) {
                                TvTopHeader(
                                    activeTab = activeTab,
                                    onSelectTab = {
                                        activeTab = it
                                        uiPrefs.edit().putString("active_tab", it.name).apply()
                                    },
                                    userLabel = userLabel,
                                    userStatus = userStatus,
                                    activeTransfers = svcState.activeTransfers.size,
                                    failedTransfers = failedCount,
                                    updateBadgeLabel = when {
                                        updateDownloadPct != null -> "${updateDownloadPct}%"
                                        availableRelease != null -> "Update ${availableRelease!!.tagName}"
                                        else -> null
                                    },
                                    onClickUpdateBadge = {
                                        updateError = null
                                        showUpdatePrompt = true
                                    },
                                )

                                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                                    val isCinemaActive = activeTab == TvNavTab.CINEMA
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .zIndex(if (isCinemaActive) 1f else 0f)
                                            .alpha(if (isCinemaActive) 1f else 0f)
                                            .focusProperties { canFocus = isCinemaActive && activePlayer == null },
                                    ) {
                                        TvCinemaScreen(
                                            isVisible = isCinemaActive && activePlayer == null,
                                            onPlayMedia3 = { playerRequest = it },
                                            onPlayExternalVlc = { msg, url, resumeMs -> launchVlc(msg, url, resumeMs) },
                                        )
                                    }
                                    if (activeTab == TvNavTab.DASHBOARD) {
                                        Box(modifier = Modifier.fillMaxSize().zIndex(2f).background(p.bgRoot)) {
                                            TvDashboardScreen()
                                        }
                                    } else if (activeTab == TvNavTab.SETTINGS) {
                                        Box(modifier = Modifier.fillMaxSize().zIndex(2f).background(p.bgRoot)) {
                                            TvSettingsScreen(
                                                currentTheme = effectiveTheme,
                                                onSelectTheme = { mode ->
                                                    autoTimeTheme = false
                                                    uiPrefs.edit().putBoolean("auto_time_theme", false).apply()
                                                    themeMode = mode
                                                    creds.suiteTheme = mode.key
                                                },
                                                sessionVm = sessionVm,
                                                autoTimeTheme = autoTimeTheme,
                                                dayTheme = dayTheme,
                                                nightTheme = nightTheme,
                                                onToggleAutoTimeTheme = { enabled ->
                                                    autoTimeTheme = enabled
                                                    uiPrefs.edit().putBoolean("auto_time_theme", enabled).apply()
                                                },
                                                onSelectDayTheme = { mode ->
                                                    dayTheme = mode
                                                    uiPrefs.edit().putString("day_theme", mode.key).apply()
                                                },
                                                onSelectNightTheme = { mode ->
                                                    nightTheme = mode
                                                    uiPrefs.edit().putString("night_theme", mode.key).apply()
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (showUpdatePrompt && availableRelease != null) {
                        val rel = availableRelease!!
                        TvUpdatePromptDialog(
                            versionTag = rel.tagName,
                            releaseNotes = rel.releaseNotes,
                            downloadPercent = updateDownloadPct,
                            errorMessage = updateError,
                            onDownloadAndInstall = {
                                updateError = null
                                updateScope.launch {
                                    updateDownloadPct = 0
                                    val res = AppUpdater.downloadApk(this@MainActivity, rel) { pct ->
                                        updateDownloadPct = pct
                                    }
                                    updateDownloadPct = null
                                    res.onSuccess { file ->
                                        when (val launched = AppUpdater.installApk(this@MainActivity, file)) {
                                            AppUpdater.InstallLaunchResult.Launched -> showUpdatePrompt = false
                                            AppUpdater.InstallLaunchResult.NeedsUnknownSourcesPermission -> {
                                                updateError = "Allow 'Install unknown apps' in Android Settings, then retry."
                                            }
                                            is AppUpdater.InstallLaunchResult.Error -> {
                                                updateError = launched.message
                                            }
                                        }
                                    }.onFailure { err ->
                                        updateError = err.message ?: "Download failed"
                                    }
                                }
                            },
                            onDismiss = { showUpdatePrompt = false },
                        )
                    }

                        }
                    }
                    if (useWideCanvas) {
                        TvFixedCanvas(overscanPadding = 0.dp) {
                            renderContent()
                        }
                    } else {
                        renderContent()
                    }
                    LaunchedEffect(gateState, needsStreamRefresh, activePlayer?.chatId, activePlayer?.messageId) {
                        if (gateState is GateState.Ready && needsStreamRefresh && activePlayer != null) {
                            val req = activePlayer
                            val refreshedUrl = withContext(Dispatchers.IO) {
                                runCatching {
                                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = true).getOrNull()
                                    api?.getStreamUrl(
                                        chatId = req.chatId,
                                        messageId = req.messageId,
                                        filename = req.title,
                                    )?.url
                                }.getOrNull()
                            }
                            if (!refreshedUrl.isNullOrBlank() && refreshedUrl != req.streamUrl) {
                                playerRequest = req.copy(streamUrl = refreshedUrl)
                            }
                            needsStreamRefresh = false
                        }
                    }
                    if (gateState is GateState.Ready && activePlayer != null && !needsStreamRefresh) {
                        TvPlayerScreen(
                            request = activePlayer,
                            onClose = { playerRequest = null },
                            onOpenExternalVlc = { resumeMs ->
                                val fakeMsg = CoreMessage(
                                    chatId = activePlayer.chatId,
                                    messageId = activePlayer.messageId,
                                    senderName = "",
                                    text = activePlayer.title,
                                    date = 0L,
                                    links = emptyList(),
                                    media = CoreMedia(
                                        kind = "video",
                                        filename = activePlayer.title,
                                        mimeType = activePlayer.mimeType ?: "",
                                        sizeBytes = activePlayer.fileSize,
                                        durationSecs = activePlayer.durationSec,
                                        width = 0,
                                        height = 0,
                                        dcId = 0,
                                        docId = 0L,
                                        accessHash = 0L,
                                        fileRefB64 = "",
                                        hasThumb = false,
                                    ),
                                )
                                playerRequest = null
                                launchVlc(fakeMsg, activePlayer.streamUrl, resumeMs)
                            },
                        )
                    }
                }
            }
        }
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

    private fun requestNotificationPermissionIfNeeded() {
        if (askedNotificationPermission) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                askedNotificationPermission = true
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        private const val KEY_VLC_CHAT_ID = "pending_vlc_chat_id"
        private const val KEY_VLC_MESSAGE_ID = "pending_vlc_message_id"
        private const val KEY_VLC_TITLE = "pending_vlc_title"
        private const val KEY_VLC_FILENAME = "pending_vlc_filename"
        private const val KEY_VLC_DURATION_MS = "pending_vlc_duration_ms"
    }
}
