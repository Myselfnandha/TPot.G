package com.tgpowersuite.app.tv.ui

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.AppUpdater
import com.tgpowersuite.app.core.CoreApiClient
import com.tgpowersuite.app.data.CredentialStore
import com.tgpowersuite.app.ui.AuthDialogs
import com.tgpowersuite.app.ui.ThemeManager
import kotlinx.coroutines.launch
import java.io.File

class TvSettingsFragment : Fragment() {

    private var availableRelease: AppUpdater.ReleaseInfo? = null
    private var pendingInstallApk: File? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return inflater.inflate(R.layout.activity_tv_settings, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Apply TV theme
        ThemeManager.applyTheme(requireActivity(), TgPowerApp.instance.credentialStore)

        val store = TgPowerApp.instance.credentialStore

        // Theme row -> opens theme picker
        view.findViewById<View>(R.id.settingsRowTheme).setOnClickListener {
            val container = view.findViewById<View>(R.id.settingsThemeOptionsContainer)
            container.visibility = if (container.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        // Theme chips
        val optionsContainer = view.findViewById<ViewGroup>(R.id.settingsThemeOptionsContainer)
        val themeChips = (0 until optionsContainer.childCount)
            .mapNotNull { optionsContainer.getChildAt(it) as? TextView }
            .map { it to it.text.toString() }

        var activeTheme = ThemeManager.currentTheme(store).displayName
        val tvActive = view.findViewById<TextView>(R.id.tvActiveThemeBadge)
        tvActive.text = activeTheme

        fun selectTheme(name: String) {
            activeTheme = name
            tvActive.text = name
            themeChips.forEach { (chipView, label) ->
                val selected = label == name
                chipView.isActivated = selected
                chipView.setBackgroundResource(if (selected) R.drawable.tv_card_focused else R.drawable.tv_status_pill)
            }
            // Persist selection (maps to nearest SuiteTheme key)
            val key = when (name) {
                "Cyber Emerald" -> CredentialStore.THEME_CYBER_EMERALD
                "Crimson Neon" -> CredentialStore.THEME_CRIMSON_NEON
                "Midnight Obsidian" -> CredentialStore.THEME_MIDNIGHT_OBSIDIAN
                else -> CredentialStore.THEME_CYBER_EMERALD
            }
            store.suiteTheme = key
        }

        themeChips.forEach { (chipView, label) ->
            chipView.setOnClickListener { selectTheme(label) }
        }
        selectTheme(activeTheme)

        // Pool row -> expand slots
        val tvPoolCount = view.findViewById<TextView>(R.id.tvSettingsPoolCount)
        val poolContainer = view.findViewById<ViewGroup>(R.id.settingsPoolContainer)
        val btnRefreshPool = view.findViewById<MaterialButton>(R.id.btnSettingsRefreshPool)

        fun refreshTurboPool(showToast: Boolean) {
            btnRefreshPool.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                val accountsRes = runCatching {
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                    api.getAccounts()
                }
                btnRefreshPool.isEnabled = true
                accountsRes.onSuccess { accounts ->
                    val authorized = accounts.filter { it.authorized }
                    tvPoolCount.text = "${authorized.size} active"
                    val slotViews = (0 until poolContainer.childCount)
                        .mapNotNull { poolContainer.getChildAt(it) as? TextView }
                        .filter { it.id != R.id.btnSettingsRefreshPool }
                    slotViews.forEachIndexed { idx, tv ->
                        val acc = accounts.firstOrNull { it.slot == idx }
                        tv.text = if (acc != null && acc.authorized) {
                            val handle = acc.username?.let { "@$it" } ?: acc.name
                            "${acc.slot} · $handle"
                        } else {
                            "$idx · empty"
                        }
                    }
                    if (showToast && isAdded) {
                        Toast.makeText(
                            requireContext(),
                            "Turbo Pool refreshed (${authorized.size} active)",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }.onFailure { err ->
                    if (showToast && isAdded) {
                        Toast.makeText(
                            requireContext(),
                            err.message ?: "Failed to refresh pool",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }

        view.findViewById<View>(R.id.settingsRowPool).setOnClickListener {
            poolContainer.visibility = if (poolContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        btnRefreshPool.setOnClickListener {
            refreshTurboPool(showToast = true)
        }
        refreshTurboPool(showToast = false)

        // Player row -> expand radios
        view.findViewById<View>(R.id.settingsRowPlayer).setOnClickListener {
            val container = view.findViewById<View>(R.id.settingsPlayerContainer)
            container.visibility = if (container.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        val rbAuto = view.findViewById<CompoundButton>(R.id.rbPlayerAuto)
        val rbVlc = view.findViewById<CompoundButton>(R.id.rbPlayerVlc)
        val rbMx = view.findViewById<CompoundButton>(R.id.rbPlayerMx)
        val rbChooser = view.findViewById<CompoundButton>(R.id.rbPlayerChooser)
        val currentPlayer = store.preferredPlayerPackage?.takeIf { it.isNotEmpty() } ?: "Auto (Best installed: VLC / MX)"
        val tvPlayerValue = view.findViewById<TextView>(R.id.tvSettingsPlayerValue)
        tvPlayerValue.text = currentPlayer
        listOf(rbAuto to "Auto (Best installed: VLC / MX)",
               rbVlc to "VLC for Android",
               rbMx to "MX Player (Pro / Free)",
               rbChooser to "System Chooser (Ask every time)").forEach { (rb, label) ->
            rb.isChecked = label == currentPlayer
            rb.setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    tvPlayerValue.text = label
                    store.preferredPlayerPackage = label
                }
            }
        }

        // Cache row -> expand slider
        view.findViewById<View>(R.id.settingsRowCache).setOnClickListener {
            val container = view.findViewById<View>(R.id.settingsCacheContainer)
            container.visibility = if (container.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        val slider = view.findViewById<com.google.android.material.slider.Slider>(R.id.sliderDiskCacheCap)
        val tvCacheCap = view.findViewById<TextView>(R.id.tvCacheCapValue)
        val tvCacheUsage = view.findViewById<TextView>(R.id.tvCacheHealthUsage)
        slider.addOnChangeListener { _, value, _ ->
            tvCacheCap.text = "${value.toInt()} MB"
        }
        view.findViewById<MaterialButton>(R.id.btnSettingsClearCache).setOnClickListener {
            tvCacheUsage.text = "RAM 18 MB · Disk 0 MB"
        }

        // Sniffer row -> expand poll modes
        view.findViewById<View>(R.id.settingsRowSniffer).setOnClickListener {
            val container = view.findViewById<View>(R.id.settingsSnifferContainer)
            container.visibility = if (container.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        val pollGroup = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleSnifferPollMode)
        val tvSnifferValue = view.findViewById<TextView>(R.id.tvSettingsSnifferValue)
        pollGroup.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) {
                val label = when (pollGroup.checkedButtonId) {
                    R.id.btnPoll5m -> "5 min"
                    R.id.btnPoll15m -> "15 min"
                    else -> "Live"
                }
                tvSnifferValue.text = "ON · $label"
            }
        }

        // API credentials
        val tvApiSummary = view.findViewById<TextView>(R.id.tvSettingsApiSummary)
        fun refreshApiSummary() {
            tvApiSummary.text = if (store.hasApiCredentials()) {
                val hashPreview = store.apiHash.take(4) + "••••" + store.apiHash.takeLast(4)
                "api_id: ${store.apiId} · api_hash: $hashPreview (Keystore)"
            } else {
                "api_id not configured"
            }
        }
        refreshApiSummary()
        view.findViewById<MaterialButton>(R.id.btnSettingsEditApi).setOnClickListener {
            AuthDialogs.showApiCredentialsDialog(
                context = requireContext(),
                initialApiId = store.apiId,
                initialApiHash = store.apiHash,
            ) { newId, newHash ->
                store.setApiCredentials(newId, newHash)
                refreshApiSummary()
                Toast.makeText(requireContext(), "API credentials updated", Toast.LENGTH_SHORT).show()
            }
        }
        view.findViewById<MaterialButton>(R.id.btnSettingsClearApi).setOnClickListener {
            MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
                .setTitle("Clear Telegram API Credentials?")
                .setMessage("You will need to re-enter api_id and api_hash to connect.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    store.clearApiCredentials()
                    refreshApiSummary()
                    Toast.makeText(requireContext(), "API credentials cleared", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        // Backend LAN Sync
        setupBackendLanSync(view, store)

        // App Updates
        setupAppUpdates(view)
    }

    override fun onResume() {
        super.onResume()
        val pending = pendingInstallApk ?: return
        val ctx = context ?: return
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
            ctx.packageManager.canRequestPackageInstalls()
        ) {
            pendingInstallApk = null
            view?.let { launchInstaller(it, pending) }
        }
    }

    private fun setupBackendLanSync(rootView: View, store: CredentialStore) {
        val tvSummary = rootView.findViewById<TextView>(R.id.tvBackendLanSummary)
        val tvBadge = rootView.findViewById<TextView>(R.id.tvBackendLanStatusBadge)
        val btnEdit = rootView.findViewById<MaterialButton>(R.id.btnSettingsEditLan)
        val btnTest = rootView.findViewById<MaterialButton>(R.id.btnSettingsTestLan)
        val btnClear = rootView.findViewById<MaterialButton>(R.id.btnSettingsClearLan)

        fun refreshLanSummary() {
            if (store.hasBackendLanConfig()) {
                val tokenNote = if (store.backendAuthToken.isNotBlank()) "token set" else "no token"
                tvSummary.text = "${store.backendLanUrl} ($tokenNote)"
                tvBadge.text = "SET"
            } else {
                tvSummary.text = "Not configured (using local MTProto dialogs)"
                tvBadge.text = "OFF"
            }
        }
        refreshLanSummary()

        btnEdit.setOnClickListener {
            val ctx = requireContext()
            val pad = (16 * resources.displayMetrics.density).toInt()
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
            }
            val etUrl = EditText(ctx).apply {
                hint = "LAN Server URL (e.g. http://192.168.1.10:8088)"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setText(store.backendLanUrl)
                setSingleLine(true)
            }
            val etToken = EditText(ctx).apply {
                hint = "Device / API Token (not Telegram session)"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(store.backendAuthToken)
                setSingleLine(true)
            }
            container.addView(etUrl)
            container.addView(etToken)

            MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
                .setTitle("Backend LAN Sync")
                .setMessage("Enter your desktop/server LAN URL (not 127.0.0.1) and Device / API Token.")
                .setView(container)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save") { _, _ ->
                    store.backendLanUrl = etUrl.text?.toString().orEmpty()
                    store.backendAuthToken = etToken.text?.toString().orEmpty()
                    refreshLanSummary()
                    Toast.makeText(
                        ctx,
                        if (store.hasBackendLanConfig()) "LAN settings saved" else "LAN settings cleared",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                .show()
        }

        btnTest.setOnClickListener {
            val url = store.backendLanUrl
            if (url.isBlank()) {
                Toast.makeText(requireContext(), "Configure LAN Server URL first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnTest.isEnabled = false
            tvBadge.text = "..."
            tvSummary.text = "Testing $url/api/system/health..."
            viewLifecycleOwner.lifecycleScope.launch {
                val res = CoreApiClient.checkBackendReachability(url, store.backendAuthToken)
                if (!isAdded) return@launch
                btnTest.isEnabled = true
                if (res.reachable) {
                    tvBadge.text = "OK"
                    tvSummary.text = "${store.backendLanUrl} · Reachable (${res.latencyMs} ms)"
                    Toast.makeText(requireContext(), "Backend reachable (${res.latencyMs} ms)", Toast.LENGTH_SHORT).show()
                } else {
                    tvBadge.text = "ERR"
                    tvSummary.text = "${store.backendLanUrl} · ${res.error ?: res.status}"
                    Toast.makeText(requireContext(), "Unreachable: ${res.error ?: res.status}", Toast.LENGTH_LONG).show()
                }
            }
        }

        btnClear.setOnClickListener {
            store.clearBackendLanConfig()
            refreshLanSummary()
            Toast.makeText(requireContext(), "Backend LAN sync cleared", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupAppUpdates(rootView: View) {
        val ctx = requireContext()
        val tvVersion = rootView.findViewById<TextView>(R.id.tvUpdateCurrentVersion)
        val tvStatus = rootView.findViewById<TextView>(R.id.tvUpdateStatus)
        val switchAuto = rootView.findViewById<MaterialSwitch>(R.id.switchAutoCheckUpdates)
        val btnCheck = rootView.findViewById<MaterialButton>(R.id.btnCheckUpdates)
        val btnInstall = rootView.findViewById<MaterialButton>(R.id.btnInstallUpdate)

        tvVersion.text = "v${AppUpdater.currentVersionName()}"
        tvStatus.text = "Installed: v${AppUpdater.currentVersionName()}"

        switchAuto.isChecked = AppUpdater.isAutoCheckEnabled(ctx)
        switchAuto.setOnCheckedChangeListener { _, isChecked ->
            AppUpdater.setAutoCheckEnabled(requireContext(), isChecked)
            Toast.makeText(
                requireContext(),
                if (isChecked) "Auto-check updates enabled" else "Auto-check updates disabled",
                Toast.LENGTH_SHORT,
            ).show()
        }

        fun runCheck(userInitiated: Boolean) {
            btnCheck.isEnabled = false
            if (userInitiated) {
                tvStatus.text = "Checking GitHub releases..."
            }
            viewLifecycleOwner.lifecycleScope.launch {
                val result = AppUpdater.checkForUpdates(requireContext())
                if (!isAdded) return@launch
                btnCheck.isEnabled = true

                when (result) {
                    is AppUpdater.UpdateCheckResult.UpdateAvailable -> {
                        availableRelease = result.release
                        tvStatus.text = "Update available: ${result.release.tagName} (${result.release.assetName})"
                        btnInstall.visibility = View.VISIBLE
                        btnInstall.isEnabled = true
                        btnInstall.text = "Install Update"
                        if (userInitiated) {
                            Toast.makeText(
                                requireContext(),
                                "Update ${result.release.tagName} available",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                    is AppUpdater.UpdateCheckResult.UpToDate -> {
                        availableRelease = null
                        btnInstall.visibility = View.GONE
                        tvStatus.text = "Up to date (v${result.currentVersion})"
                        if (userInitiated) {
                            Toast.makeText(
                                requireContext(),
                                "Up to date (v${result.currentVersion})",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                    is AppUpdater.UpdateCheckResult.Error -> {
                        if (userInitiated) {
                            tvStatus.text = result.message
                            Toast.makeText(requireContext(), result.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }

        btnCheck.setOnClickListener { runCheck(userInitiated = true) }

        btnInstall.setOnClickListener {
            val release = availableRelease ?: return@setOnClickListener
            btnCheck.isEnabled = false
            btnInstall.isEnabled = false
            btnInstall.text = "Downloading..."
            tvStatus.text = "Downloading ${release.assetName}..."

            viewLifecycleOwner.lifecycleScope.launch {
                val downloadRes = AppUpdater.downloadApk(requireContext(), release) { pct ->
                    if (isAdded) {
                        btnInstall.text = "Downloading $pct%"
                        tvStatus.text = "Downloading ${release.assetName} ($pct%)"
                    }
                }
                if (!isAdded) return@launch
                btnCheck.isEnabled = true
                btnInstall.isEnabled = true
                btnInstall.text = "Install Update"

                downloadRes.onSuccess { apkFile ->
                    launchInstaller(rootView, apkFile)
                }.onFailure { err ->
                    val msg = err.message ?: "Download failed"
                    tvStatus.text = msg
                    Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        if (AppUpdater.isAutoCheckEnabled(ctx)) {
            runCheck(userInitiated = false)
        }
    }

    private fun launchInstaller(rootView: View, apkFile: File) {
        val tvStatus = rootView.findViewById<TextView>(R.id.tvUpdateStatus)
        when (val res = AppUpdater.installApk(requireContext(), apkFile)) {
            AppUpdater.InstallLaunchResult.Launched -> {
                pendingInstallApk = null
                tvStatus.text = "Installer launched for ${apkFile.name}"
            }
            AppUpdater.InstallLaunchResult.NeedsUnknownSourcesPermission -> {
                pendingInstallApk = apkFile
                tvStatus.text = "Allow 'Install unknown apps' in Settings, then return here."
                Toast.makeText(
                    requireContext(),
                    "Grant 'Install unknown apps' permission to continue",
                    Toast.LENGTH_LONG,
                ).show()
            }
            is AppUpdater.InstallLaunchResult.Error -> {
                tvStatus.text = res.message
                Toast.makeText(requireContext(), res.message, Toast.LENGTH_LONG).show()
            }
        }
    }
}
