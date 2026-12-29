package com.tgpowersuite.app.tv.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.tgpowersuite.app.BuildConfig
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.AppUpdater
import com.tgpowersuite.app.core.ConnectivityMonitor
import com.tgpowersuite.app.core.CoreApiException
import com.tgpowersuite.app.core.CoreMedia
import com.tgpowersuite.app.core.CoreMessage
import com.tgpowersuite.app.core.TelemetryClient
import com.tgpowersuite.app.core.rememberConnectivityMonitor
import com.tgpowersuite.app.data.CredentialStore
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.tv.ui.auth.TvAuthGateScreen
import com.tgpowersuite.app.tv.ui.components.LocalTvLastFocus
import com.tgpowersuite.app.tv.ui.components.TvBrandLogo
import com.tgpowersuite.app.tv.ui.components.TvFixedCanvas
import com.tgpowersuite.app.tv.ui.components.TvIconButton
import com.tgpowersuite.app.tv.ui.components.TvLastFocusHolder
import com.tgpowersuite.app.tv.ui.components.TvMtprotoBootingScreen
import com.tgpowersuite.app.tv.ui.components.TvNavTab
import com.tgpowersuite.app.tv.ui.components.TvSecondaryButton
import com.tgpowersuite.app.tv.ui.components.TvTopHeader
import com.tgpowersuite.app.tv.ui.components.TvUpdateBadgePill
import com.tgpowersuite.app.tv.ui.components.TvUpdatePromptDialog
import com.tgpowersuite.app.tv.ui.components.requestFocusWithRetry
import com.tgpowersuite.app.tv.ui.models.TvAccountBadge
import com.tgpowersuite.app.tv.ui.models.TvMediaItem
import com.tgpowersuite.app.tv.ui.player.TvPlayerRequest
import com.tgpowersuite.app.tv.ui.player.TvPlayerRequestSaver
import com.tgpowersuite.app.tv.ui.player.TvPlayerScreen
import com.tgpowersuite.app.tv.ui.screens.LocalTvBackHandler
import com.tgpowersuite.app.tv.ui.screens.LocalTvOnResume
import com.tgpowersuite.app.tv.ui.screens.TvCinemaScreen
import com.tgpowersuite.app.tv.ui.screens.TvSettingsScreen
import com.tgpowersuite.app.tv.ui.screens.findNextEpisode
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import com.tgpowersuite.app.tv.ui.theme.TPotTheme
import com.tgpowersuite.app.tv.ui.theme.TPotThemeMode
import com.tgpowersuite.app.tv.ui.theme.isDaytimeNow
import com.tgpowersuite.app.tv.ui.theme.resolveAdaptiveTheme
import com.tgpowersuite.app.ui.GateState
import com.tgpowersuite.app.ui.MainSessionViewModel
import com.tgpowersuite.app.update.ApkUpdateInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Shared Compose state holder keeping OTA update checks, downloads, install prompts,
 * and updater/telemetry preferences synchronized between [TvAppShell] and [TvSettingsScreen].
 */
class TvAppUpdateController(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    var availableRelease by mutableStateOf<AppUpdater.ReleaseInfo?>(null)
        private set
    var readyUpdate by mutableStateOf<ApkUpdateInstaller.ReadyUpdate?>(null)
        private set
    var isChecking by mutableStateOf(false)
        private set
    var downloadPercent by mutableStateOf<Int?>(null)
        private set
    var statusText by mutableStateOf("Press Check for updates")
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set
    var showPrompt by mutableStateOf(false)
        private set
    var showStartupPill by mutableStateOf(false)
        private set
    var autoUpdateEnabled by mutableStateOf(AppUpdater.isAutoCheckEnabled(appContext))
        private set
    var minorUpdatesEnabled by mutableStateOf(AppUpdater.isMinorUpdatesEnabled(appContext))
        private set
    var telemetryEnabled by mutableStateOf(TelemetryClient.isEnabled(appContext))
        private set

    private var needsUnknownSourcesPermission = false
    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var checkToken = 0L
    private var downloadToken = 0L

    val isReadyToInstall: Boolean
        get() = readyUpdate?.apkFile?.exists() == true

    fun clearPermissionErrorIfGranted() {
        if (!needsUnknownSourcesPermission) return
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            appContext.packageManager.canRequestPackageInstalls()
        if (granted) {
            needsUnknownSourcesPermission = false
            if (errorMessage == UNKNOWN_SOURCES_ERROR) {
                errorMessage = null
            }
            if (statusText == UNKNOWN_SOURCES_ERROR) {
                statusText = readyUpdate?.takeIf { it.apkFile.exists() }?.let {
                    "Update ${it.release.tagName} ready to install"
                } ?: availableRelease?.let {
                    "Update ${it.tagName} available"
                } ?: "Press Check for updates"
            }
        }
    }

    fun setAutoUpdate(enabled: Boolean) {
        autoUpdateEnabled = enabled
        AppUpdater.setAutoCheckEnabled(appContext, enabled)
    }

    fun setMinorUpdates(enabled: Boolean) {
        minorUpdatesEnabled = enabled
        AppUpdater.setMinorUpdatesEnabled(appContext, enabled)
        checkForUpdates(autoDownload = autoUpdateEnabled, showPillOnFound = true)
    }

    fun setTelemetry(enabled: Boolean) {
        telemetryEnabled = enabled
        TelemetryClient.setEnabled(appContext, enabled)
    }

    fun dismissPrompt() {
        showPrompt = false
    }

    fun dismissStartupPill() {
        showStartupPill = false
    }

    fun checkForUpdates(autoDownload: Boolean, showPillOnFound: Boolean = true) {
        if (downloadJob?.isActive == true) return
        checkJob?.cancel()
        val token = ++checkToken
        checkJob = scope.launch {
            isChecking = true
            errorMessage = null
            statusText = "Checking GitHub Releases..."
            try {
                val (res, ready) = ApkUpdateInstaller.checkAndMaybeDownload(
                    context = appContext,
                    autoDownload = autoDownload,
                    onProgress = { pct ->
                        if (isActive && checkToken == token) downloadPercent = pct
                    },
                )
                if (!isActive || checkToken != token) return@launch
                downloadPercent = null
                when (res) {
                    is AppUpdater.UpdateCheckResult.UpdateAvailable -> {
                        availableRelease = res.release
                        readyUpdate = ready
                        statusText = if (ready != null) {
                            "Update ${res.release.tagName} ready to install"
                        } else {
                            "Update ${res.release.tagName} available"
                        }
                        if (showPillOnFound) {
                            showStartupPill = true
                        }
                    }
                    is AppUpdater.UpdateCheckResult.UpToDate -> {
                        availableRelease = null
                        readyUpdate = null
                        showStartupPill = false
                        showPrompt = false
                        statusText = "Up to date (latest ${res.latestTag ?: res.currentVersion})"
                    }
                    is AppUpdater.UpdateCheckResult.Error -> {
                        errorMessage = res.message
                        statusText = res.message
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                if (checkToken == token) {
                    downloadPercent = null
                    isChecking = false
                    checkJob = null
                }
            }
        }
    }

    fun openPromptOrInstall() {
        val ready = readyUpdate
        if (ready != null && ready.apkFile.exists()) {
            installReady(ready, closePromptOnLaunch = false, openPromptOnError = true)
        } else {
            errorMessage = null
            showPrompt = true
        }
    }

    fun downloadAndInstall(closePromptOnLaunch: Boolean = false) {
        errorMessage = null
        val rel = availableRelease
        val cached = readyUpdate
        if (cached != null && cached.apkFile.exists() &&
            (rel == null || cached.release.tagName == rel.tagName)
        ) {
            installReady(cached, closePromptOnLaunch = closePromptOnLaunch, openPromptOnError = false)
            return
        }
        val targetRel = rel ?: return
        if (downloadJob?.isActive == true) return
        checkJob?.cancel()
        checkJob = null
        checkToken++
        isChecking = false
        val token = ++downloadToken
        downloadJob = scope.launch {
            downloadPercent = 0
            statusText = "Downloading ${targetRel.tagName}..."
            try {
                val res = AppUpdater.downloadApk(appContext, targetRel) { pct ->
                    if (isActive && downloadToken == token) downloadPercent = pct
                }
                if (!isActive || downloadToken != token) return@launch
                downloadPercent = null
                res.onSuccess { file ->
                    val ready = ApkUpdateInstaller.ReadyUpdate(targetRel, file)
                    availableRelease = targetRel
                    readyUpdate = ready
                    statusText = "Update ${targetRel.tagName} ready to install"
                    showStartupPill = true
                    installReady(ready, closePromptOnLaunch = closePromptOnLaunch, openPromptOnError = false)
                }.onFailure { err ->
                    val msg = formatUpdateInstallError(err.message ?: "Download failed")
                    errorMessage = msg
                    statusText = msg
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                if (downloadToken == token) {
                    downloadPercent = null
                    downloadJob = null
                }
            }
        }
    }

    fun installReady(
        target: ApkUpdateInstaller.ReadyUpdate? = readyUpdate,
        closePromptOnLaunch: Boolean = false,
        openPromptOnError: Boolean = false,
    ) {
        val ready = target ?: return
        if (!ready.apkFile.exists()) {
            readyUpdate = null
            val msg = "Downloaded APK file not found"
            errorMessage = msg
            statusText = msg
            if (openPromptOnError) showPrompt = true
            return
        }
        when (val launched = ApkUpdateInstaller.launchInstaller(appContext, ready.apkFile)) {
            ApkUpdateInstaller.InstallResult.Launched -> {
                needsUnknownSourcesPermission = false
                errorMessage = null
                statusText = "Installer launched for ${ready.release.tagName}"
                showStartupPill = false
                if (closePromptOnLaunch) showPrompt = false
            }
            ApkUpdateInstaller.InstallResult.NeedsUnknownSourcesPermission -> {
                needsUnknownSourcesPermission = true
                errorMessage = UNKNOWN_SOURCES_ERROR
                statusText = UNKNOWN_SOURCES_ERROR
                if (openPromptOnError) showPrompt = true
            }
            is ApkUpdateInstaller.InstallResult.Error -> {
                needsUnknownSourcesPermission = false
                val msg = formatUpdateInstallError(launched.message)
                errorMessage = msg
                statusText = msg
                if (openPromptOnError) showPrompt = true
            }
        }
    }

    private fun formatUpdateInstallError(raw: String): String {
        val looksLikeSigningMismatch =
            raw.contains("sign", ignoreCase = true) ||
                raw.contains("cert", ignoreCase = true) ||
                raw.contains("incompatible", ignoreCase = true) ||
                raw.contains("conflict", ignoreCase = true)
        return if (looksLikeSigningMismatch) {
            if (BuildConfig.DEBUG) {
                "Installed app uses a different signing key (debug vs release). Reinstall matching release APK."
            } else {
                "APK signing certificate does not match the installed app. Uninstall and reinstall if switching between debug, release, or CI builds."
            }
        } else {
            raw
        }
    }

    companion object {
        private const val UNKNOWN_SOURCES_ERROR =
            "Allow 'Install unknown apps' in Android Settings, then retry."
    }
}

/**
 * Shared Compose shell hosting auth gate, adaptive theming, top navigation,
 * Cinema/Settings screens, OTA update prompt, and built-in TV player overlay.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvAppShell(
    sessionVm: MainSessionViewModel,
    useFixedCanvas: Boolean,
    applySystemBarInsets: Boolean,
    onLaunchExternalVlc: (msg: CoreMessage, streamUrl: String, resumePositionMs: Long) -> Unit,
    onSessionReady: () -> Unit = {},
    onRegisterDpadFocusRecovery: ((() -> Boolean)?) -> Unit = {},
) {
    val context = LocalContext.current
    val updateScope = rememberCoroutineScope()
    val creds = TgPowerApp.instance.credentialStore
    val updateController = remember(context, updateScope) {
        TvAppUpdateController(context, updateScope)
    }

    LaunchedEffect(Unit) {
        if (!BuildConfig.DEBUG && updateController.autoUpdateEnabled) {
            updateController.checkForUpdates(
                autoDownload = true,
                showPillOnFound = true,
            )
        }
    }

    val uiPrefs = remember(context) { context.getSharedPreferences("tv_ui_prefs", Context.MODE_PRIVATE) }
    var themeMode by remember { mutableStateOf(TPotThemeMode.fromKey(creds.suiteTheme)) }
    var autoTimeTheme by remember { mutableStateOf(uiPrefs.getBoolean("auto_time_theme", false)) }
    var dayTheme by remember { mutableStateOf(TPotThemeMode.fromKey(uiPrefs.getString("day_theme", TPotThemeMode.ONYX_DARK.key))) }
    var nightTheme by remember { mutableStateOf(TPotThemeMode.fromKey(uiPrefs.getString("night_theme", TPotThemeMode.MIDNIGHT_EMERALD.key))) }
    var isDayClock by remember { mutableStateOf(isDaytimeNow()) }

    LaunchedEffect(autoTimeTheme) {
        while (autoTimeTheme) {
            isDayClock = isDaytimeNow()
            delay(60_000L)
        }
    }

    val effectiveTheme = resolveAdaptiveTheme(autoTimeTheme, themeMode, dayTheme, nightTheme, isDayClock)
    val gateState by sessionVm.gateState.collectAsState()

    val connectivityMonitor = rememberConnectivityMonitor()
    val connectivityState by connectivityMonitor.state.collectAsState()
    var wasOffline by remember { mutableStateOf(!connectivityState.isOnline) }
    var showBackOnlineBanner by remember { mutableStateOf(false) }
    var isReconnecting by remember { mutableStateOf(false) }
    var retryJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(connectivityState.isOnline) {
        if (!connectivityState.isOnline) {
            wasOffline = true
            showBackOnlineBanner = false
        } else if (wasOffline) {
            wasOffline = false
            isReconnecting = false
            showBackOnlineBanner = true
            if (gateState is GateState.Ready) {
                sessionVm.refreshAccountsAndHealth()
            } else if (gateState is GateState.Error) {
                sessionVm.evaluateStartupGate()
            }
            delay(2_500L)
            showBackOnlineBanner = false
        }
    }

    fun retryConnectivity() {
        if (retryJob?.isActive == true) return
        retryJob = updateScope.launch {
            isReconnecting = true
            try {
                val refreshed = connectivityMonitor.refreshNow()
                withContext(Dispatchers.IO) {
                    runCatching {
                        TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = true).getOrNull()?.getHealth()
                    }
                }
                if (gateState is GateState.Ready) {
                    sessionVm.refreshAccountsAndHealth()
                } else if (gateState is GateState.Error && refreshed.isOnline) {
                    sessionVm.evaluateStartupGate()
                }
                delay(350L)
            } finally {
                isReconnecting = false
                retryJob = null
            }
        }
    }

    var sawOnboarding by remember { mutableStateOf(false) }
    var onboardingBrandRect by remember { mutableStateOf<Rect?>(null) }
    var runBrandGlide by remember { mutableStateOf(false) }
    val brandGlideProgress = remember { Animatable(0f) }

    LaunchedEffect(gateState) {
        if (gateState !is GateState.Ready && gateState !is GateState.Checking && gateState !is GateState.StartingCore) {
            sawOnboarding = true
        }
        if (gateState is GateState.Ready) {
            if (sawOnboarding) {
                sawOnboarding = false
                runBrandGlide = true
                brandGlideProgress.snapTo(0f)
                brandGlideProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
                )
                runBrandGlide = false
            }
            onSessionReady()
        }
    }

    var activeTab by rememberSaveable {
        mutableStateOf(
            runCatching {
                TvNavTab.valueOf(uiPrefs.getString("active_tab", TvNavTab.CINEMA.name) ?: TvNavTab.CINEMA.name)
            }.getOrDefault(TvNavTab.CINEMA),
        )
    }
    var playerRequest by rememberSaveable(stateSaver = TvPlayerRequestSaver) {
        mutableStateOf<TvPlayerRequest?>(null)
    }
    var needsStreamRefresh by remember { mutableStateOf(playerRequest != null) }
    var loadedChatVideos by remember { mutableStateOf<List<TvMediaItem>>(emptyList()) }
    var nextEpisodeJob by remember { mutableStateOf<Job?>(null) }
    var showBootAnim by remember { mutableStateOf(true) }
    val bootProgress = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        delay(280L)
        bootProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 550, easing = FastOutSlowInEasing),
        )
        showBootAnim = false
    }

    // Registered before renderContent()/overlays so child LocalTvBackHandler overlays win LIFO Back dispatch.
    BackHandler(enabled = gateState is GateState.Ready && playerRequest == null && !updateController.showPrompt && activeTab != TvNavTab.CINEMA) {
        if (BuildConfig.DEBUG) {
            Log.d("TvFocusTrace", "tab_back_to_cinema from=$activeTab")
        }
        activeTab = TvNavTab.CINEMA
        uiPrefs.edit().putString("active_tab", TvNavTab.CINEMA.name).apply()
    }

    LaunchedEffect(playerRequest == null) {
        if (playerRequest == null) {
            nextEpisodeJob?.cancel()
            nextEpisodeJob = null
        }
    }

    fun playOrFallbackToMedia3(msg: CoreMessage, streamUrl: String, resumePositionMs: Long = 0L) {
        val title = msg.media?.filename?.takeIf { it.isNotBlank() }
            ?: msg.text.ifBlank { "Video #${msg.messageId}" }
        val req = TvPlayerRequest(
            title = title,
            streamUrl = streamUrl,
            chatId = msg.chatId,
            messageId = msg.messageId,
            durationSec = msg.media?.durationSecs ?: 0,
            resumePositionMs = resumePositionMs,
            fileSize = msg.media?.sizeBytes ?: 0L,
            mimeType = msg.media?.mimeType,
        )
        val installedPackages = ExternalPlayerLauncher.getInstalledPlayers(context)
            .mapNotNull { it.packageName }
            .toSet()
        val preferredPkg = creds.preferredPlayerPackage
        val hasExternal = (!preferredPkg.isNullOrBlank() && preferredPkg in installedPackages) ||
            installedPackages.isNotEmpty()
        if (!hasExternal) {
            Toast.makeText(context, "No external player installed; opening built-in player", Toast.LENGTH_SHORT).show()
            playerRequest = req
        } else {
            onLaunchExternalVlc(msg, streamUrl, resumePositionMs)
        }
    }

    fun playByEnginePreference(req: TvPlayerRequest) {
        playerRequest = req
    }

    TPotTheme(mode = effectiveTheme) {
        val p = LocalTPotPalette.current
        val activePlayer = playerRequest
        val baseDensity = LocalDensity.current

        val rootModifier = Modifier
            .fillMaxSize()
            .background(p.bgRoot)
            .let { mod ->
                if (applySystemBarInsets) {
                    mod.statusBarsPadding().navigationBarsPadding().imePadding()
                } else {
                    mod
                }
            }

        BoxWithConstraints(modifier = rootModifier) {
            val shouldUseFixedCanvas = useFixedCanvas ||
                (maxWidth > maxHeight && (maxWidth.value * baseDensity.density) >= 1280f)

            val renderContent: @Composable () -> Unit = {
                val lastFocusHolder = remember { TvLastFocusHolder() }
                LaunchedEffect(activeTab) {
                    if (BuildConfig.DEBUG) {
                        Log.d("TvFocusTrace", "tab_changed tab=$activeTab")
                    }
                    lastFocusHolder.clear()
                }
                CompositionLocalProvider(
                    LocalTvLastFocus provides lastFocusHolder,
                    LocalTvBackHandler provides { enabled, onBack ->
                        BackHandler(
                            enabled = enabled && activePlayer == null && !updateController.showPrompt,
                            onBack = {
                                if (BuildConfig.DEBUG) {
                                    Log.d("TvFocusTrace", "local_back_invoked tab=$activeTab")
                                }
                                onBack()
                            },
                        )
                    },
                    LocalTvOnResume provides { onResume ->
                        val currentOnResume by rememberUpdatedState(onResume)
                        val resumeOwner = LocalLifecycleOwner.current
                        DisposableEffect(resumeOwner) {
                            val observer = LifecycleEventObserver { _, event ->
                                if (event == Lifecycle.Event.ON_RESUME) {
                                    currentOnResume()
                                }
                            }
                            resumeOwner.lifecycle.addObserver(observer)
                            onDispose { resumeOwner.lifecycle.removeObserver(observer) }
                        }
                    },
                ) {
                    var shellHasFocus by remember { mutableStateOf(false) }
                    Box(
                        modifier = Modifier.fillMaxSize().onFocusChanged {
                            shellHasFocus = it.hasFocus
                            if (BuildConfig.DEBUG) {
                                Log.d("TvFocusTrace", "shell_focus hasFocus=${it.hasFocus} tab=$activeTab player=${activePlayer != null}")
                            }
                        },
                    ) {
                        when {
                            gateState is GateState.Checking || gateState is GateState.StartingCore -> {
                                TvMtprotoBootingScreen(
                                    statusText = if (gateState is GateState.Checking) {
                                        "Restoring Telegram session..."
                                    } else {
                                        "Booting MTProto Engine..."
                                    },
                                )
                            }

                            gateState !is GateState.Ready -> {
                                TvAuthGateScreen(
                                    gateState = gateState,
                                    sessionVm = sessionVm,
                                    brandIconAlpha = if (runBrandGlide) 0f else 1f,
                                    onBrandIconPositioned = { rect -> onboardingBrandRect = rect },
                                )
                            }

                            else -> {
                                val slot0 = creds.getAccountMetadata(0)
                                val userLabel = slot0?.username?.let { "@$it" }
                                    ?: slot0?.name?.takeIf { it.isNotBlank() }
                                    ?: "Authorized"
                                var accountAvatarBitmap by remember(slot0?.userId) {
                                    mutableStateOf<ImageBitmap?>(null)
                                }
                                LaunchedEffect(slot0?.userId) {
                                    val uid = slot0?.userId?.takeIf { it > 0L } ?: return@LaunchedEffect
                                    val loaded = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull()
                                                ?: return@runCatching null
                                            val bytes = api.fetchChatPhotoBytes(chatId = uid)
                                                ?: return@runCatching null
                                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                        }.getOrNull()
                                    }
                                    if (loaded != null) {
                                        accountAvatarBitmap = loaded
                                    }
                                }

                                val activeHeaderFocus = remember { FocusRequester() }
                                var previousActiveTab by remember { mutableStateOf(activeTab) }
                                var onDownToCinema by remember { mutableStateOf<(() -> Boolean)?>(null) }
                                var onDownToSettings by remember { mutableStateOf<(() -> Boolean)?>(null) }
                                var resumeTick by remember { mutableIntStateOf(0) }
                                val isWindowFocused = LocalWindowInfo.current.isWindowFocused
                                val lifecycleOwner = LocalLifecycleOwner.current

                                LaunchedEffect(activeTab) {
                                    val returningFromSettings =
                                        previousActiveTab != TvNavTab.CINEMA && activeTab == TvNavTab.CINEMA
                                    previousActiveTab = activeTab
                                    if (returningFromSettings && activePlayer == null && !updateController.showPrompt) {
                                        withFrameNanos { }
                                        val ok = requestFocusWithRetry(activeHeaderFocus)
                                        if (BuildConfig.DEBUG) {
                                            Log.d("TvFocusTrace", "restore_header_on_cinema ok=$ok")
                                        }
                                    }
                                }

                                DisposableEffect(lifecycleOwner) {
                                    val observer = LifecycleEventObserver { _, event ->
                                        if (event == Lifecycle.Event.ON_RESUME) {
                                            resumeTick++
                                            updateController.clearPermissionErrorIfGranted()
                                        }
                                    }
                                    lifecycleOwner.lifecycle.addObserver(observer)
                                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                                }

                                val focusManager = LocalFocusManager.current
                                val recoverFocus: () -> Boolean = {
                                    if (lastFocusHolder.restore()) {
                                        true
                                    } else {
                                        val focusedHeader = runCatching {
                                            activeHeaderFocus.requestFocus()
                                            true
                                        }.getOrDefault(false)
                                        if (focusedHeader) {
                                            true
                                        } else {
                                            runCatching { focusManager.moveFocus(FocusDirection.Next) }.getOrDefault(false)
                                        }
                                    }
                                }

                                val currentActivePlayer by rememberUpdatedState(activePlayer)
                                val currentShowPrompt by rememberUpdatedState(updateController.showPrompt)
                                val currentShellHasFocus by rememberUpdatedState(shellHasFocus)
                                val currentRecoverFocus by rememberUpdatedState(recoverFocus)

                                DisposableEffect(Unit) {
                                    onRegisterDpadFocusRecovery {
                                        if (currentActivePlayer == null && !currentShowPrompt && !currentShellHasFocus) {
                                            currentRecoverFocus()
                                        } else {
                                            false
                                        }
                                    }
                                    onDispose { onRegisterDpadFocusRecovery(null) }
                                }

                                LaunchedEffect(activeTab, activePlayer == null, updateController.showPrompt, isWindowFocused, shellHasFocus, resumeTick) {
                                    // never leave tv with zero focused nodes after overlays or external intents close
                                    if (activePlayer == null && !updateController.showPrompt && isWindowFocused && !shellHasFocus) {
                                        withFrameNanos { }
                                        delay(300L)
                                        if (!shellHasFocus) {
                                            if (!lastFocusHolder.restoreWithRetry(attempts = 3, delayMs = 40L, isFocused = { shellHasFocus })) {
                                                if (!requestFocusWithRetry(activeHeaderFocus, isFocused = { shellHasFocus })) {
                                                    runCatching { focusManager.moveFocus(FocusDirection.Next) }
                                                }
                                            }
                                        }
                                    }
                                }

                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(p.bgRoot)
                                        .onPreviewKeyEvent { ev ->
                                            if (ev.type == KeyEventType.KeyDown && !shellHasFocus &&
                                                activePlayer == null && !updateController.showPrompt &&
                                                (ev.key == Key.DirectionUp || ev.key == Key.DirectionDown ||
                                                    ev.key == Key.DirectionLeft || ev.key == Key.DirectionRight)
                                            ) {
                                                recoverFocus()
                                            } else {
                                                false
                                            }
                                        }
                                        .focusProperties {
                                            val shellCanFocus = activePlayer == null && !updateController.showPrompt
                                            enter = { if (shellCanFocus) FocusRequester.Default else FocusRequester.Cancel }
                                        }
                                        .focusGroup(),
                                ) {
                                    TvTopHeader(
                                        activeTab = activeTab,
                                        onSelectTab = {
                                            activeTab = it
                                            uiPrefs.edit().putString("active_tab", it.name).apply()
                                        },
                                        userLabel = userLabel,
                                        activeTabFocusRequester = activeHeaderFocus,
                                        accountBadge = TvAccountBadge(
                                            name = userLabel,
                                            isConnected = true,
                                        ),
                                        accountAvatarBitmap = accountAvatarBitmap,
                                        updateBadgeLabel = when {
                                            updateController.downloadPercent != null -> "Downloading ${updateController.downloadPercent}%"
                                            updateController.isReadyToInstall -> "Install update"
                                            updateController.availableRelease != null -> "Update ${updateController.availableRelease!!.tagName}"
                                            else -> null
                                        },
                                        updateVersion = updateController.availableRelease?.tagName,
                                        updateReadyToInstall = updateController.isReadyToInstall,
                                        onDownFromHeader = {
                                            val handler = if (activeTab == TvNavTab.CINEMA) onDownToCinema else onDownToSettings
                                            if (handler != null) {
                                                if (!handler.invoke()) {
                                                    lastFocusHolder.restore()
                                                }
                                            } else if (!lastFocusHolder.restore()) {
                                                runCatching { focusManager.moveFocus(FocusDirection.Next) }
                                            }
                                        },
                                        onClickUpdateBadge = {
                                            updateController.openPromptOrInstall()
                                        },
                                    )

                                    Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                                        val isCinemaActive = activeTab == TvNavTab.CINEMA
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .zIndex(if (isCinemaActive) 1f else 0f)
                                                .alpha(if (isCinemaActive) 1f else 0f)
                                                .focusProperties {
                                                    val cinemaCanFocus = isCinemaActive && activePlayer == null && !updateController.showPrompt
                                                    enter = { if (cinemaCanFocus) FocusRequester.Default else FocusRequester.Cancel }
                                                }
                                                .focusGroup(),
                                        ) {
                                            TvCinemaScreen(
                                                isVisible = isCinemaActive && activePlayer == null && !updateController.showPrompt,
                                                onPlayMedia3 = { playByEnginePreference(it) },
                                                onPlayExternalVlc = { msg, url, resumeMs ->
                                                    playOrFallbackToMedia3(msg, url, resumeMs)
                                                },
                                                onFocusHeader = {
                                                    runCatching { activeHeaderFocus.requestFocus() }
                                                },
                                                onRegisterDownFromHeader = { handler ->
                                                    onDownToCinema = handler
                                                },
                                                onVideosChanged = { videos ->
                                                    loadedChatVideos = videos
                                                },
                                                sessionVm = sessionVm,
                                            )
                                        }
                                        if (activeTab == TvNavTab.SETTINGS) {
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
                                                    updateController = updateController,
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
                                                    onRegisterDownFromHeader = { handler ->
                                                        onDownToSettings = handler
                                                    },
                                                    headerFocusRequester = activeHeaderFocus,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (runBrandGlide) {
                            val t = brandGlideProgress.value
                            val startRect = onboardingBrandRect
                            val startSizePx = startRect?.width ?: with(LocalDensity.current) { 48.dp.toPx() }
                            val startX = startRect?.left ?: with(LocalDensity.current) { 260.dp.toPx() }
                            val startY = startRect?.top ?: with(LocalDensity.current) { 180.dp.toPx() }
                            val targetSizePx = with(LocalDensity.current) { 30.dp.toPx() }
                            val targetX = with(LocalDensity.current) { 18.dp.toPx() }
                            val targetY = with(LocalDensity.current) { 12.dp.toPx() }
                            val curX = startX + (targetX - startX) * t
                            val curY = startY + (targetY - startY) * t
                            val curSizeDp = with(LocalDensity.current) { (startSizePx + (targetSizePx - startSizePx) * t).toDp() }
                            val curRadiusDp = with(LocalDensity.current) { (14f + (8f - 14f) * t).dp }
                            Box(
                                modifier = Modifier
                                    .zIndex(20f)
                                    .offset { IntOffset(curX.roundToInt(), curY.roundToInt()) }
                                    .size(curSizeDp)
                                    .shadow((12f * (1f - t)).dp, RoundedCornerShape(curRadiusDp), ambientColor = p.accent, spotColor = p.accent)
                                    .clip(RoundedCornerShape(curRadiusDp))
                                    .background(Brush.linearGradient(listOf(p.accent, p.accentBright)))
                                    .alpha(1f - (t * 0.15f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.PlayArrow,
                                    contentDescription = null,
                                    tint = p.onAccent,
                                    modifier = Modifier.size(curSizeDp * 0.56f),
                                )
                            }
                        }

                        val startupRel = updateController.availableRelease
                        val isReady = updateController.isReadyToInstall
                        val toastCanFocus = activePlayer == null && !updateController.showPrompt
                        AnimatedVisibility(
                            visible = gateState is GateState.Ready &&
                                updateController.showStartupPill &&
                                startupRel != null &&
                                activePlayer == null &&
                                !updateController.showPrompt &&
                                (isReady || updateController.downloadPercent == null),
                            enter = fadeIn() + slideInVertically { it / 2 },
                            exit = fadeOut() + slideOutVertically { it / 2 },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(18.dp)
                                .zIndex(15f)
                                .focusProperties { canFocus = toastCanFocus },
                        ) {
                            Surface(
                                shape = RoundedCornerShape(24.dp),
                                color = p.bgSurface.copy(alpha = 0.96f),
                                shadowElevation = 10.dp,
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    TvUpdateBadgePill(
                                        label = if (isReady) "Install update" else "Update ${startupRel?.tagName.orEmpty()}",
                                        version = startupRel?.tagName,
                                        isReady = isReady,
                                        compact = false,
                                        modifier = Modifier.focusProperties { canFocus = toastCanFocus },
                                        onClick = {
                                            updateController.openPromptOrInstall()
                                        },
                                    )
                                    TvIconButton(
                                        icon = Icons.Rounded.Close,
                                        contentDescription = "Dismiss update prompt",
                                        compact = true,
                                        modifier = Modifier.focusProperties { canFocus = toastCanFocus },
                                        onClick = { updateController.dismissStartupPill() },
                                    )
                                }
                            }
                        }

                        val bannerVisible = (!connectivityState.isOnline || showBackOnlineBanner) && activePlayer == null
                        val bannerCanFocus = bannerVisible && !updateController.showPrompt
                        AnimatedVisibility(
                            visible = bannerVisible,
                            enter = fadeIn() + slideInVertically { it / 2 },
                            exit = fadeOut() + slideOutVertically { it / 2 },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 18.dp, vertical = 18.dp)
                                .zIndex(30f)
                                .focusProperties { canFocus = bannerCanFocus },
                        ) {
                            val onlineRestored = connectivityState.isOnline && showBackOnlineBanner
                            val borderColor = if (onlineRestored) {
                                p.accent.copy(alpha = 0.65f)
                            } else {
                                p.accentAmber.copy(alpha = 0.55f)
                            }
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = p.bgSurface.copy(alpha = 0.96f),
                                border = BorderStroke(1.dp, borderColor),
                                shadowElevation = 12.dp,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .widthIn(min = 240.dp, max = 560.dp)
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (!onlineRestored && isReconnecting) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            color = p.accentAmber,
                                            strokeWidth = 2.dp,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = if (onlineRestored) {
                                                Icons.Rounded.CheckCircle
                                            } else {
                                                Icons.Rounded.WifiOff
                                            },
                                            contentDescription = if (onlineRestored) "Back Online" else "Offline",
                                            tint = if (onlineRestored) p.accent else p.accentAmber,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f, fill = false),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = when {
                                                onlineRestored -> "Back Online"
                                                isReconnecting -> "Reconnecting..."
                                                else -> "Offline"
                                            },
                                            color = p.textPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = if (onlineRestored) {
                                                connectivityState.networkType
                                            } else {
                                                "${connectivityState.networkType} • Down ${ConnectivityMonitor.formatDowntime(connectivityState.downtimeSeconds)}"
                                            },
                                            color = p.textSecondary,
                                            fontSize = 11.sp,
                                        )
                                    }
                                    if (!onlineRestored) {
                                        TvSecondaryButton(
                                            label = if (isReconnecting) "Checking" else "Retry",
                                            onClick = { retryConnectivity() },
                                            enabled = !isReconnecting,
                                            compact = true,
                                            modifier = Modifier.focusProperties { canFocus = bannerCanFocus && !isReconnecting },
                                        )
                                    }
                                }
                            }
                        }

                        if (activePlayer == null && updateController.showPrompt && updateController.availableRelease != null) {
                            val rel = updateController.availableRelease!!
                            TvUpdatePromptDialog(
                                versionTag = rel.tagName,
                                releaseNotes = rel.releaseNotes,
                                downloadPercent = updateController.downloadPercent,
                                errorMessage = updateController.errorMessage,
                                isReady = isReady,
                                onDownloadAndInstall = {
                                    updateController.downloadAndInstall(closePromptOnLaunch = true)
                                },
                                onDismiss = { updateController.dismissPrompt() },
                            )
                        }
                    }
                }
            }

            if (shouldUseFixedCanvas) {
                TvFixedCanvas(overscanPadding = 0.dp) {
                    renderContent()
                }
            } else {
                renderContent()
            }

            if (showBootAnim) {
                val t = bootProgress.value
                val scrimAlpha = (1f - t).coerceIn(0f, 1f)
                val scale = 1.8f + (1f - 1.8f) * t
                val targetX = with(baseDensity) { (-(maxWidth / 2) + 88.dp).toPx() }
                val targetY = with(baseDensity) { (-(maxHeight / 2) + 28.dp).toPx() }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(50f)
                        .focusProperties { canFocus = false },
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = scrimAlpha }
                            .background(p.bgRoot),
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .graphicsLayer {
                                translationX = targetX * t
                                translationY = targetY * t
                                scaleX = scale
                                scaleY = scale
                                alpha = (1f - (t * 0.25f)).coerceIn(0f, 1f)
                            },
                    ) {
                        TvBrandLogo()
                    }
                }
            }

            BackHandler(enabled = activePlayer == null && updateController.showPrompt) {
                updateController.dismissPrompt()
            }

            LaunchedEffect(gateState, needsStreamRefresh, activePlayer?.chatId, activePlayer?.messageId) {
                if (gateState is GateState.Ready && needsStreamRefresh && activePlayer != null) {
                    val req = activePlayer
                    val refreshResult = withContext(Dispatchers.IO) {
                        runCatching {
                            val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = true).getOrThrow()
                            api.getStreamUrl(
                                chatId = req.chatId,
                                messageId = req.messageId,
                                filename = req.title,
                            ).url
                        }
                    }
                    refreshResult.onSuccess { refreshedUrl ->
                        if (refreshedUrl.isNotBlank() && refreshedUrl != req.streamUrl) {
                            playerRequest = req.copy(streamUrl = refreshedUrl)
                        } else if (refreshedUrl.isBlank()) {
                            Toast.makeText(context, "Could not restore video stream. Please retry from library.", Toast.LENGTH_LONG).show()
                            playerRequest = null
                        }
                    }.onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        when {
                            err is CoreApiException && err.isAuthRevoked -> {
                                Toast.makeText(context, "Session expired. Please sign in again.", Toast.LENGTH_LONG).show()
                                playerRequest = null
                                sessionVm.evaluateStartupGate()
                            }
                            err is CoreApiException && err.isFloodWait -> {
                                val waitSec = (err.retryAfterSeconds ?: 30L).coerceAtLeast(1L)
                                Toast.makeText(context, "Rate limited by Telegram. Wait ${waitSec}s before retrying.", Toast.LENGTH_LONG).show()
                                playerRequest = null
                            }
                            else -> {
                                Toast.makeText(context, "Could not restore video stream. Please retry from library.", Toast.LENGTH_LONG).show()
                                playerRequest = null
                            }
                        }
                    }
                    needsStreamRefresh = false
                }
            }

            BackHandler(enabled = gateState is GateState.Ready && activePlayer != null && needsStreamRefresh) {
                playerRequest = null
                needsStreamRefresh = false
            }

            if (gateState is GateState.Ready && activePlayer != null && needsStreamRefresh) {
                val cancelFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) {
                    requestFocusWithRetry(cancelFocus)
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        CircularProgressIndicator(color = p.accentBright)
                        Text(
                            text = "Restoring video stream...",
                            color = Color.White,
                        )
                        TvSecondaryButton(
                            label = "Cancel",
                            onClick = {
                                playerRequest = null
                                needsStreamRefresh = false
                            },
                            modifier = Modifier.focusRequester(cancelFocus),
                            compact = true,
                        )
                    }
                }
            }

            if (gateState is GateState.Ready && activePlayer != null && !needsStreamRefresh) {
                val nextEpisode = remember(activePlayer.chatId, activePlayer.messageId, activePlayer.title, loadedChatVideos) {
                    findNextEpisode(
                        currentChatId = activePlayer.chatId,
                        currentMessageId = activePlayer.messageId,
                        currentTitle = activePlayer.title,
                        items = loadedChatVideos,
                    )
                }
                val nextEpisodeLabel = nextEpisode?.episodeInfo?.let { ep ->
                    String.format(Locale.US, "Next: S%02dE%02d", ep.season, ep.episode)
                }
                val onPlayNextEpisode: (() -> Unit)? = if (nextEpisode != null) {
                    {
                        if (nextEpisodeJob?.isActive != true) {
                            val currentReq = activePlayer
                            val target = nextEpisode
                            val newSessionId = UUID.randomUUID().toString()
                            val newGenerationId = currentReq.generationId + 1L
                            nextEpisodeJob = updateScope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = true).getOrThrow()
                                        api.getStreamUrl(
                                            chatId = target.chatId,
                                            messageId = target.messageId,
                                            filename = target.filename.takeIf { it.isNotBlank() },
                                            sessionId = newSessionId,
                                            generationId = newGenerationId,
                                        )
                                    }
                                }
                                result.onSuccess { stream ->
                                    val stillActive = playerRequest
                                    if (stillActive != null &&
                                        stillActive.chatId == currentReq.chatId &&
                                        stillActive.messageId == currentReq.messageId
                                    ) {
                                        playerRequest = TvPlayerRequest(
                                            title = target.title,
                                            streamUrl = stream.url,
                                            chatId = target.chatId,
                                            messageId = target.messageId,
                                            durationSec = target.durationSecs,
                                            resumePositionMs = 0L,
                                            fileSize = target.sizeBytes,
                                            mimeType = stream.mimeType.takeIf { it.isNotBlank() },
                                            sessionId = newSessionId,
                                            generationId = newGenerationId,
                                            accountSlot = currentReq.accountSlot,
                                        )
                                    }
                                }.onFailure { err ->
                                    if (err is CancellationException) throw err
                                    val msg = when {
                                        err is CoreApiException && err.isAuthRevoked -> {
                                            sessionVm.evaluateStartupGate()
                                            "Session expired. Please sign in again."
                                        }
                                        err is CoreApiException && err.isFloodWait -> {
                                            val waitSec = (err.retryAfterSeconds ?: 30L).coerceAtLeast(1L)
                                            "Rate limited by Telegram. Wait ${waitSec}s before retrying."
                                        }
                                        else -> "Failed to load next episode: ${err.message ?: err::class.java.simpleName}"
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                } else {
                    null
                }
                TvPlayerScreen(
                    request = activePlayer,
                    onClose = { playerRequest = null },
                    nextEpisodeLabel = nextEpisodeLabel,
                    onPlayNextEpisode = onPlayNextEpisode,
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
                                mimeType = activePlayer.mimeType ?: "video/mp4",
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
                        playOrFallbackToMedia3(fakeMsg, activePlayer.streamUrl, resumeMs)
                    },
                )
            }
        }
    }
}
