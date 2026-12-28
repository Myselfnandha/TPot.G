package com.tgpowersuite.app.tv.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.AppUpdater
import com.tgpowersuite.app.core.CoreApiException
import com.tgpowersuite.app.data.AccountMetadata
import com.tgpowersuite.app.data.CredentialStore
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.tv.ui.TvAppUpdateController
import com.tgpowersuite.app.tv.ui.TvTempCacheCleaner
import com.tgpowersuite.app.tv.ui.components.TvPrimaryButton
import com.tgpowersuite.app.tv.ui.components.TvSecondaryButton
import com.tgpowersuite.app.tv.ui.components.requestFocusWithRetry
import com.tgpowersuite.app.tv.ui.models.TvUpdateState
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import com.tgpowersuite.app.tv.ui.theme.TPotThemeMode
import com.tgpowersuite.app.ui.MainSessionViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
    var accountRefreshTick by remember { mutableIntStateOf(0) }
    var addAccountSlot by remember { mutableStateOf<Int?>(null) }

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

    val secondaryAccounts = remember(accountRefreshTick) {
        (1..CredentialStore.MAX_SLOT).mapNotNull { slot ->
            val meta = creds.getAccountMetadata(slot)
            if (meta?.authorized == true) {
                val handle = meta.username?.let { "@$it" } ?: meta.phone ?: "Authorized"
                val label = meta.name.ifBlank { "Account" }
                slot to "$label ($handle)"
            } else {
                null
            }
        }
    }
    val nextFreeSlot = remember(accountRefreshTick) {
        (1..CredentialStore.MAX_SLOT).firstOrNull { slot ->
            creds.getAccountMetadata(slot)?.authorized != true
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    TvSettingsContent(
        currentTheme = currentTheme,
        useExternalPlayer = useExternalPlayer,
        accountSummary = accountSummary,
        secondaryAccountCount = secondaryAccounts.size,
        secondaryAccounts = secondaryAccounts,
        canAddSecondaryAccount = nextFreeSlot != null,
        onAddSecondaryAccount = nextFreeSlot?.let { slot -> { addAccountSlot = slot } },
        onRemoveSecondaryAccount = { slot ->
            scope.launch {
                withContext(Dispatchers.IO) {
                    val api = runCatching {
                        TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull()
                    }.getOrNull()
                    runCatching { api?.logout(slot) }
                }
                creds.clearAccountMetadata(slot)
                accountRefreshTick++
                Toast.makeText(context, "Removed Slot $slot account", Toast.LENGTH_SHORT).show()
            }
        },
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

    val activeAddSlot = addAccountSlot
    if (activeAddSlot != null) {
        TvAddSecondaryAccountOverlay(
            slot = activeAddSlot,
            onDismiss = { addAccountSlot = null },
            onAuthorized = { meta ->
                creds.saveAccountMetadata(meta)
                accountRefreshTick++
                addAccountSlot = null
                Toast.makeText(context, "Secondary account connected (Slot ${meta.slot})", Toast.LENGTH_SHORT).show()
            },
        )
    }
    }
}

@Composable
private fun TvAddSecondaryAccountOverlay(
    slot: Int,
    onDismiss: () -> Unit,
    onAuthorized: (AccountMetadata) -> Unit,
) {
    val p = LocalTPotPalette.current
    val scope = rememberCoroutineScope()
    val refreshFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }

    var qrBitmap by remember(slot) { mutableStateOf<ImageBitmap?>(null) }
    var qrStatus by remember(slot) { mutableStateOf("Generating QR code...") }
    var errorMsg by remember(slot) { mutableStateOf<String?>(null) }
    var loginTokenId by remember(slot) { mutableStateOf("") }
    var twoFaRequired by remember(slot) { mutableStateOf(false) }
    var twoFaHint by remember(slot) { mutableStateOf<String?>(null) }
    var twoFaPassword by remember(slot) { mutableStateOf("") }
    var twoFaBusy by remember(slot) { mutableStateOf(false) }
    var refreshNonce by remember(slot) { mutableIntStateOf(0) }

    BackHandler(enabled = true) { onDismiss() }

    LaunchedEffect(slot) {
        requestFocusWithRetry(cancelFocus)
    }

    LaunchedEffect(slot, refreshNonce, twoFaRequired) {
        if (twoFaRequired) return@LaunchedEffect
        qrBitmap = null
        qrStatus = "Generating QR code for Slot $slot..."
        errorMsg = null

        val api = runCatching {
            TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
        }.getOrElse { err ->
            qrStatus = "Core unavailable. Press Refresh QR."
            errorMsg = err.message ?: "Failed to connect to MTProto core"
            return@LaunchedEffect
        }

        val initial = runCatching { api.startQrLogin(slot = slot) }.getOrElse { err ->
            if (err is CancellationException) throw err
            qrStatus = "Failed to generate QR code."
            errorMsg = err.message ?: "QR login start failed"
            return@LaunchedEffect
        }

        when {
            initial.isAuthorized -> {
                onAuthorized(
                    AccountMetadata(
                        slot = slot,
                        userId = initial.userId,
                        name = initial.name,
                        username = initial.username,
                        phone = initial.phone,
                        isPremium = initial.isPremium,
                        authorized = true,
                    ),
                )
                return@LaunchedEffect
            }
            initial.isTwoFactorRequired -> {
                loginTokenId = initial.loginTokenId.orEmpty()
                twoFaHint = initial.hint
                twoFaRequired = true
                return@LaunchedEffect
            }
        }

        val url = initial.url.orEmpty()
        val tok = initial.loginTokenId.orEmpty()
        if (url.isBlank() || tok.isBlank()) {
            qrStatus = "Invalid QR token from core."
            return@LaunchedEffect
        }

        loginTokenId = tok
        qrBitmap = withContext(Dispatchers.Default) { generateSecondaryQrBitmap(url, 420).asImageBitmap() }
        qrStatus = "Scan with Telegram → Settings → Devices → Link Desktop Device"
        var lastUrl = url
        var pollDelayMs = 2_000L
        var consecutiveErrors = 0

        while (isActive && !twoFaRequired) {
            delay(pollDelayMs)
            val pollResult = runCatching { api.pollQrLogin(slot = slot, loginTokenId = loginTokenId) }
            val err = pollResult.exceptionOrNull()
            if (err != null) {
                if (err is CancellationException) throw err
                consecutiveErrors++
                if (err is CoreApiException && err.isFloodWait) {
                    val waitSec = (err.retryAfterSeconds ?: 10L).coerceAtLeast(1L)
                    errorMsg = "Rate limited by Telegram. Waiting ${waitSec}s..."
                    delay(waitSec * 1_000L)
                    continue
                }
                errorMsg = err.message ?: "QR polling failed"
                if (consecutiveErrors >= 5) {
                    qrStatus = "QR polling paused. Press Refresh QR."
                    break
                }
                pollDelayMs = 3_000L
                continue
            }
            consecutiveErrors = 0
            errorMsg = null
            pollDelayMs = 2_000L
            val res = pollResult.getOrThrow()
            when {
                res.isAuthorized -> {
                    onAuthorized(
                        AccountMetadata(
                            slot = slot,
                            userId = res.userId,
                            name = res.name,
                            username = res.username,
                            phone = res.phone,
                            isPremium = res.isPremium,
                            authorized = true,
                        ),
                    )
                    return@LaunchedEffect
                }
                res.isTwoFactorRequired -> {
                    loginTokenId = res.loginTokenId.orEmpty().ifBlank { loginTokenId }
                    twoFaHint = res.hint
                    twoFaRequired = true
                    return@LaunchedEffect
                }
                res.status.equals("expired", ignoreCase = true) -> {
                    qrStatus = "QR code expired. Press Refresh QR."
                    break
                }
                !res.url.isNullOrBlank() && res.url != lastUrl -> {
                    lastUrl = res.url
                    qrBitmap = withContext(Dispatchers.Default) {
                        generateSecondaryQrBitmap(lastUrl, 420).asImageBitmap()
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(30f)
            .background(Color.Black.copy(alpha = 0.82f)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .padding(24.dp),
            shape = RoundedCornerShape(18.dp),
            color = p.bgSurface,
            shadowElevation = 16.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "Add Secondary Account · Slot $slot",
                    color = p.textPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                if (twoFaRequired) {
                    Text(
                        text = if (!twoFaHint.isNullOrBlank()) {
                            "Two-factor password required (Hint: $twoFaHint)"
                        } else {
                            "Enter your Telegram two-factor password"
                        },
                        color = p.textSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                    )
                    OutlinedTextField(
                        value = twoFaPassword,
                        onValueChange = { twoFaPassword = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("2FA Password") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    errorMsg?.let {
                        Text(text = it, color = p.danger, fontSize = 12.sp, textAlign = TextAlign.Center)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvSecondaryButton(
                            label = "Cancel",
                            icon = Icons.Rounded.Close,
                            onClick = onDismiss,
                            compact = true,
                        )
                        TvPrimaryButton(
                            label = if (twoFaBusy) "Verifying..." else "Verify",
                            enabled = !twoFaBusy && twoFaPassword.isNotBlank(),
                            compact = true,
                            onClick = {
                                if (twoFaBusy) return@TvPrimaryButton
                                twoFaBusy = true
                                errorMsg = null
                                scope.launch {
                                    val res = runCatching {
                                        val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                                        api.verifyTwoFactor(slot = slot, password = twoFaPassword, loginTokenId = loginTokenId)
                                    }
                                    twoFaBusy = false
                                    res.onSuccess { auth ->
                                        onAuthorized(
                                            AccountMetadata(
                                                slot = slot,
                                                userId = auth.userId,
                                                name = auth.name,
                                                username = auth.username,
                                                phone = auth.phone,
                                                isPremium = auth.isPremium,
                                                authorized = true,
                                            ),
                                        )
                                    }.onFailure { err ->
                                        if (err is CancellationException) throw err
                                        errorMsg = err.message ?: "2FA verification failed"
                                    }
                                }
                            },
                        )
                    }
                } else {
                    Text(
                        text = qrStatus,
                        color = p.textSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                    )
                    Box(
                        modifier = Modifier
                            .size(220.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                            .border(1.dp, p.borderSubtle, RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        val bmp = qrBitmap
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = "QR code for Slot $slot login",
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(10.dp),
                            )
                        } else {
                            CircularProgressIndicator(color = p.accent)
                        }
                    }
                    errorMsg?.let {
                        Text(text = it, color = p.danger, fontSize = 12.sp, textAlign = TextAlign.Center)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvSecondaryButton(
                            label = "Refresh QR",
                            icon = Icons.Rounded.Refresh,
                            modifier = Modifier.focusRequester(refreshFocus),
                            onClick = { refreshNonce++ },
                            compact = true,
                        )
                        TvSecondaryButton(
                            label = "Cancel",
                            icon = Icons.Rounded.Close,
                            modifier = Modifier.focusRequester(cancelFocus),
                            onClick = onDismiss,
                            compact = true,
                        )
                    }
                }
            }
        }
    }
}

private fun generateSecondaryQrBitmap(content: String, sizePx: Int): Bitmap {
    val hints = mapOf(EncodeHintType.MARGIN to 1)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    val pixels = IntArray(sizePx * sizePx) { i ->
        val x = i % sizePx
        val y = i / sizePx
        if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
}
