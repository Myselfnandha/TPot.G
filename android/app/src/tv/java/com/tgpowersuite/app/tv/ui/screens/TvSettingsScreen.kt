package com.tgpowersuite.app.tv.ui.screens

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.tgpowersuite.app.TgPowerApp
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
    autoTimeTheme: Boolean = false,
    dayTheme: TPotThemeMode = TPotThemeMode.LIGHT,
    nightTheme: TPotThemeMode = TPotThemeMode.CYBER_EMERALD,
    onToggleAutoTimeTheme: (Boolean) -> Unit = {},
    onSelectDayTheme: (TPotThemeMode) -> Unit = {},
    onSelectNightTheme: (TPotThemeMode) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val creds = TgPowerApp.instance.credentialStore
    val tvPrefs = remember { context.getSharedPreferences("tv_ui_prefs", Context.MODE_PRIVATE) }
    var useVlc by remember { mutableStateOf(creds.preferredPlayerPackage != null) }
    var diagStatus by remember { mutableStateOf("Ready") }
    val slot0 = creds.getAccountMetadata(0)
    val accountSummary = if (slot0 != null) {
        "${slot0.name} (${slot0.username?.let { "@$it" } ?: slot0.phone ?: "Authorized"})"
    } else {
        "Not signed in"
    }

    TvSettingsContent(
        currentTheme = currentTheme,
        useVlcPlayer = useVlc,
        accountSummary = accountSummary,
        initialLanUrl = creds.backendLanUrl,
        initialLanToken = creds.backendAuthToken,
        diagStatus = diagStatus,
        onSelectTheme = onSelectTheme,
        autoTimeTheme = autoTimeTheme,
        dayTheme = dayTheme,
        nightTheme = nightTheme,
        onToggleAutoTimeTheme = onToggleAutoTimeTheme,
        onSelectDayTheme = onSelectDayTheme,
        onSelectNightTheme = onSelectNightTheme,
        initialAudioLang = tvPrefs.getString("audio_lang", "Tamil -> English -> Regional -> File's default") ?: "Tamil -> English -> Regional -> File's default",
        initialSubtitleLang = tvPrefs.getString("subtitle_lang", "English -> Tamil -> Hindi -> Any (Default)") ?: "English -> Tamil -> Hindi -> Any (Default)",
        initialMultiAccount = tvPrefs.getBoolean("multi_account", true),
        initialSaveCompleted = tvPrefs.getBoolean("save_completed", false),
        onAudioLangChange = { tvPrefs.edit().putString("audio_lang", it).apply() },
        onSubtitleLangChange = { tvPrefs.edit().putString("subtitle_lang", it).apply() },
        onMultiAccountChange = { tvPrefs.edit().putBoolean("multi_account", it).apply() },
        onSaveCompletedChange = { tvPrefs.edit().putBoolean("save_completed", it).apply() },
        onSelectPlayer = { vlc ->
            useVlc = vlc
            creds.preferredPlayerPackage = if (vlc) "org.videolan.vlc" else null
        },
        onLogout = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull()?.logout(0)
                    creds.clearAccountMetadata(0)
                }
                sessionVm.evaluateStartupGate()
            }
        },
        onClearCache = {
            scope.launch {
                withContext(Dispatchers.IO) {
                    TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull()?.clearCache()
                }
                Toast.makeText(context, "Stream cache cleared", Toast.LENGTH_SHORT).show()
            }
        },
        onSaveLanConfig = { url, token ->
            creds.backendLanUrl = url
            creds.backendAuthToken = token
            Toast.makeText(context, "LAN backend saved", Toast.LENGTH_SHORT).show()
        },
        onRunHealthCheck = {
            scope.launch {
                diagStatus = "Checking..."
                val health = withContext(Dispatchers.IO) {
                    runCatching {
                        TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow().getHealth()
                    }.getOrNull()
                }
                diagStatus = if (health != null) "Healthy · Active accounts: ${health.activeAccounts}" else "Core unreachable"
            }
        },
    )
}
