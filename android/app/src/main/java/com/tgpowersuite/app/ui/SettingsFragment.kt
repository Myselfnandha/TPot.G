package com.tgpowersuite.app.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.AppUpdater
import com.tgpowersuite.app.core.CoreAccount
import com.tgpowersuite.app.core.CoreApiClient
import com.tgpowersuite.app.core.CoreHealth
import com.tgpowersuite.app.core.RustCoreBridge
import com.tgpowersuite.app.core.TelemetryClient
import com.tgpowersuite.app.databinding.FragmentSettingsBinding
import com.tgpowersuite.app.databinding.ItemAccountSlotBinding
import com.tgpowersuite.app.databinding.ItemSuiteThemeBinding
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.service.SnifferWatchlistWorker
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val sessionVm: MainSessionViewModel by activityViewModels()

    private var suppressingListeners = false
    private var availableRelease: AppUpdater.ReleaseInfo? = null
    private var pendingInstallApk: File? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupThemePicker()
        setupApiCredentialsSection()
        setupPlayerPicker()
        setupCacheControl()
        setupSnifferPolling()
        setupBackendLanSync()
        setupAppUpdates()
        setupTelemetry()

        binding.btnSettingsRefreshPool.setOnClickListener {
            sessionVm.refreshAccountsAndHealth()
        }

        observeSessionState()
    }

    override fun onResume() {
        super.onResume()
        refreshApiSummary()
        refreshPlayerLabels()
        sessionVm.refreshAccountsAndHealth()
        retryPendingUpdateInstallIfPermitted()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun observeSessionState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    sessionVm.accounts.collect { accounts ->
                        renderAccountSlots(accounts)
                    }
                }
                launch {
                    sessionVm.health.collect { health ->
                        renderHealth(health)
                    }
                }
            }
        }
    }

    private fun setupThemePicker() {
        val ctx = requireContext()
        val creds = TgPowerApp.instance.credentialStore
        val current = ThemeManager.currentTheme(creds)
        val density = ctx.resources.displayMetrics.density
        val strokeIdlePx = (1f * density).toInt().coerceAtLeast(1)
        val strokeActivePx = (1.75f * density).toInt().coerceAtLeast(2)

        binding.tvActiveThemeBadge.text = current.displayName.uppercase(Locale.US)
        binding.settingsThemeCardsContainer.removeAllViews()

        for (theme in SuiteTheme.entries) {
            val itemBinding = ItemSuiteThemeBinding.inflate(
                layoutInflater,
                binding.settingsThemeCardsContainer,
                false,
            )
            val isSelected = theme == current

            itemBinding.tvThemeName.text = theme.displayName
            itemBinding.tvThemeSubtitle.text = theme.subtitle
            itemBinding.cardSwatchCanvas.setCardBackgroundColor(theme.canvasColor)
            itemBinding.cardSwatchCanvas.strokeColor = if (isSelected) {
                theme.primaryColor
            } else {
                ThemeManager.color(ctx, R.attr.suiteOutline)
            }
            itemBinding.viewSwatchPrimary.backgroundTintList = ColorStateList.valueOf(theme.primaryColor)
            itemBinding.viewSwatchSecondary.backgroundTintList = ColorStateList.valueOf(theme.secondaryColor)

            if (isSelected) {
                itemBinding.cardThemeOption.setCardBackgroundColor(
                    ThemeManager.color(ctx, R.attr.suiteAccentPrimaryContainer),
                )
                itemBinding.cardThemeOption.strokeColor = ThemeManager.color(ctx, R.attr.suiteAccentPrimary)
                itemBinding.cardThemeOption.strokeWidth = strokeActivePx
                itemBinding.tvThemeActiveBadge.text = "ACTIVE"
                itemBinding.tvThemeActiveBadge.setBackgroundResource(R.drawable.bg_pill_badge)
                itemBinding.tvThemeActiveBadge.setTextColor(
                    ThemeManager.color(ctx, R.attr.suiteAccentPrimary),
                )
            } else {
                itemBinding.cardThemeOption.setCardBackgroundColor(
                    ThemeManager.color(ctx, R.attr.suiteSurfaceVariant),
                )
                itemBinding.cardThemeOption.strokeColor = ThemeManager.color(ctx, R.attr.suiteOutline)
                itemBinding.cardThemeOption.strokeWidth = strokeIdlePx
                itemBinding.tvThemeActiveBadge.text = "APPLY"
                itemBinding.tvThemeActiveBadge.setBackgroundResource(R.drawable.bg_pill_badge_outlined)
                itemBinding.tvThemeActiveBadge.setTextColor(
                    ThemeManager.color(ctx, R.attr.suiteTextSecondary),
                )
            }

            itemBinding.root.setOnClickListener {
                if (theme != current) {
                    creds.suiteTheme = theme.key
                    activity?.recreate()
                }
            }
            binding.settingsThemeCardsContainer.addView(itemBinding.root)
        }
    }

    private fun setupApiCredentialsSection() {
        refreshApiSummary()
        binding.btnSettingsEditApi.setOnClickListener {
            val creds = TgPowerApp.instance.credentialStore
            AuthDialogs.showApiCredentialsDialog(
                context = requireContext(),
                initialApiId = creds.apiId,
                initialApiHash = creds.apiHash,
            ) { newId, newHash ->
                creds.setApiCredentials(newId, newHash)
                refreshApiSummary()
                sessionVm.onApiCredentialsSaved()
                Snackbar.make(binding.root, "API credentials updated", Snackbar.LENGTH_SHORT).show()
            }
        }

        binding.btnSettingsClearApi.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
                .setTitle("Clear Telegram API Credentials?")
                .setMessage("You will need to re-enter api_id and api_hash to connect.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    sessionVm.onApiCredentialsCleared()
                    refreshApiSummary()
                }
                .show()
        }
    }

    private fun refreshApiSummary() {
        val b = _binding ?: return
        val creds = TgPowerApp.instance.credentialStore
        b.tvSettingsApiSummary.text = if (creds.hasApiCredentials()) {
            val hashPreview = creds.apiHash.take(4) + "••••" + creds.apiHash.takeLast(4)
            "api_id: ${creds.apiId} • api_hash: $hashPreview (Keystore)"
        } else {
            "Not configured — tap Edit Keys to set api_id & api_hash"
        }
    }

    private fun renderAccountSlots(accounts: List<CoreAccount>) {
        val b = _binding ?: return
        val ctx = requireContext()
        val bySlot = accounts.associateBy { it.slot }
        b.settingsSlotsContainer.removeAllViews()

        for (slot in 0..3) {
            val acc = bySlot[slot] ?: CoreAccount(
                slot = slot,
                connected = false,
                authorized = false,
                userId = 0L,
                name = "",
                username = null,
                phone = null,
                isPremium = false,
                hasSavedSession = false,
            )

            val slotBinding = ItemAccountSlotBinding.inflate(
                layoutInflater,
                b.settingsSlotsContainer,
                false,
            )

            slotBinding.tvSlotTitle.text = if (slot == 0) {
                "Slot 0 · Primary"
            } else {
                "Slot $slot · Turbo Pool"
            }

            when {
                acc.authorized && acc.connected -> {
                    slotBinding.tvSlotStatusBadge.text = "CONNECTED"
                    slotBinding.tvSlotStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge)
                    slotBinding.tvSlotStatusBadge.setTextColor(
                        ThemeManager.color(ctx, R.attr.suiteSuccess),
                    )
                }
                acc.authorized -> {
                    slotBinding.tvSlotStatusBadge.text = "AUTHORIZED"
                    slotBinding.tvSlotStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_outlined)
                    slotBinding.tvSlotStatusBadge.setTextColor(
                        ThemeManager.color(ctx, R.attr.suiteAccentSecondary),
                    )
                }
                acc.hasSavedSession -> {
                    slotBinding.tvSlotStatusBadge.text = "SAVED"
                    slotBinding.tvSlotStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_outlined)
                    slotBinding.tvSlotStatusBadge.setTextColor(
                        ThemeManager.color(ctx, R.attr.suiteWarning),
                    )
                }
                else -> {
                    slotBinding.tvSlotStatusBadge.text = "EMPTY"
                    slotBinding.tvSlotStatusBadge.setBackgroundResource(R.drawable.bg_pill_badge_outlined)
                    slotBinding.tvSlotStatusBadge.setTextColor(
                        ThemeManager.color(ctx, R.attr.suiteTextMuted),
                    )
                }
            }

            slotBinding.tvSlotPremiumBadge.visibility =
                if (acc.authorized && acc.isPremium) View.VISIBLE else View.GONE

            slotBinding.tvSlotAccountInfo.text = if (acc.authorized) {
                buildString {
                    append(acc.name.ifBlank { "Telegram User" })
                    if (!acc.username.isNullOrBlank()) append(" (@").append(acc.username).append(")")
                    if (!acc.phone.isNullOrBlank()) append(" • ").append(acc.phone)
                }
            } else if (acc.hasSavedSession) {
                "Saved session needs re-authorization"
            } else {
                "Not linked — add account to boost range turbo"
            }

            if (acc.authorized) {
                slotBinding.btnSlotAction.text = "Logout"
                slotBinding.btnSlotAction.backgroundTintList =
                    ThemeManager.colorStateList(ctx, R.attr.suiteErrorContainer)
                slotBinding.btnSlotAction.setTextColor(
                    ThemeManager.color(ctx, R.attr.suiteError),
                )
                slotBinding.btnSlotAction.setOnClickListener { confirmLogoutSlot(slot, acc.name) }
            } else {
                slotBinding.btnSlotAction.text = "Login"
                slotBinding.btnSlotAction.backgroundTintList =
                    ThemeManager.colorStateList(ctx, R.attr.suiteAccentPrimary)
                slotBinding.btnSlotAction.setTextColor(
                    ThemeManager.color(ctx, R.attr.suiteOnAccentPrimary),
                )
                slotBinding.btnSlotAction.setOnClickListener {
                    if (!TgPowerApp.instance.credentialStore.hasApiCredentials()) {
                        Snackbar.make(b.root, "Set API credentials first", Snackbar.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    AuthDialogs.showSlotLoginDialog(
                        context = ctx,
                        scope = viewLifecycleOwner.lifecycleScope,
                        slot = slot,
                    ) {
                        sessionVm.refreshAccountsAndHealth()
                        Snackbar.make(b.root, "Slot $slot linked!", Snackbar.LENGTH_SHORT).show()
                    }
                }
            }

            b.settingsSlotsContainer.addView(slotBinding.root)
        }
    }

    private fun confirmLogoutSlot(slot: Int, name: String) {
        val label = name.ifBlank { "Slot $slot" }
        MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
            .setTitle("Logout $label?")
            .setMessage(
                if (slot == 0) {
                    "Logging out Slot 0 (Primary) disconnects your session and returns to sign-in."
                } else {
                    "Removes Slot $slot from the Multi-Account Turbo Pool."
                },
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Logout") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val res = runCatching {
                        val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                        api.logout(slot)
                    }
                    res.onSuccess {
                        TgPowerApp.instance.credentialStore.clearAccountMetadata(slot)
                        sessionVm.refreshAccountsAndHealth()
                        _binding?.let { b ->
                            Snackbar.make(b.root, "Logged out Slot $slot", Snackbar.LENGTH_SHORT).show()
                        }
                    }.onFailure { err ->
                        _binding?.let { b ->
                            Snackbar.make(b.root, err.message ?: "Logout failed", Snackbar.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun setupPlayerPicker() {
        refreshPlayerLabels()
        val creds = TgPowerApp.instance.credentialStore
        suppressingListeners = true
        when (creds.preferredPlayerPackage) {
            ExternalPlayerLauncher.PKG_VLC -> binding.rgExternalPlayer.check(R.id.rbPlayerVlc)
            ExternalPlayerLauncher.PKG_MX_PRO,
            ExternalPlayerLauncher.PKG_MX_FREE -> binding.rgExternalPlayer.check(R.id.rbPlayerMx)
            UiFormatters.PREF_SYSTEM_CHOOSER -> binding.rgExternalPlayer.check(R.id.rbPlayerChooser)
            else -> binding.rgExternalPlayer.check(R.id.rbPlayerAuto)
        }
        suppressingListeners = false

        binding.rgExternalPlayer.setOnCheckedChangeListener { _, checkedId ->
            if (suppressingListeners) return@setOnCheckedChangeListener
            val installed = ExternalPlayerLauncher.getInstalledPlayers(requireContext())
            val mxPkg = installed.firstOrNull {
                it.packageName == ExternalPlayerLauncher.PKG_MX_PRO ||
                    it.packageName == ExternalPlayerLauncher.PKG_MX_FREE
            }?.packageName ?: ExternalPlayerLauncher.PKG_MX_FREE

            creds.preferredPlayerPackage = when (checkedId) {
                R.id.rbPlayerVlc -> ExternalPlayerLauncher.PKG_VLC
                R.id.rbPlayerMx -> mxPkg
                R.id.rbPlayerChooser -> UiFormatters.PREF_SYSTEM_CHOOSER
                else -> null
            }
        }
    }

    private fun refreshPlayerLabels() {
        val b = _binding ?: return
        val installed = ExternalPlayerLauncher.getInstalledPlayers(requireContext())
        val hasVlc = installed.any { it.packageName == ExternalPlayerLauncher.PKG_VLC }
        val mxInstalled = installed.firstOrNull {
            it.packageName == ExternalPlayerLauncher.PKG_MX_PRO ||
                it.packageName == ExternalPlayerLauncher.PKG_MX_FREE
        }
        b.rbPlayerVlc.text = if (hasVlc) "VLC for Android (Installed)" else "VLC for Android (Not installed)"
        b.rbPlayerMx.text = if (mxInstalled != null) {
            "${mxInstalled.displayName} (Installed)"
        } else {
            "MX Player (Not installed)"
        }
    }

    private fun setupCacheControl() {
        val creds = TgPowerApp.instance.credentialStore
        val rawCap = creds.diskCacheCapMb.coerceIn(128, 2048)
        val snappedCap = (((rawCap - 128) + 32) / 64) * 64 + 128

        suppressingListeners = true
        binding.sliderDiskCacheCap.value = snappedCap.toFloat()
        binding.tvCacheCapValue.text = "$snappedCap MB"
        suppressingListeners = false

        binding.sliderDiskCacheCap.addOnChangeListener { _, value, _ ->
            binding.tvCacheCapValue.text = "${value.toInt()} MB"
        }

        binding.sliderDiskCacheCap.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit

            override fun onStopTrackingTouch(slider: Slider) {
                val mb = slider.value.toInt().coerceIn(128, 2048)
                creds.diskCacheCapMb = mb
                RustCoreBridge.setCacheMaxMb(mb)
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching {
                        val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                        api.setCacheMaxMb(mb)
                    }
                    sessionVm.refreshAccountsAndHealth()
                }
            }
        })

        binding.btnSettingsClearCache.setOnClickListener {
            binding.btnSettingsClearCache.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                val freedRes = runCatching {
                    ThumbnailCache.clear()
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                    api.clearCache()
                }
                val b = _binding ?: return@launch
                b.btnSettingsClearCache.isEnabled = true
                freedRes.onSuccess { freedBytes ->
                    sessionVm.refreshAccountsAndHealth()
                    Snackbar.make(
                        b.root,
                        "Cleared cache (freed ${UiFormatters.formatBytes(freedBytes)})",
                        Snackbar.LENGTH_SHORT,
                    ).show()
                }.onFailure { err ->
                    Snackbar.make(b.root, err.message ?: "Failed to clear cache", Snackbar.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun renderHealth(health: CoreHealth?) {
        val b = _binding ?: return
        if (health == null) {
            b.tvCacheHealthUsage.text = "RAM: --  •  Disk: --"
            return
        }
        val ram = UiFormatters.formatBytes(health.ramCacheBytes)
        val disk = UiFormatters.formatBytes(health.diskCacheBytes)
        val throughput = String.format(java.util.Locale.US, "%.2f MB/s", health.throughputMbs)
        b.tvCacheHealthUsage.text =
            "RAM: $ram / 32 MB  •  Disk: $disk / ${health.diskCacheMaxMb} MB  •  $throughput"
    }

    private fun setupSnifferPolling() {
        val creds = TgPowerApp.instance.credentialStore
        suppressingListeners = true
        binding.switchSnifferPolling.isChecked = creds.snifferPollingEnabled
        val btnId = when (creds.snifferIntervalMins) {
            15 -> R.id.btnInterval15
            60 -> R.id.btnInterval60
            else -> R.id.btnInterval30
        }
        binding.toggleSnifferInterval.check(btnId)
        suppressingListeners = false

        binding.switchSnifferPolling.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingListeners) return@setOnCheckedChangeListener
            creds.snifferPollingEnabled = isChecked
            if (isChecked) {
                SnifferWatchlistWorker.schedulePeriodic(requireContext(), creds.snifferIntervalMins)
                Snackbar.make(
                    binding.root,
                    "Sniffer polling enabled (${creds.snifferIntervalMins} min)",
                    Snackbar.LENGTH_SHORT,
                ).show()
            } else {
                SnifferWatchlistWorker.cancel(requireContext())
                Snackbar.make(binding.root, "Sniffer background polling paused", Snackbar.LENGTH_SHORT).show()
            }
        }

        binding.toggleSnifferInterval.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (suppressingListeners || !isChecked) return@addOnButtonCheckedListener
            val mins = when (checkedId) {
                R.id.btnInterval15 -> 15
                R.id.btnInterval60 -> 60
                else -> 30
            }
            creds.snifferIntervalMins = mins
            if (creds.snifferPollingEnabled) {
                SnifferWatchlistWorker.schedulePeriodic(requireContext(), mins)
                Snackbar.make(binding.root, "Sniffer interval updated to $mins min", Snackbar.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupBackendLanSync() {
        val creds = TgPowerApp.instance.credentialStore
        binding.etBackendLanUrl.setText(creds.backendLanUrl)
        binding.etBackendAuthToken.setText(creds.backendAuthToken)
        refreshBackendLanSummary()

        binding.btnSaveBackendLan.setOnClickListener {
            val rawUrl = binding.etBackendLanUrl.text?.toString().orEmpty()
            val rawToken = binding.etBackendAuthToken.text?.toString().orEmpty()
            creds.backendLanUrl = rawUrl
            creds.backendAuthToken = rawToken
            binding.etBackendLanUrl.setText(creds.backendLanUrl)
            refreshBackendLanSummary()
            Snackbar.make(
                binding.root,
                if (creds.hasBackendLanConfig()) "LAN sync settings saved" else "LAN sync cleared",
                Snackbar.LENGTH_SHORT,
            ).show()
        }

        binding.btnTestBackendLan.setOnClickListener {
            val rawUrl = binding.etBackendLanUrl.text?.toString().orEmpty()
            val rawToken = binding.etBackendAuthToken.text?.toString().orEmpty()
            if (rawUrl.isNotBlank()) {
                creds.backendLanUrl = rawUrl
                creds.backendAuthToken = rawToken
                binding.etBackendLanUrl.setText(creds.backendLanUrl)
            }
            val url = creds.backendLanUrl
            val token = creds.backendAuthToken
            if (url.isBlank()) {
                binding.tvBackendLanStatus.text = "Enter a LAN Server URL first (e.g. http://192.168.1.10:8088)."
                Snackbar.make(binding.root, "LAN Server URL is empty", Snackbar.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            binding.btnTestBackendLan.isEnabled = false
            binding.tvBackendLanBadge.text = "TESTING"
            binding.tvBackendLanStatus.text = "Checking $url/api/system/health..."
            viewLifecycleOwner.lifecycleScope.launch {
                val res = CoreApiClient.checkBackendReachability(url, token)
                val b = _binding ?: return@launch
                b.btnTestBackendLan.isEnabled = true
                if (res.reachable) {
                    b.tvBackendLanBadge.text = "ONLINE"
                    b.tvBackendLanBadge.setTextColor(ThemeManager.color(requireContext(), R.attr.suiteSuccess))
                    b.tvBackendLanStatus.text = "Reachable (${res.status}) · ${res.latencyMs} ms"
                    Snackbar.make(b.root, "Backend reachable (${res.latencyMs} ms)", Snackbar.LENGTH_SHORT).show()
                } else {
                    b.tvBackendLanBadge.text = "OFFLINE"
                    b.tvBackendLanBadge.setTextColor(ThemeManager.color(requireContext(), R.attr.suiteError))
                    b.tvBackendLanStatus.text = "Unreachable: ${res.error ?: res.status}"
                    Snackbar.make(b.root, "Backend unreachable: ${res.error ?: res.status}", Snackbar.LENGTH_LONG).show()
                }
            }
        }

        binding.btnClearBackendLan.setOnClickListener {
            creds.clearBackendLanConfig()
            binding.etBackendLanUrl.setText("")
            binding.etBackendAuthToken.setText("")
            refreshBackendLanSummary()
            Snackbar.make(binding.root, "Backend LAN sync cleared", Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun refreshBackendLanSummary() {
        val b = _binding ?: return
        val ctx = requireContext()
        val creds = TgPowerApp.instance.credentialStore
        if (creds.hasBackendLanConfig()) {
            b.tvBackendLanBadge.text = "CONFIGURED"
            b.tvBackendLanBadge.setTextColor(ThemeManager.color(ctx, R.attr.suiteAccentPrimary))
            val tokenNote = if (creds.backendAuthToken.isNotBlank()) "token set" else "no token"
            b.tvBackendLanStatus.text = "${creds.backendLanUrl} ($tokenNote)"
        } else {
            b.tvBackendLanBadge.text = "OFF"
            b.tvBackendLanBadge.setTextColor(ThemeManager.color(ctx, R.attr.suiteTextMuted))
            b.tvBackendLanStatus.text = "Sync indexed media library from your LAN server (127.0.0.1 is unreachable from Phone/TV)."
        }
    }

    private fun setupTelemetry() {
        val ctx = requireContext()
        suppressingListeners = true
        binding.switchTelemetry.isChecked = TelemetryClient.isEnabled(ctx)
        suppressingListeners = false

        binding.switchTelemetry.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingListeners) return@setOnCheckedChangeListener
            TelemetryClient.setEnabled(requireContext(), isChecked)
        }
    }

    private fun setupAppUpdates() {
        val ctx = requireContext()
        binding.tvUpdateCurrentVersion.text = "v${AppUpdater.currentVersionName()}"
        binding.tvUpdateStatus.text = "Installed: v${AppUpdater.currentVersionName()}"

        suppressingListeners = true
        binding.switchAutoCheckUpdates.isChecked = AppUpdater.isAutoCheckEnabled(ctx)
        binding.switchMinorUpdates.isChecked = AppUpdater.isMinorUpdatesEnabled(ctx)
        binding.switchBetaUpdates.isChecked = AppUpdater.isBetaUpdatesEnabled(ctx)
        suppressingListeners = false

        binding.switchAutoCheckUpdates.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingListeners) return@setOnCheckedChangeListener
            AppUpdater.setAutoCheckEnabled(requireContext(), isChecked)
            Snackbar.make(
                binding.root,
                if (isChecked) "Auto-check updates enabled" else "Auto-check updates disabled",
                Snackbar.LENGTH_SHORT,
            ).show()
        }

        binding.switchMinorUpdates.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingListeners) return@setOnCheckedChangeListener
            AppUpdater.setMinorUpdatesEnabled(requireContext(), isChecked)
            runUpdateCheck(userInitiated = isChecked)
        }

        binding.switchBetaUpdates.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingListeners) return@setOnCheckedChangeListener
            AppUpdater.setBetaUpdatesEnabled(requireContext(), isChecked)
            runUpdateCheck(userInitiated = isChecked)
        }

        binding.btnCheckUpdates.setOnClickListener {
            runUpdateCheck(userInitiated = true)
        }

        binding.btnInstallUpdate.setOnClickListener {
            val release = availableRelease ?: return@setOnClickListener
            downloadAndInstallUpdate(release)
        }

        if (AppUpdater.isAutoCheckEnabled(ctx)) {
            runUpdateCheck(userInitiated = false)
        }
    }

    private fun runUpdateCheck(userInitiated: Boolean) {
        val b = _binding ?: return
        b.btnCheckUpdates.isEnabled = false
        if (userInitiated) {
            b.tvUpdateStatus.text = "Checking GitHub releases..."
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val result = AppUpdater.checkForUpdates(requireContext())
            val bindingNow = _binding ?: return@launch
            bindingNow.btnCheckUpdates.isEnabled = true

            when (result) {
                is AppUpdater.UpdateCheckResult.UpdateAvailable -> {
                    availableRelease = result.release
                    bindingNow.tvUpdateStatus.text =
                        "Update available: ${result.release.tagName} (${result.release.assetName})"
                    bindingNow.btnInstallUpdate.visibility = View.VISIBLE
                    bindingNow.btnInstallUpdate.isEnabled = true
                    bindingNow.btnInstallUpdate.text = "Install Update"
                    if (userInitiated) {
                        Snackbar.make(
                            bindingNow.root,
                            "Update ${result.release.tagName} is ready to install",
                            Snackbar.LENGTH_SHORT,
                        ).show()
                    }
                }
                is AppUpdater.UpdateCheckResult.UpToDate -> {
                    availableRelease = null
                    bindingNow.btnInstallUpdate.visibility = View.GONE
                    bindingNow.tvUpdateStatus.text = "Up to date (v${result.currentVersion})"
                    if (userInitiated) {
                        Snackbar.make(
                            bindingNow.root,
                            "You are on the latest version (v${result.currentVersion})",
                            Snackbar.LENGTH_SHORT,
                        ).show()
                    }
                }
                is AppUpdater.UpdateCheckResult.Error -> {
                    if (userInitiated) {
                        bindingNow.tvUpdateStatus.text = result.message
                        Snackbar.make(bindingNow.root, result.message, Snackbar.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun downloadAndInstallUpdate(release: AppUpdater.ReleaseInfo) {
        val b = _binding ?: return
        b.btnCheckUpdates.isEnabled = false
        b.btnInstallUpdate.isEnabled = false
        b.btnInstallUpdate.text = "Downloading..."
        b.tvUpdateStatus.text = "Downloading ${release.assetName}..."

        viewLifecycleOwner.lifecycleScope.launch {
            val downloadRes = AppUpdater.downloadApk(requireContext(), release) { pct ->
                _binding?.let { current ->
                    current.btnInstallUpdate.text = "Downloading $pct%"
                    current.tvUpdateStatus.text = "Downloading ${release.assetName} ($pct%)"
                }
            }
            val bindingNow = _binding ?: return@launch
            bindingNow.btnCheckUpdates.isEnabled = true
            bindingNow.btnInstallUpdate.isEnabled = true
            bindingNow.btnInstallUpdate.text = "Install Update"

            downloadRes.onSuccess { apkFile ->
                launchInstaller(apkFile)
            }.onFailure { err ->
                val msg = err.message ?: "Download failed"
                bindingNow.tvUpdateStatus.text = msg
                Snackbar.make(bindingNow.root, msg, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun launchInstaller(apkFile: File) {
        val b = _binding ?: return
        when (val res = AppUpdater.installApk(requireContext(), apkFile)) {
            AppUpdater.InstallLaunchResult.Launched -> {
                pendingInstallApk = null
                b.tvUpdateStatus.text = "Installer launched for ${apkFile.name}"
            }
            AppUpdater.InstallLaunchResult.NeedsUnknownSourcesPermission -> {
                pendingInstallApk = apkFile
                b.tvUpdateStatus.text = "Allow 'Install unknown apps' in Settings, then return here."
                Snackbar.make(
                    b.root,
                    "Grant 'Install unknown apps' permission to continue installation",
                    Snackbar.LENGTH_LONG,
                ).show()
            }
            is AppUpdater.InstallLaunchResult.Error -> {
                b.tvUpdateStatus.text = res.message
                Snackbar.make(b.root, res.message, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private fun retryPendingUpdateInstallIfPermitted() {
        val pending = pendingInstallApk ?: return
        val ctx = context ?: return
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
            ctx.packageManager.canRequestPackageInstalls()
        ) {
            pendingInstallApk = null
            launchInstaller(pending)
        }
    }
}
