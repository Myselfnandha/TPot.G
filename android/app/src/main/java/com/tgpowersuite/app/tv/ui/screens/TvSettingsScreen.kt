package com.tgpowersuite.app.tv.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.AppUpdater
import com.tgpowersuite.app.data.CredentialStore
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.tv.ui.TvAppUpdateController
import com.tgpowersuite.app.tv.ui.TvTempCacheCleaner
import com.tgpowersuite.app.tv.ui.models.TvUpdateState
import com.tgpowersuite.app.tv.ui.theme.TPotThemeMode
import com.tgpowersuite.app.ui.MainSessionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun TvSettingsScreen(
    currentTheme: TPotThemeMode,
    onSelectTheme: (TPotThemeMode) -> Unit,
    sessionVm: MainSessionViewModel,
    updateController: TvAppUpdateController,
    autoTimeTheme: Boolean = false,
    dayTheme: TPotThemeMode = TPotThemeMode.ONYX_DARK,
    nightTheme: TPotThemeMode = TPotThemeMode.MIDNIGHT_EMERALD,
    onToggleAutoTimeTheme: (Boolean) -> Unit = {},
    onSelectDayTheme: (TPotThemeMode) -> Unit = {},
    onSelectNightTheme: (TPotThemeMode) -> Unit = {},
    onRegisterDownFromHeader: ((() -> Boolean)?) -> Unit = {},
    headerFocusRequester: FocusRequester? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val creds = TgPowerApp.instance.credentialStore
    val tvPrefs = remember { context.getSharedPreferences("tv_ui_prefs", Context.MODE_PRIVATE) }

    var useExternalPlayer by remember {
        mutableStateOf(creds.tvPlayerEngine == CredentialStore.TV_ENGINE_EXTERNAL)
    }
    val availableExternalPlayers = remember(context) {
        ExternalPlayerLauncher.getInstalledPlayers(context).mapNotNull { player ->
            player.packageName?.let { pkg -> pkg to player.displayName }
        }
    }
    var preferredExternalPlayer by remember(availableExternalPlayers) {
        mutableStateOf(
            creds.preferredPlayerPackage?.takeIf { saved ->
                availableExternalPlayers.any { it.first == saved }
            },
        )
    }
    var decoderMode by remember { mutableStateOf(creds.tvDecoderMode) }
    var subtitleSizeSp by remember { mutableStateOf(creds.tvSubtitleSizeSp) }
    var diagStatus by remember { mutableStateOf("Ready") }
    var telemetryMetrics by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    fun refreshDiagnostics() {
        scope.launch {
            diagStatus = "Checking..."
            val (health, telemetry) = withContext(Dispatchers.IO) {
                val api = runCatching {
                    TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                }.getOrNull()
                val h = api?.let { runCatching { it.getHealth() }.getOrNull() }
                val t = api?.let { runCatching { it.getTelemetry() }.getOrNull() }
                h to t
            }
            diagStatus = if (health != null) "Healthy · Active accounts: ${health.activeAccounts}" else "Core unreachable"
            telemetryMetrics = if (telemetry != null) {
                val totalCacheHits = telemetry.ramCacheHits + telemetry.diskCacheHits
                listOf(
                    "Chunks served" to "${telemetry.chunksServed} (${"%.1f".format(telemetry.bytesDeliveredMb)} MB)",
                    "Avg latency" to "${"%.1f".format(telemetry.avgLatencyMs)} ms (last ${telemetry.lastLatencyMs} ms)",
                    "Timeouts / Retries" to "${telemetry.timeouts} / ${telemetry.retries}",
                    "Flood waits / Errors" to "${telemetry.floodWaits} / ${telemetry.errors}",
                    "DC disconnects" to "${telemetry.dcDisconnects}",
                    "Cache hits (RAM / Disk)" to "$totalCacheHits (${telemetry.ramCacheHits} / ${telemetry.diskCacheHits})",
                    "Active streams / Runner drops" to "${telemetry.activeStreams} / ${telemetry.runnerDrops}",
                )
            } else {
                emptyList()
            }
        }
    }

    val slot0 = creds.getAccountMetadata(0)
    val accountSummary = if (slot0 != null) {
        "${slot0.name} (${slot0.username?.let { "@$it" } ?: slot0.phone ?: "Authorized"})"
    } else {
        "Not signed in"
    }

    val currentVersion = AppUpdater.currentVersionName()
    val pendingRelease = updateController.availableRelease
    val downloadPct = updateController.downloadPercent

    val secondarySlots = (1..CredentialStore.MAX_SLOT).filter { slot ->
        creds.getAccountMetadata(slot)?.authorized == true
    }

    TvSettingsContent(
        currentTheme = currentTheme,
        useExternalPlayer = useExternalPlayer,
        accountSummary = accountSummary,
        secondaryAccountCount = secondarySlots.size,
        diagStatus = diagStatus,
        onSelectTheme = onSelectTheme,
        onToggleExternalPlayer = { enabled ->
            useExternalPlayer = enabled
            creds.tvPlayerEngine = if (enabled) {
                CredentialStore.TV_ENGINE_EXTERNAL
            } else {
                CredentialStore.TV_ENGINE_EXOPLAYER
            }
        },
        onLogout = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    val api = runCatching {
                        TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull()
                    }.getOrNull()
                    for (slot in CredentialStore.MAX_SLOT downTo 0) {
                        if (slot == 0 || creds.getAccountMetadata(slot)?.authorized == true) {
                            runCatching { api?.logout(slot) }
                            creds.clearAccountMetadata(slot)
                        }
                    }
                }
                sessionVm.evaluateStartupGate()
            }
        },
        onClearCache = {
            scope.launch {
                val result = TvTempCacheCleaner.clearTemporaryCacheDetailed(
                    context = context,
                    ensureCore = true,
                )
                val msg = when {
                    result.coreCleared && result.dirsCleared -> "Stream & temporary cache cleared"
                    result.coreCleared -> "Stream cache cleared"
                    result.dirsCleared -> "Local temp cache cleared (core unreachable)"
                    else -> "Core unavailable; cache not cleared"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        },
        onRunHealthCheck = { refreshDiagnostics() },
        autoTimeTheme = autoTimeTheme,
        dayTheme = dayTheme,
        nightTheme = nightTheme,
        onToggleAutoTimeTheme = onToggleAutoTimeTheme,
        onSelectDayTheme = onSelectDayTheme,
        onSelectNightTheme = onSelectNightTheme,
        initialAudioLang = tvPrefs.getString("audio_lang", "Tamil -> English -> Regional -> File's default")
            ?: "Tamil -> English -> Regional -> File's default",
        initialSubtitleLang = tvPrefs.getString("subtitle_lang", "English -> Tamil -> Hindi -> Any (Default)")
            ?: "English -> Tamil -> Hindi -> Any (Default)",
        onAudioLangChange = { tvPrefs.edit().putString("audio_lang", it).apply() },
        onSubtitleLangChange = { tvPrefs.edit().putString("subtitle_lang", it).apply() },
        appVersion = currentVersion,
        autoUpdateEnabled = updateController.autoUpdateEnabled,
        minorUpdatesEnabled = updateController.minorUpdatesEnabled,
        updateStatusText = updateController.statusText,
        availableUpdateTag = pendingRelease?.tagName,
        availableUpdateNotes = pendingRelease?.releaseNotes,
        updateDownloadPercent = downloadPct,
        onToggleAutoUpdate = { enabled -> updateController.setAutoUpdate(enabled) },
        onToggleMinorUpdates = { enabled -> updateController.setMinorUpdates(enabled) },
        onCheckForUpdates = {
            updateController.checkForUpdates(
                autoDownload = false,
                showPillOnFound = false,
            )
        },
        onDownloadAndInstallUpdate = {
            updateController.downloadAndInstall(closePromptOnLaunch = false)
        },
        telemetryEnabled = updateController.telemetryEnabled,
        onToggleTelemetry = { enabled -> updateController.setTelemetry(enabled) },
        preferredExternalPlayer = preferredExternalPlayer,
        availableExternalPlayers = availableExternalPlayers,
        onSelectPreferredExternalPlayer = { pkg ->
            preferredExternalPlayer = pkg
            creds.preferredPlayerPackage = pkg
        },
        decoderMode = decoderMode,
        subtitleSizeSp = subtitleSizeSp,
        onSelectDecoderMode = { mode ->
            decoderMode = mode
            creds.tvDecoderMode = mode
        },
        onSelectSubtitleSize = { size ->
            subtitleSizeSp = size
            creds.tvSubtitleSizeSp = size
        },
        updateState = TvUpdateState(
            autoUpdateEnabled = updateController.autoUpdateEnabled,
            minorUpdatesEnabled = updateController.minorUpdatesEnabled,
            telemetryEnabled = updateController.telemetryEnabled,
            currentVersion = currentVersion,
            availableVersion = pendingRelease?.tagName,
            isChecking = updateController.isChecking,
            isDownloading = downloadPct != null,
            downloadProgress = downloadPct,
            downloadedApkPath = updateController.readyUpdate?.apkFile?.absolutePath,
            statusMessage = updateController.statusText,
        ),
        updateReadyToInstall = updateController.isReadyToInstall,
        onInstallUpdate = {
            updateController.installReady(closePromptOnLaunch = false, openPromptOnError = false)
        },
        telemetryMetrics = telemetryMetrics,
        onEnterSystem = { refreshDiagnostics() },
        onRegisterDownFromHeader = onRegisterDownFromHeader,
        headerFocusRequester = headerFocusRequester,
    )
}
