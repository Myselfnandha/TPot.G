package com.tgpowersuite.app.tv.ui

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.QrLoginResponse
import com.tgpowersuite.app.data.AccountMetadata
import com.tgpowersuite.app.service.StreamingForegroundService
import com.tgpowersuite.app.service.StreamingServiceState
import com.tgpowersuite.app.ui.AuthDialogs
import com.tgpowersuite.app.ui.GateState
import com.tgpowersuite.app.ui.MainSessionViewModel
import com.tgpowersuite.app.ui.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TvMainActivity : FragmentActivity() {

    private enum class TvTab { CINEMA, CHAT, TRANSFERS, SNIFFER, SETTINGS }
    private enum class TvLoginStep { QR, PHONE, OTP, TWO_FACTOR }

    private val sessionVm: MainSessionViewModel by viewModels()

    private lateinit var navCinema: LinearLayout
    private lateinit var navChat: LinearLayout
    private lateinit var navTransfers: LinearLayout
    private lateinit var navSniffer: LinearLayout
    private lateinit var navSettings: LinearLayout
    private lateinit var tvNavTransfersBadge: TextView
    private lateinit var tvNavTransfersErrorDot: View
    private lateinit var sidebarStatus: TextView

    // Auth gate views
    private lateinit var loginOverlay: View
    private lateinit var loginModeCard: View
    private lateinit var btnQrLoginMode: MaterialButton
    private lateinit var btnPhoneLoginMode: MaterialButton
    private lateinit var btnEditApiCreds: MaterialButton

    private lateinit var gateLoadingGroup: View
    private lateinit var gateLoadingStatus: TextView
    private lateinit var gateApiGroup: View
    private lateinit var etGateApiId: TextInputEditText
    private lateinit var etGateApiHash: TextInputEditText
    private lateinit var btnGateSaveApi: MaterialButton

    private lateinit var gateQrGroup: View
    private lateinit var ivQrCode: ImageView
    private lateinit var gateQrLoading: ProgressBar
    private lateinit var tvQrStatus: TextView
    private lateinit var btnQrRefresh: MaterialButton

    private lateinit var gatePhoneGroup: View
    private lateinit var gatePhoneInputGroup: View
    private lateinit var etLoginPhone: TextInputEditText
    private lateinit var btnSendCode: MaterialButton
    private lateinit var gateOtpGroup: View
    private lateinit var tvOtpSubtitle: TextView
    private lateinit var etLoginOtp: TextInputEditText
    private lateinit var btnVerifyOtp: MaterialButton
    private lateinit var btnChangePhone: MaterialButton

    private lateinit var gate2faGroup: View
    private lateinit var tv2faHint: TextView
    private lateinit var etLogin2fa: TextInputEditText
    private lateinit var btnVerify2fa: MaterialButton
    private lateinit var btn2faBack: MaterialButton

    private lateinit var tvGateError: TextView
    private lateinit var btnGateRetry: MaterialButton

    private var loginStep = TvLoginStep.QR
    private var twoFactorOrigin = TvLoginStep.QR
    private var activeLoginTokenId = ""
    private var activePhone = ""
    private var twoFactorHint: String? = null
    private var loginBusy = false
    private var qrPollJob: Job? = null
    private var currentQrUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyTheme(this, TgPowerApp.instance.credentialStore)
        setContentView(R.layout.activity_tv_main)

        bindViews()
        bindNavigation()
        bindAuthGateActions()

        if (savedInstanceState == null) {
            selectTab(TvTab.CHAT)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    sessionVm.gateState.collect { state ->
                        renderGateState(state)
                    }
                }
                launch {
                    StreamingForegroundService.state.collect { svcState ->
                        renderTransfersNavBadge(svcState)
                    }
                }
            }
        }
        sessionVm.evaluateStartupGate()
    }

    override fun onStart() {
        super.onStart()
        if (sessionVm.gateState.value is GateState.NeedsSlot0Login &&
            loginStep == TvLoginStep.QR &&
            qrPollJob?.isActive != true &&
            currentQrUrl == null
        ) {
            startQrLoginFlow()
        }
    }

    override fun onStop() {
        super.onStop()
        stopQrPolling()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopQrPolling()
    }

    private fun bindViews() {
        navCinema = findViewById(R.id.tvNavCinema)
        navChat = findViewById(R.id.tvNavChat)
        navTransfers = findViewById(R.id.tvNavTransfers)
        navSniffer = findViewById(R.id.tvNavSniffer)
        navSettings = findViewById(R.id.tvNavSettings)
        tvNavTransfersBadge = findViewById(R.id.tvNavTransfersBadge)
        tvNavTransfersErrorDot = findViewById(R.id.tvNavTransfersErrorDot)
        sidebarStatus = findViewById(R.id.tvSidebarUserStatus)

        loginOverlay = findViewById(R.id.tvLoginOverlay)
        loginModeCard = findViewById(R.id.tvLoginModeCard)
        btnQrLoginMode = findViewById(R.id.btnTvQrLoginMode)
        btnPhoneLoginMode = findViewById(R.id.btnTvPhoneLoginMode)
        btnEditApiCreds = findViewById(R.id.btnTvEditApiCreds)

        gateLoadingGroup = findViewById(R.id.tvGateLoadingGroup)
        gateLoadingStatus = findViewById(R.id.tvGateLoadingStatus)
        gateApiGroup = findViewById(R.id.tvGateApiGroup)
        etGateApiId = findViewById(R.id.etTvGateApiId)
        etGateApiHash = findViewById(R.id.etTvGateApiHash)
        btnGateSaveApi = findViewById(R.id.btnTvGateSaveApi)

        gateQrGroup = findViewById(R.id.tvGateQrGroup)
        ivQrCode = findViewById(R.id.ivTvQrCode)
        gateQrLoading = findViewById(R.id.tvGateQrLoading)
        tvQrStatus = findViewById(R.id.tvTvQrStatus)
        btnQrRefresh = findViewById(R.id.btnTvQrRefresh)

        gatePhoneGroup = findViewById(R.id.tvGatePhoneGroup)
        gatePhoneInputGroup = findViewById(R.id.tvGatePhoneInputGroup)
        etLoginPhone = findViewById(R.id.etTvLoginPhone)
        btnSendCode = findViewById(R.id.btnTvSendCode)
        gateOtpGroup = findViewById(R.id.tvGateOtpGroup)
        tvOtpSubtitle = findViewById(R.id.tvTvOtpSubtitle)
        etLoginOtp = findViewById(R.id.etTvLoginOtp)
        btnVerifyOtp = findViewById(R.id.btnTvVerifyOtp)
        btnChangePhone = findViewById(R.id.btnTvChangePhone)

        gate2faGroup = findViewById(R.id.tvGate2faGroup)
        tv2faHint = findViewById(R.id.tvTv2faHint)
        etLogin2fa = findViewById(R.id.etTvLogin2fa)
        btnVerify2fa = findViewById(R.id.btnTvVerify2fa)
        btn2faBack = findViewById(R.id.btnTv2faBack)

        tvGateError = findViewById(R.id.tvGateError)
        btnGateRetry = findViewById(R.id.btnTvGateRetry)
    }

    private fun renderTransfersNavBadge(svcState: StreamingServiceState) {
        val activeCount = svcState.activeTransfers.size
        lifecycleScope.launch {
            val failedCount = withContext(Dispatchers.IO) {
                runCatching {
                    TgPowerApp.instance.localDb.getTransferHistory(limit = 100)
                        .count { it.status.equals("failed", ignoreCase = true) }
                }.getOrDefault(0)
            }
            if (activeCount > 0) {
                tvNavTransfersBadge.visibility = View.VISIBLE
                tvNavTransfersBadge.text = activeCount.toString()
            } else {
                tvNavTransfersBadge.visibility = View.GONE
            }
            tvNavTransfersErrorDot.visibility = if (failedCount > 0) View.VISIBLE else View.GONE
        }
    }

    private fun bindNavigation() {
        navCinema.setOnClickListener { selectTab(TvTab.CINEMA) }
        navChat.setOnClickListener { selectTab(TvTab.CHAT) }
        navTransfers.setOnClickListener { selectTab(TvTab.TRANSFERS) }
        navSniffer.setOnClickListener { selectTab(TvTab.SNIFFER) }
        navSettings.setOnClickListener { selectTab(TvTab.SETTINGS) }
    }

    private fun bindAuthGateActions() {
        btnQrLoginMode.setOnClickListener {
            if (loginBusy) return@setOnClickListener
            clearGateError()
            loginStep = TvLoginStep.QR
            renderGateLoginStep()
            startQrLoginFlow()
        }

        btnPhoneLoginMode.setOnClickListener {
            if (loginBusy) return@setOnClickListener
            clearGateError()
            stopQrPolling()
            loginStep = TvLoginStep.PHONE
            renderGateLoginStep()
            etLoginPhone.requestFocus()
        }

        btnEditApiCreds.setOnClickListener {
            val creds = TgPowerApp.instance.credentialStore
            AuthDialogs.showApiCredentialsDialog(
                context = this,
                initialApiId = creds.apiId,
                initialApiHash = creds.apiHash,
            ) { newId, newHash ->
                creds.setApiCredentials(newId, newHash)
                stopQrPolling()
                currentQrUrl = null
                loginStep = TvLoginStep.QR
                sessionVm.onApiCredentialsSaved()
            }
        }

        btnGateSaveApi.setOnClickListener {
            clearGateError()
            val parsedId = etGateApiId.text?.toString()?.trim()?.toIntOrNull()
            val hashText = etGateApiHash.text?.toString()?.trim().orEmpty()
            if (parsedId == null || parsedId <= 0) {
                showGateError("Enter a valid positive numeric api_id.")
                return@setOnClickListener
            }
            if (hashText.length < 16) {
                showGateError("Enter a valid Telegram api_hash.")
                return@setOnClickListener
            }
            TgPowerApp.instance.credentialStore.setApiCredentials(parsedId, hashText)
            loginStep = TvLoginStep.QR
            sessionVm.onApiCredentialsSaved()
        }

        btnQrRefresh.setOnClickListener {
            clearGateError()
            startQrLoginFlow()
        }

        btnSendCode.setOnClickListener {
            if (loginBusy) return@setOnClickListener
            clearGateError()
            val phone = etLoginPhone.text?.toString()?.trim().orEmpty()
            if (phone.length < 6) {
                showGateError("Enter your phone number with country code (e.g. +15550101234).")
                return@setOnClickListener
            }
            activePhone = phone
            loginBusy = true
            renderGateLoginStep()
            lifecycleScope.launch {
                val res = runCatching {
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                    api.sendAuthCode(slot = 0, phone = phone)
                }
                loginBusy = false
                res.onSuccess { sent ->
                    activeLoginTokenId = sent.loginTokenId
                    loginStep = TvLoginStep.OTP
                    etLoginOtp.setText("")
                    tvOtpSubtitle.text = "Enter the verification code sent to $activePhone."
                }.onFailure { err ->
                    showGateError(err.message ?: "Failed to send verification code")
                }
                renderGateLoginStep()
                if (loginStep == TvLoginStep.OTP) {
                    etLoginOtp.requestFocus()
                }
            }
        }

        btnChangePhone.setOnClickListener {
            if (loginBusy) return@setOnClickListener
            clearGateError()
            loginStep = TvLoginStep.PHONE
            renderGateLoginStep()
            etLoginPhone.requestFocus()
        }

        btnVerifyOtp.setOnClickListener {
            if (loginBusy) return@setOnClickListener
            clearGateError()
            val code = etLoginOtp.text?.toString()?.trim().orEmpty()
            if (code.length < 3) {
                showGateError("Enter the verification code sent to Telegram.")
                return@setOnClickListener
            }
            loginBusy = true
            renderGateLoginStep()
            lifecycleScope.launch {
                val res = runCatching {
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                    api.signIn(slot = 0, phone = activePhone, code = code, loginTokenId = activeLoginTokenId)
                }
                loginBusy = false
                res.onSuccess { resp ->
                    when {
                        resp.isAuthorized -> {
                            onSlot0LoginSuccess(
                                userId = resp.userId,
                                name = resp.name,
                                username = resp.username,
                                phone = resp.phone ?: activePhone,
                                isPremium = resp.isPremium,
                            )
                        }
                        resp.isPasswordRequired -> {
                            twoFactorOrigin = TvLoginStep.OTP
                            twoFactorHint = resp.hint
                            loginStep = TvLoginStep.TWO_FACTOR
                            etLogin2fa.setText("")
                        }
                        else -> showGateError("Unexpected auth response: ${resp.status}")
                    }
                }.onFailure { err ->
                    showGateError(err.message ?: "Invalid OTP code")
                }
                renderGateLoginStep()
                if (loginStep == TvLoginStep.TWO_FACTOR) {
                    etLogin2fa.requestFocus()
                }
            }
        }

        btnVerify2fa.setOnClickListener {
            if (loginBusy) return@setOnClickListener
            clearGateError()
            val pwd = etLogin2fa.text?.toString().orEmpty()
            if (pwd.isEmpty()) {
                showGateError("Enter your 2FA cloud password.")
                return@setOnClickListener
            }
            loginBusy = true
            renderGateLoginStep()
            lifecycleScope.launch {
                val res = runCatching {
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                    api.verifyTwoFactor(slot = 0, password = pwd, loginTokenId = activeLoginTokenId)
                }
                loginBusy = false
                res.onSuccess { resp ->
                    if (resp.isAuthorized) {
                        onSlot0LoginSuccess(
                            userId = resp.userId,
                            name = resp.name,
                            username = resp.username,
                            phone = resp.phone ?: activePhone.ifBlank { null },
                            isPremium = resp.isPremium,
                        )
                    } else {
                        showGateError("Unexpected 2FA response: ${resp.status}")
                    }
                }.onFailure { err ->
                    showGateError(err.message ?: "Invalid 2FA password")
                }
                renderGateLoginStep()
            }
        }

        btn2faBack.setOnClickListener {
            if (loginBusy) return@setOnClickListener
            clearGateError()
            loginStep = if (twoFactorOrigin == TvLoginStep.QR) TvLoginStep.QR else TvLoginStep.PHONE
            renderGateLoginStep()
            if (loginStep == TvLoginStep.QR) {
                startQrLoginFlow()
            } else {
                etLoginPhone.requestFocus()
            }
        }

        btnGateRetry.setOnClickListener {
            clearGateError()
            sessionVm.evaluateStartupGate()
        }
    }

    private fun renderGateState(state: GateState) {
        when (state) {
            GateState.Checking, GateState.StartingCore -> {
                stopQrPolling()
                loginOverlay.visibility = View.VISIBLE
                loginModeCard.visibility = View.GONE
                btnEditApiCreds.visibility = View.GONE
                gateLoadingGroup.visibility = View.VISIBLE
                gateApiGroup.visibility = View.GONE
                gateQrGroup.visibility = View.GONE
                gatePhoneGroup.visibility = View.GONE
                gate2faGroup.visibility = View.GONE
                btnGateRetry.visibility = View.GONE
                gateLoadingStatus.text = if (state == GateState.Checking) {
                    "Initializing TPot.G..."
                } else {
                    "Booting embedded Rust MTProto engine..."
                }
                clearGateError()
            }

            GateState.NeedsApiCreds -> {
                stopQrPolling()
                loginOverlay.visibility = View.VISIBLE
                loginModeCard.visibility = View.GONE
                btnEditApiCreds.visibility = View.GONE
                gateLoadingGroup.visibility = View.GONE
                gateApiGroup.visibility = View.VISIBLE
                gateQrGroup.visibility = View.GONE
                gatePhoneGroup.visibility = View.GONE
                gate2faGroup.visibility = View.GONE
                btnGateRetry.visibility = View.GONE
                clearGateError()
                val creds = TgPowerApp.instance.credentialStore
                if (creds.apiId > 0 && etGateApiId.text.isNullOrBlank()) {
                    etGateApiId.setText(creds.apiId.toString())
                }
                if (creds.apiHash.isNotBlank() && etGateApiHash.text.isNullOrBlank()) {
                    etGateApiHash.setText(creds.apiHash)
                }
                etGateApiId.requestFocus()
            }

            GateState.NeedsSlot0Login -> {
                loginOverlay.visibility = View.VISIBLE
                gateLoadingGroup.visibility = View.GONE
                gateApiGroup.visibility = View.GONE
                btnGateRetry.visibility = View.GONE
                btnEditApiCreds.visibility = View.VISIBLE
                renderGateLoginStep()
                if (loginStep == TvLoginStep.QR && qrPollJob?.isActive != true) {
                    startQrLoginFlow()
                }
            }

            is GateState.Error -> {
                stopQrPolling()
                loginOverlay.visibility = View.VISIBLE
                loginModeCard.visibility = View.GONE
                btnEditApiCreds.visibility = View.GONE
                gateLoadingGroup.visibility = View.GONE
                gateApiGroup.visibility = View.GONE
                gateQrGroup.visibility = View.GONE
                gatePhoneGroup.visibility = View.GONE
                gate2faGroup.visibility = View.GONE
                btnGateRetry.visibility = View.VISIBLE
                showGateError(state.message)
                btnGateRetry.requestFocus()
            }

            GateState.Ready -> {
                stopQrPolling()
                val wasVisible = loginOverlay.visibility == View.VISIBLE
                loginOverlay.visibility = View.GONE
                clearGateError()
                if (wasVisible) {
                    navChat.requestFocus()
                }
            }
        }
    }

    private fun renderGateLoginStep() {
        val showModeSwitcher = loginStep != TvLoginStep.TWO_FACTOR
        loginModeCard.visibility = if (showModeSwitcher) View.VISIBLE else View.GONE
        updateModePillStyles(isQr = loginStep == TvLoginStep.QR)

        gateQrGroup.visibility = if (loginStep == TvLoginStep.QR) View.VISIBLE else View.GONE
        gatePhoneGroup.visibility =
            if (loginStep == TvLoginStep.PHONE || loginStep == TvLoginStep.OTP) View.VISIBLE else View.GONE
        gatePhoneInputGroup.visibility = if (loginStep == TvLoginStep.PHONE) View.VISIBLE else View.GONE
        gateOtpGroup.visibility = if (loginStep == TvLoginStep.OTP) View.VISIBLE else View.GONE
        gate2faGroup.visibility = if (loginStep == TvLoginStep.TWO_FACTOR) View.VISIBLE else View.GONE

        btnQrLoginMode.isEnabled = !loginBusy
        btnPhoneLoginMode.isEnabled = !loginBusy
        btnSendCode.isEnabled = !loginBusy
        btnVerifyOtp.isEnabled = !loginBusy
        btnChangePhone.isEnabled = !loginBusy
        btnVerify2fa.isEnabled = !loginBusy
        btn2faBack.isEnabled = !loginBusy

        btnSendCode.text = if (loginBusy && loginStep == TvLoginStep.PHONE) "Sending Code..." else "Send Verification Code"
        btnVerifyOtp.text = if (loginBusy && loginStep == TvLoginStep.OTP) "Signing In..." else "Verify & Sign In"
        btnVerify2fa.text = if (loginBusy && loginStep == TvLoginStep.TWO_FACTOR) "Verifying..." else "Verify 2FA Password"
        btn2faBack.text = if (twoFactorOrigin == TvLoginStep.QR) "Back to QR Login" else "Back to Phone Login"

        if (loginStep == TvLoginStep.TWO_FACTOR && !twoFactorHint.isNullOrBlank()) {
            tv2faHint.visibility = View.VISIBLE
            tv2faHint.text = "Password hint: $twoFactorHint"
        } else {
            tv2faHint.visibility = View.GONE
        }
    }

    private fun updateModePillStyles(isQr: Boolean) {
        val activeBg = ContextCompat.getColor(this, R.color.tv_accent_primary)
        val activeText = ContextCompat.getColor(this, R.color.tv_on_accent_primary)
        val inactiveText = ContextCompat.getColor(this, R.color.tv_text_primary)

        if (isQr) {
            btnQrLoginMode.backgroundTintList = ColorStateList.valueOf(activeBg)
            btnQrLoginMode.setTextColor(activeText)
            btnPhoneLoginMode.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            btnPhoneLoginMode.setTextColor(inactiveText)
        } else {
            btnPhoneLoginMode.backgroundTintList = ColorStateList.valueOf(activeBg)
            btnPhoneLoginMode.setTextColor(activeText)
            btnQrLoginMode.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            btnQrLoginMode.setTextColor(inactiveText)
        }
    }

    private fun startQrLoginFlow() {
        stopQrPolling()
        currentQrUrl = null
        ivQrCode.setImageDrawable(null)
        gateQrLoading.visibility = View.VISIBLE
        tvQrStatus.text = "Generating QR code..."
        btnQrRefresh.isEnabled = false
        clearGateError()

        qrPollJob = lifecycleScope.launch {
            val apiResult = runCatching {
                TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
            }
            val api = apiResult.getOrElse { err ->
                gateQrLoading.visibility = View.GONE
                btnQrRefresh.isEnabled = true
                tvQrStatus.text = "Core unavailable. Press Refresh QR to retry."
                showGateError(err.message ?: "Failed to connect to MTProto core")
                return@launch
            }

            val startRes = runCatching { api.startQrLogin(slot = 0) }
            val initial = startRes.getOrElse { err ->
                gateQrLoading.visibility = View.GONE
                btnQrRefresh.isEnabled = true
                tvQrStatus.text = "Failed to generate QR code."
                showGateError(err.message ?: "QR login start failed")
                btnQrRefresh.requestFocus()
                return@launch
            }

            if (handleTerminalQrResponse(initial)) return@launch

            val initialUrl = initial.url
            val initialToken = initial.loginTokenId
            if (initialUrl.isNullOrBlank() || initialToken.isNullOrBlank()) {
                gateQrLoading.visibility = View.GONE
                btnQrRefresh.isEnabled = true
                tvQrStatus.text = "Invalid QR token from core."
                return@launch
            }

            activeLoginTokenId = initialToken
            renderQrBitmap(initialUrl)
            gateQrLoading.visibility = View.GONE
            btnQrRefresh.isEnabled = true
            tvQrStatus.text = "Scan with Telegram → Settings → Devices → Link Desktop Device"
            btnQrRefresh.requestFocus()

            while (isActive &&
                loginStep == TvLoginStep.QR &&
                sessionVm.gateState.value is GateState.NeedsSlot0Login
            ) {
                delay(QR_POLL_INTERVAL_MS)
                val pollRes = runCatching { api.pollQrLogin(slot = 0, loginTokenId = activeLoginTokenId) }
                if (pollRes.isFailure) {
                    val err = pollRes.exceptionOrNull()
                    tvQrStatus.text = "Waiting for scan (${err?.message ?: "retrying"})..."
                    continue
                }
                val polled = pollRes.getOrThrow()

                if (handleTerminalQrResponse(polled)) return@launch

                if (polled.isPending) {
                    if (!polled.loginTokenId.isNullOrBlank()) {
                        activeLoginTokenId = polled.loginTokenId
                    }
                    if (!polled.url.isNullOrBlank() && polled.url != currentQrUrl) {
                        renderQrBitmap(polled.url)
                    }
                }
            }
        }
    }

    private suspend fun handleTerminalQrResponse(resp: QrLoginResponse): Boolean {
        return when {
            resp.isAuthorized -> {
                gateQrLoading.visibility = View.GONE
                btnQrRefresh.isEnabled = true
                onSlot0LoginSuccess(
                    userId = resp.userId,
                    name = resp.name,
                    username = resp.username,
                    phone = resp.phone,
                    isPremium = resp.isPremium,
                )
                true
            }

            resp.isTwoFactorRequired -> {
                gateQrLoading.visibility = View.GONE
                btnQrRefresh.isEnabled = true
                twoFactorOrigin = TvLoginStep.QR
                if (!resp.loginTokenId.isNullOrBlank()) {
                    activeLoginTokenId = resp.loginTokenId
                }
                twoFactorHint = resp.hint
                loginStep = TvLoginStep.TWO_FACTOR
                etLogin2fa.setText("")
                renderGateLoginStep()
                etLogin2fa.requestFocus()
                true
            }

            resp.isExpired -> {
                gateQrLoading.visibility = View.GONE
                btnQrRefresh.isEnabled = true
                tvQrStatus.text = "QR code expired. Press Refresh QR to generate a new one."
                btnQrRefresh.requestFocus()
                true
            }

            else -> false
        }
    }

    private suspend fun renderQrBitmap(url: String) {
        currentQrUrl = url
        val bitmap = withContext(Dispatchers.Default) {
            generateQrBitmap(url, sizePx = 512)
        }
        ivQrCode.setImageBitmap(bitmap)
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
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

    private fun onSlot0LoginSuccess(
        userId: Long,
        name: String,
        username: String?,
        phone: String?,
        isPremium: Boolean,
    ) {
        stopQrPolling()
        currentQrUrl = null
        loginStep = TvLoginStep.QR
        sessionVm.onSlot0Authorized(
            AccountMetadata(
                slot = 0,
                userId = userId,
                name = name,
                username = username,
                phone = phone,
                isPremium = isPremium,
                authorized = true,
            ),
        )
    }

    private fun stopQrPolling() {
        qrPollJob?.cancel()
        qrPollJob = null
    }

    private fun showGateError(message: String) {
        tvGateError.visibility = View.VISIBLE
        tvGateError.text = message
    }

    private fun clearGateError() {
        tvGateError.visibility = View.GONE
    }

    private fun selectTab(tab: TvTab) {
        val activeColor = ContextCompat.getColor(this, R.color.suite_scrim_text_white)
        val mutedColor = ContextCompat.getColor(this, R.color.suite_nav_dark_text_muted)

        val entries = listOf(
            Triple(TvTab.CINEMA, navCinema, R.id.tvNavCinemaIcon to R.id.tvNavCinemaLabel),
            Triple(TvTab.CHAT, navChat, R.id.tvNavChatIcon to R.id.tvNavChatLabel),
            Triple(TvTab.TRANSFERS, navTransfers, R.id.tvNavTransfersIcon to R.id.tvNavTransfersLabel),
            Triple(TvTab.SNIFFER, navSniffer, R.id.tvNavSnifferIcon to R.id.tvNavSnifferLabel),
            Triple(TvTab.SETTINGS, navSettings, R.id.tvNavSettingsIcon to R.id.tvNavSettingsLabel),
        )
        entries.forEach { (itemTab, row, ids) ->
            val active = itemTab == tab
            row.isSelected = active
            findViewById<ImageView>(ids.first).setColorFilter(if (active) activeColor else mutedColor)
            findViewById<TextView>(ids.second).setTextColor(if (active) activeColor else mutedColor)
        }

        val (fragment: Fragment, status: String) = when (tab) {
            TvTab.CINEMA -> TvCinemaFragment() to "4K Cinema Vault"
            TvTab.CHAT -> TvChatsFragment() to "D-Pad Ready"
            TvTab.TRANSFERS -> TvTransfersFragment() to "3 Pool Slots"
            TvTab.SNIFFER -> TvSnifferFragment() to "Live Listener"
            TvTab.SETTINGS -> TvSettingsFragment() to "Keystore Active"
        }
        sidebarStatus.text = status

        supportFragmentManager.beginTransaction()
            .replace(R.id.main_browse_fragment, fragment)
            .commit()
    }

    private companion object {
        const val QR_POLL_INTERVAL_MS = 2_000L
    }
}
