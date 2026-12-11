package com.tgpowersuite.app.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.CoreDialog
import com.tgpowersuite.app.core.QrLoginResponse
import com.tgpowersuite.app.data.AccountMetadata
import com.tgpowersuite.app.databinding.DialogApiCredentialsBinding
import com.tgpowersuite.app.databinding.DialogChatPickerBinding
import com.tgpowersuite.app.databinding.DialogSlotLoginBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object AuthDialogs {

    private const val QR_POLL_INTERVAL_MS = 2_000L

    private enum class LoginStep {
        QR,
        PHONE,
        OTP,
        TWO_FACTOR,
    }

    internal fun generateQrBitmap(content: String, sizePx: Int = 512): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val rowOffset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }

    internal fun openTelegramDeepLink(context: Context, url: String, onError: (String) -> Unit) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        runCatching { context.startActivity(intent) }.onFailure {
            onError("Telegram app is not installed on this device. Scan the QR code from another device instead.")
        }
    }

    fun showApiCredentialsDialog(
        context: Context,
        initialApiId: Int,
        initialApiHash: String,
        onSaved: (Int, String) -> Unit,
    ) {
        val binding = DialogApiCredentialsBinding.inflate(LayoutInflater.from(context))
        if (initialApiId > 0) {
            binding.etDialogApiId.setText(initialApiId.toString())
        }
        if (initialApiHash.isNotBlank()) {
            binding.etDialogApiHash.setText(initialApiHash)
        }

        val dialog = MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
            .setTitle("Telegram API Credentials")
            .setView(binding.root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val idText = binding.etDialogApiId.text?.toString()?.trim().orEmpty()
                val hashText = binding.etDialogApiHash.text?.toString()?.trim().orEmpty()
                val parsedId = idText.toIntOrNull()
                if (parsedId == null || parsedId <= 0) {
                    binding.tvDialogApiError.visibility = View.VISIBLE
                    binding.tvDialogApiError.text = "Please enter a valid positive numeric api_id."
                    return@setOnClickListener
                }
                if (hashText.length < 16) {
                    binding.tvDialogApiError.visibility = View.VISIBLE
                    binding.tvDialogApiError.text = "Please enter a valid Telegram api_hash."
                    return@setOnClickListener
                }
                binding.tvDialogApiError.visibility = View.GONE
                onSaved(parsedId, hashText)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    fun showSlotLoginDialog(
        context: Context,
        scope: CoroutineScope,
        slot: Int,
        onAuthorized: (AccountMetadata) -> Unit,
    ) {
        val binding = DialogSlotLoginBinding.inflate(LayoutInflater.from(context))
        val slotLabel = if (slot == 0) "Primary Account (Slot 0)" else "Turbo Secondary (Slot $slot)"

        val dialog = MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
            .setTitle("Sign In · $slotLabel")
            .setView(binding.root)
            .setCancelable(true)
            .create()

        var step = LoginStep.QR
        var twoFactorOrigin = LoginStep.QR
        var activePhone = ""
        var loginTokenId = ""
        var hint: String? = null
        var inFlight = false
        var currentQrUrl: String? = null
        var qrPollJob: Job? = null

        fun stopQrPolling() {
            qrPollJob?.cancel()
            qrPollJob = null
        }

        fun updateModePills(isQr: Boolean) {
            val activeBg = ThemeManager.color(context, R.attr.suiteAccentPrimary)
            val activeText = ThemeManager.color(context, R.attr.suiteOnAccentPrimary)
            val inactiveText = ThemeManager.color(context, R.attr.suiteTextPrimary)
            if (isQr) {
                binding.btnDialogQrMode.backgroundTintList = ColorStateList.valueOf(activeBg)
                binding.btnDialogQrMode.setTextColor(activeText)
                binding.btnDialogPhoneMode.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                binding.btnDialogPhoneMode.setTextColor(inactiveText)
            } else {
                binding.btnDialogPhoneMode.backgroundTintList = ColorStateList.valueOf(activeBg)
                binding.btnDialogPhoneMode.setTextColor(activeText)
                binding.btnDialogQrMode.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                binding.btnDialogQrMode.setTextColor(inactiveText)
            }
        }

        fun renderStep() {
            val showModeToggle = step == LoginStep.QR || step == LoginStep.PHONE
            binding.dialogLoginModeRow.visibility = if (showModeToggle) View.VISIBLE else View.GONE
            if (showModeToggle) {
                updateModePills(step == LoginStep.QR)
            }

            binding.dialogQrGroup.visibility = if (step == LoginStep.QR) View.VISIBLE else View.GONE
            binding.dialogPhoneGroup.visibility = if (step == LoginStep.PHONE) View.VISIBLE else View.GONE
            binding.dialogOtpGroup.visibility = if (step == LoginStep.OTP) View.VISIBLE else View.GONE
            binding.dialog2faGroup.visibility = if (step == LoginStep.TWO_FACTOR) View.VISIBLE else View.GONE
            binding.btnDialogLoginBack.visibility =
                if (step == LoginStep.OTP || step == LoginStep.TWO_FACTOR) View.VISIBLE else View.GONE
            binding.btnDialogLoginAction.visibility =
                if (step == LoginStep.QR) View.GONE else View.VISIBLE
            binding.dialogLoginProgress.visibility = if (inFlight) View.VISIBLE else View.GONE
            binding.btnDialogLoginAction.isEnabled = !inFlight
            binding.btnDialogLoginCancel.isEnabled = !inFlight
            binding.btnDialogLoginBack.isEnabled = !inFlight
            binding.btnDialogQrMode.isEnabled = !inFlight
            binding.btnDialogPhoneMode.isEnabled = !inFlight
            binding.btnDialogOpenTelegram.isEnabled = !currentQrUrl.isNullOrBlank()

            when (step) {
                LoginStep.QR -> {
                    binding.tvDialogSlotSubtitle.text =
                        "Scan QR code or tap Open in Telegram to link this account."
                }
                LoginStep.PHONE -> {
                    binding.tvDialogSlotSubtitle.text = "Enter phone number with country code (e.g. +15550101234)."
                    binding.btnDialogLoginAction.text = "Send Code"
                }
                LoginStep.OTP -> {
                    binding.tvDialogSlotSubtitle.text = "Enter the verification code sent to $activePhone."
                    binding.btnDialogLoginAction.text = "Sign In"
                }
                LoginStep.TWO_FACTOR -> {
                    binding.tvDialogSlotSubtitle.text = "This account has Two-Step Verification enabled."
                    if (!hint.isNullOrBlank()) {
                        binding.tvDialog2faHint.visibility = View.VISIBLE
                        binding.tvDialog2faHint.text = "Password hint: $hint"
                    } else {
                        binding.tvDialog2faHint.visibility = View.GONE
                    }
                    binding.btnDialogLoginAction.text = "Verify 2FA"
                }
            }
        }

        fun showError(message: String) {
            binding.tvDialogLoginError.visibility = View.VISIBLE
            binding.tvDialogLoginError.text = message
        }

        fun clearError() {
            binding.tvDialogLoginError.visibility = View.GONE
        }

        suspend fun renderQrBitmap(url: String) {
            currentQrUrl = url
            val bitmap = withContext(Dispatchers.Default) {
                generateQrBitmap(url, sizePx = 512)
            }
            binding.ivDialogQrCode.setImageBitmap(bitmap)
            binding.btnDialogOpenTelegram.isEnabled = true
        }

        fun handleTerminalQr(resp: QrLoginResponse): Boolean {
            return when {
                resp.isAuthorized -> {
                    binding.dialogQrLoading.visibility = View.GONE
                    binding.btnDialogQrRefresh.isEnabled = true
                    stopQrPolling()
                    val meta = AccountMetadata(
                        slot = slot,
                        userId = resp.userId,
                        name = resp.name,
                        username = resp.username,
                        phone = resp.phone ?: activePhone.ifBlank { null },
                        isPremium = resp.isPremium,
                        authorized = true,
                    )
                    TgPowerApp.instance.credentialStore.saveAccountMetadata(meta)
                    onAuthorized(meta)
                    dialog.dismiss()
                    true
                }
                resp.isTwoFactorRequired -> {
                    binding.dialogQrLoading.visibility = View.GONE
                    binding.btnDialogQrRefresh.isEnabled = true
                    stopQrPolling()
                    twoFactorOrigin = LoginStep.QR
                    if (!resp.loginTokenId.isNullOrBlank()) {
                        loginTokenId = resp.loginTokenId
                    }
                    hint = resp.hint
                    step = LoginStep.TWO_FACTOR
                    binding.etDialog2fa.setText("")
                    renderStep()
                    true
                }
                resp.isExpired -> {
                    binding.dialogQrLoading.visibility = View.GONE
                    binding.btnDialogQrRefresh.isEnabled = true
                    currentQrUrl = null
                    binding.btnDialogOpenTelegram.isEnabled = false
                    binding.tvDialogQrStatus.text = "QR code expired. Tap Refresh QR to generate a new one."
                    true
                }
                else -> false
            }
        }

        fun startQrLogin() {
            stopQrPolling()
            currentQrUrl = null
            binding.ivDialogQrCode.setImageDrawable(null)
            binding.dialogQrLoading.visibility = View.VISIBLE
            binding.btnDialogOpenTelegram.isEnabled = false
            binding.btnDialogQrRefresh.isEnabled = false
            binding.tvDialogQrStatus.text = "Generating QR code..."
            clearError()

            qrPollJob = scope.launch {
                val api = runCatching {
                    TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                }.getOrElse { err ->
                    binding.dialogQrLoading.visibility = View.GONE
                    binding.btnDialogQrRefresh.isEnabled = true
                    binding.tvDialogQrStatus.text = "Core unavailable. Tap Refresh QR to retry."
                    showError(err.message ?: "Failed to connect to MTProto core")
                    return@launch
                }

                val initial = runCatching { api.startQrLogin(slot) }.getOrElse { err ->
                    binding.dialogQrLoading.visibility = View.GONE
                    binding.btnDialogQrRefresh.isEnabled = true
                    binding.tvDialogQrStatus.text = "Failed to generate QR code."
                    showError(err.message ?: "QR login start failed")
                    return@launch
                }

                if (handleTerminalQr(initial)) return@launch

                val initialUrl = initial.url
                val initialToken = initial.loginTokenId
                if (initialUrl.isNullOrBlank() || initialToken.isNullOrBlank()) {
                    binding.dialogQrLoading.visibility = View.GONE
                    binding.btnDialogQrRefresh.isEnabled = true
                    binding.tvDialogQrStatus.text = "Invalid QR token from core."
                    return@launch
                }

                loginTokenId = initialToken
                renderQrBitmap(initialUrl)
                binding.dialogQrLoading.visibility = View.GONE
                binding.btnDialogQrRefresh.isEnabled = true
                binding.tvDialogQrStatus.text = "Scan with Telegram or tap Open in Telegram below."

                while (isActive && step == LoginStep.QR && dialog.isShowing) {
                    delay(QR_POLL_INTERVAL_MS)
                    val pollRes = runCatching { api.pollQrLogin(slot, loginTokenId) }
                    if (pollRes.isFailure) {
                        val err = pollRes.exceptionOrNull()
                        binding.tvDialogQrStatus.text = "Waiting for scan (${err?.message ?: "retrying"})..."
                        continue
                    }
                    val polled = pollRes.getOrThrow()
                    if (handleTerminalQr(polled)) return@launch
                    if (polled.isPending) {
                        if (!polled.loginTokenId.isNullOrBlank()) {
                            loginTokenId = polled.loginTokenId
                        }
                        if (!polled.url.isNullOrBlank() && polled.url != currentQrUrl) {
                            renderQrBitmap(polled.url)
                        }
                    }
                }
            }
        }

        renderStep()

        dialog.setOnDismissListener { stopQrPolling() }
        binding.btnDialogLoginCancel.setOnClickListener {
            stopQrPolling()
            dialog.dismiss()
        }
        binding.btnDialogQrMode.setOnClickListener {
            if (inFlight || step == LoginStep.QR) return@setOnClickListener
            clearError()
            step = LoginStep.QR
            renderStep()
            startQrLogin()
        }
        binding.btnDialogPhoneMode.setOnClickListener {
            if (inFlight || step == LoginStep.PHONE) return@setOnClickListener
            clearError()
            stopQrPolling()
            step = LoginStep.PHONE
            renderStep()
        }
        binding.btnDialogOpenTelegram.setOnClickListener {
            val url = currentQrUrl ?: return@setOnClickListener
            clearError()
            openTelegramDeepLink(context, url) { showError(it) }
        }
        binding.btnDialogQrRefresh.setOnClickListener {
            clearError()
            startQrLogin()
        }
        binding.btnDialogLoginBack.setOnClickListener {
            clearError()
            if (step == LoginStep.TWO_FACTOR && twoFactorOrigin == LoginStep.QR) {
                step = LoginStep.QR
                renderStep()
                startQrLogin()
            } else {
                step = LoginStep.PHONE
                renderStep()
            }
        }

        binding.btnDialogLoginAction.setOnClickListener {
            if (inFlight) return@setOnClickListener
            clearError()
            val app = TgPowerApp.instance

            when (step) {
                LoginStep.QR -> Unit

                LoginStep.PHONE -> {
                    val phone = binding.etDialogPhone.text?.toString()?.trim().orEmpty()
                    if (phone.length < 6) {
                        showError("Enter a valid phone number including country code.")
                        return@setOnClickListener
                    }
                    activePhone = phone
                    inFlight = true
                    renderStep()
                    scope.launch {
                        val res = runCatching {
                            val api = app.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                            api.sendAuthCode(slot, phone)
                        }
                        inFlight = false
                        res.onSuccess { sent ->
                            loginTokenId = sent.loginTokenId
                            step = LoginStep.OTP
                            binding.etDialogOtp.setText("")
                        }.onFailure { err ->
                            showError(err.message ?: "Failed to send OTP code")
                        }
                        renderStep()
                    }
                }

                LoginStep.OTP -> {
                    val code = binding.etDialogOtp.text?.toString()?.trim().orEmpty()
                    if (code.length < 3) {
                        showError("Enter the OTP code from Telegram.")
                        return@setOnClickListener
                    }
                    inFlight = true
                    renderStep()
                    scope.launch {
                        val res = runCatching {
                            val api = app.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                            api.signIn(slot, activePhone, code, loginTokenId)
                        }
                        inFlight = false
                        res.onSuccess { resp ->
                            when {
                                resp.isAuthorized -> {
                                    val meta = AccountMetadata(
                                        slot = slot,
                                        userId = resp.userId,
                                        name = resp.name,
                                        username = resp.username,
                                        phone = resp.phone ?: activePhone,
                                        isPremium = resp.isPremium,
                                        authorized = true,
                                    )
                                    app.credentialStore.saveAccountMetadata(meta)
                                    onAuthorized(meta)
                                    dialog.dismiss()
                                }
                                resp.isPasswordRequired -> {
                                    twoFactorOrigin = LoginStep.OTP
                                    hint = resp.hint
                                    step = LoginStep.TWO_FACTOR
                                    binding.etDialog2fa.setText("")
                                    renderStep()
                                }
                                else -> {
                                    showError("Unexpected sign-in state: ${resp.status}")
                                    renderStep()
                                }
                            }
                        }.onFailure { err ->
                            showError(err.message ?: "OTP verification failed")
                            renderStep()
                        }
                    }
                }

                LoginStep.TWO_FACTOR -> {
                    val password = binding.etDialog2fa.text?.toString().orEmpty()
                    if (password.isEmpty()) {
                        showError("Enter your 2FA cloud password.")
                        return@setOnClickListener
                    }
                    inFlight = true
                    renderStep()
                    scope.launch {
                        val res = runCatching {
                            val api = app.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                            api.verifyTwoFactor(slot, password, loginTokenId)
                        }
                        inFlight = false
                        res.onSuccess { resp ->
                            if (resp.isAuthorized) {
                                val meta = AccountMetadata(
                                    slot = slot,
                                    userId = resp.userId,
                                    name = resp.name,
                                    username = resp.username,
                                    phone = resp.phone ?: activePhone.ifBlank { null },
                                    isPremium = resp.isPremium,
                                    authorized = true,
                                )
                                app.credentialStore.saveAccountMetadata(meta)
                                onAuthorized(meta)
                                dialog.dismiss()
                            } else {
                                showError("Unexpected 2FA response: ${resp.status}")
                                renderStep()
                            }
                        }.onFailure { err ->
                            showError(err.message ?: "2FA verification failed")
                            renderStep()
                        }
                    }
                }
            }
        }

        dialog.show()
        startQrLogin()
    }

    fun showChatPickerDialog(
        context: Context,
        dialogs: List<CoreDialog>,
        title: String = "Select Chat or Channel",
        onSelected: (CoreDialog) -> Unit,
    ) {
        val binding = DialogChatPickerBinding.inflate(LayoutInflater.from(context))
        var dialogRef: androidx.appcompat.app.AlertDialog? = null

        val adapter = DialogAdapter { chosen ->
            onSelected(chosen)
            dialogRef?.dismiss()
        }

        binding.rvChatPicker.layoutManager = LinearLayoutManager(context)
        binding.rvChatPicker.adapter = adapter

        fun applyFilter(rawQuery: String) {
            val q = rawQuery.trim()
            val filtered = if (q.isEmpty()) {
                dialogs
            } else {
                dialogs.filter {
                    it.title.contains(q, ignoreCase = true) ||
                        (it.username?.contains(q, ignoreCase = true) == true)
                }
            }
            adapter.submitList(filtered)
            binding.tvChatPickerEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        }

        applyFilter("")
        binding.etChatPickerSearch.doAfterTextChanged { editable ->
            applyFilter(editable?.toString().orEmpty())
        }

        dialogRef = MaterialAlertDialogBuilder(context, R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
            .setTitle(title)
            .setView(binding.root)
            .setNegativeButton("Close", null)
            .show()
    }
}
