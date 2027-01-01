package com.tgpowersuite.app.tv.ui.player

import com.tgpowersuite.app.tv.ui.components.TvSidePanel
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaSession
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.RustCoreBridge
import com.tgpowersuite.app.core.TelemetryClient
import com.tgpowersuite.app.data.CredentialStore
import com.tgpowersuite.app.tv.player.AdaptiveLoadControl
import com.tgpowersuite.app.tv.player.AdaptivePolicySnapshot
import com.tgpowersuite.app.tv.player.AudioTrackCandidate
import com.tgpowersuite.app.tv.player.AudioFormatDescriptor
import com.tgpowersuite.app.tv.player.AudioTrackPrefs
import com.tgpowersuite.app.tv.player.DeviceCapabilityProbe
import com.tgpowersuite.app.tv.player.FormatCompatibilityResolver
import com.tgpowersuite.app.tv.player.HdrFormat
import com.tgpowersuite.app.tv.player.PlaybackCapabilities
import com.tgpowersuite.app.tv.player.PlaybackCoordinator
import com.tgpowersuite.app.tv.player.VideoFormatDescriptor
import com.tgpowersuite.app.tv.player.PlaybackPerfRecorder
import com.tgpowersuite.app.tv.player.PlaybackResumeState
import com.tgpowersuite.app.tv.player.PlaybackResumeStore
import com.tgpowersuite.app.tv.player.PlayerBackAction
import com.tgpowersuite.app.tv.player.PlayerStatusBadge
import com.tgpowersuite.app.tv.player.RebufferCause
import com.tgpowersuite.app.tv.player.RecoveryActionExecutor
import com.tgpowersuite.app.tv.player.RecoveryRuntimeHooks
import com.tgpowersuite.app.tv.player.RecoverySignals
import com.tgpowersuite.app.tv.player.RecoveryState
import com.tgpowersuite.app.tv.player.RecoveryStateMachine
import com.tgpowersuite.app.tv.player.SeekAccumulator
import com.tgpowersuite.app.tv.player.StableTrackDescriptor
import com.tgpowersuite.app.tv.player.StreamAuthHeaders
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import com.tgpowersuite.app.tv.player.TvPlayerOverlayState
import com.tgpowersuite.app.tv.ui.components.TvActionButton
import com.tgpowersuite.app.tv.ui.components.TvBadge
import com.tgpowersuite.app.tv.ui.components.TvPrimaryButton
import com.tgpowersuite.app.tv.ui.components.TvSecondaryButton
import com.tgpowersuite.app.tv.ui.components.requestFocusWithRetry
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import com.tgpowersuite.app.tv.ui.theme.TvTokens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val playerProgressIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private val playerOkHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()
}

private fun buildMediaItem(streamUrl: String, mimeType: String?): MediaItem =
    MediaItem.Builder()
        .setUri(Uri.parse(streamUrl))
        .apply {
            if (!mimeType.isNullOrBlank() && !mimeType.equals("application/octet-stream", ignoreCase = true)) {
                setMimeType(mimeType)
            }
        }
        .build()

private fun refreshLocalStreamUrlToken(url: String, chatId: Long, messageId: Long): String {
    if (!StreamAuthHeaders.isLocalCoreUrl(url) || chatId == 0L || messageId <= 0L) return url
    val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return url
    if (parsed.getQueryParameter("st") == null) return url
    val freshToken = RustCoreBridge.mintStreamToken(chatId, messageId) ?: return url
    val builder = parsed.buildUpon().clearQuery()
    var replaced = false
    for (name in parsed.queryParameterNames) {
        if (name == "st") {
            if (!replaced) {
                builder.appendQueryParameter("st", freshToken)
                replaced = true
            }
        } else {
            for (value in parsed.getQueryParameters(name)) {
                builder.appendQueryParameter(name, value)
            }
        }
    }
    if (!replaced) {
        builder.appendQueryParameter("st", freshToken)
    }
    return builder.build().toString()
}

data class TvPlayerRequest(
    val title: String,
    val streamUrl: String,
    val chatId: Long,
    val messageId: Long,
    val durationSec: Int,
    val resumePositionMs: Long = 0L,
    val fileSize: Long = 0L,
    val mimeType: String? = null,
    /// Phase 3: playback session ID to correlate all requests within a playback session.
    val sessionId: String? = null,
    /// Phase 3: playback generation - incremented on every seek/resume to invalidate obsolete reads.
    val generationId: Long = 0L,
    /// Phase 13.1: Telegram account slot for account-isolated resume identity.
    val accountSlot: Int = 0,
)

val TvPlayerRequestSaver: Saver<TvPlayerRequest?, Bundle> = Saver(
    save = { req ->
        Bundle().apply {
            if (req != null) {
                putBoolean("has_req", true)
                putString("title", req.title)
                putString("streamUrl", req.streamUrl)
                putLong("chatId", req.chatId)
                putLong("messageId", req.messageId)
                putInt("durationSec", req.durationSec)
                putLong("resumePositionMs", req.resumePositionMs)
                putLong("fileSize", req.fileSize)
                putString("mimeType", req.mimeType)
                putString("sessionId", req.sessionId)
                putLong("generationId", req.generationId)
                putInt("accountSlot", req.accountSlot)
            }
        }
    },
    restore = { bundle ->
        if (!bundle.getBoolean("has_req", false)) return@Saver null
        TvPlayerRequest(
            title = bundle.getString("title") ?: return@Saver null,
            streamUrl = bundle.getString("streamUrl") ?: return@Saver null,
            chatId = bundle.getLong("chatId"),
            messageId = bundle.getLong("messageId"),
            durationSec = bundle.getInt("durationSec"),
            resumePositionMs = bundle.getLong("resumePositionMs"),
            fileSize = bundle.getLong("fileSize"),
            mimeType = bundle.getString("mimeType"),
            sessionId = bundle.getString("sessionId"),
            generationId = bundle.getLong("generationId", 0L),
            accountSlot = bundle.getInt("accountSlot", 0),
        )
    },
)

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private enum class TrackBadgeTone {
    PREMIUM,
    LOSSLESS,
    CODEC,
    CHANNEL,
}

private data class TrackBadge(
    val text: String,
    val tone: TrackBadgeTone,
)

private data class TrackOption(
    val label: String,
    val badges: List<TrackBadge> = emptyList(),
    val group: Tracks.Group,
    val trackIndex: Int,
    val selected: Boolean,
)

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvPlayerScreen(
    request: TvPlayerRequest,
    onClose: () -> Unit,
    onOpenExternalVlc: (Long) -> Unit,
    nextEpisodeLabel: String? = null,
    onPlayNextEpisode: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val p = LocalTPotPalette.current
    val playerPalette = remember(p) {
        if (p.isDark) {
            p
        } else {
            p.copy(
                isDark = true,
                bgRoot = Color(0xFF070C10),
                bgSurface = Color(0xFF141D24),
                bgSurfaceAlt = Color(0xFF1D2832),
                borderSubtle = Color(0xFF334155),
                accentBright = Color(0xFF65EBD4),
                accentDim = Color(0xFF0B2E26),
                onAccent = Color(0xFF081012),
                textPrimary = Color(0xFFF8FAFC),
                textSecondary = Color(0xFFCBD5E1),
                textMuted = Color(0xFF94A3B8),
            )
        }
    }

    DisposableEffect(context) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    var playbackError by remember { mutableStateOf<String?>(null) }
    var errorSuppressVlc by remember { mutableStateOf(false) }
    var errorCooldownSeconds by remember { mutableIntStateOf(0) }

    LaunchedEffect(errorCooldownSeconds) {
        if (errorCooldownSeconds > 0) {
            delay(1_000L)
            errorCooldownSeconds--
        }
    }

    val tvPrefs = remember { context.getSharedPreferences("tv_ui_prefs", android.content.Context.MODE_PRIVATE) }
    val credentialStore = remember { TgPowerApp.instance.credentialStore }
    val audioTrackPrefs = remember(tvPrefs) { AudioTrackPrefs(tvPrefs) }
    val mediaKey = remember(request.chatId, request.messageId, request.streamUrl) {
        AudioTrackPrefs.buildMediaKey(request.chatId, request.messageId)
            ?: AudioTrackPrefs.buildUrlMediaKey(request.streamUrl)
    }
    // Phase 13 / 13.1: account-isolated durable atomic resume store (excludes file_reference/secrets).
    val resumeStore = remember(context) {
        PlaybackResumeStore(File(context.filesDir, "playback_resume"))
    }
    val effectiveAccountSlot = remember(request.accountSlot, credentialStore) {
        if (request.accountSlot > 0) request.accountSlot else credentialStore.activeSlot
    }
    val stableMediaIdentity = remember(effectiveAccountSlot, request.chatId, request.messageId, request.fileSize) {
        PlaybackResumeState.buildStableMediaIdentity(
            accountSlot = effectiveAccountSlot,
            chatId = request.chatId,
            messageId = request.messageId,
            sizeBytes = request.fileSize,
        )
    }
    val resumePlan = remember(resumeStore, stableMediaIdentity) {
        resumeStore.resolveResumePlan(
            expectedMediaIdentity = stableMediaIdentity,
            remoteMetadataAvailable = request.fileSize > 0L || request.durationSec > 0,
        )
    }
    val initialResumePositionMs = remember(request.resumePositionMs, resumePlan) {
        when {
            request.resumePositionMs > 2_000L -> request.resumePositionMs
            resumePlan.valid && resumePlan.targetPositionMs > 2_000L -> resumePlan.targetPositionMs
            else -> 0L
        }
    }
    val resumeStateVersion = remember(stableMediaIdentity) { AtomicLong(0L) }
    val lastRenderedPosRef = remember(stableMediaIdentity) { AtomicLong(initialResumePositionMs) }
    val lastCommittedSeekPosRef = remember(stableMediaIdentity) { AtomicLong(-1L) }
    val resumeSelectedAudio = remember(stableMediaIdentity) { mutableStateOf(resumePlan.audioTrack) }
    val resumeSelectedSubtitle = remember(stableMediaIdentity) { mutableStateOf(resumePlan.subtitleTrack) }
    val resumeSubtitlesEnabled = remember(stableMediaIdentity) { mutableStateOf(resumePlan.subtitlesEnabled) }
    var decoderMode by remember(request.streamUrl) { mutableStateOf(credentialStore.tvDecoderMode) }
    val attemptedSwFallbackSignatures = remember(request.streamUrl) { mutableSetOf<String>() }
    var pendingFallbackResumePosMs by remember(request.streamUrl) { mutableLongStateOf(-1L) }
    val initialSubSizeSp = remember(request.streamUrl) { credentialStore.tvSubtitleSizeSp }
    var subtitleStyle by remember(request.streamUrl, initialSubSizeSp) {
        mutableStateOf(SubtitleStylePrefs.loadFrom(tvPrefs, defaultSizeSp = initialSubSizeSp))
    }
    val playbackStartElapsedMs = remember(request.streamUrl) { SystemClock.elapsedRealtime() }
    val playbackCoordinator = remember(request.streamUrl) {
        PlaybackCoordinator(
            sessionId = request.sessionId?.takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString(),
            adaptiveEnabled = false,
            clockMs = { SystemClock.elapsedRealtime() },
        )
    }
    val recoveryStateMachine = remember(request.streamUrl) { RecoveryStateMachine() }
    // Phase 14.2: read-only capability probe (never alters playback, track selection, or LoadControl).
    val capabilityProbe = remember(context) { DeviceCapabilityProbe(context) }
    var playbackCapabilities by remember(context) { mutableStateOf(capabilityProbe.probe()) }
    DisposableEffect(capabilityProbe) {
        val handle = capabilityProbe.registerListeners { refreshed ->
            playbackCapabilities = refreshed.copy(activeSelection = playbackCapabilities.activeSelection)
        }
        onDispose { handle.close() }
    }
    val perfRecorder = remember(request.streamUrl) {
        PlaybackPerfRecorder(
            sessionId = playbackCoordinator.sessionId,
            playStartedAtMs = playbackStartElapsedMs,
            initialGenerationId = playbackCoordinator.generation,
        )
    }
    var lastNetworkCondition by remember(request.streamUrl) { mutableStateOf("UNKNOWN") }
    var lastTelegramErrorKind by remember(request.streamUrl) { mutableStateOf<String?>(null) }
    var decoderErrorCount by remember(request.streamUrl) { mutableIntStateOf(0) }
    var pendingRecoveryPolicyTrigger by remember(request.streamUrl) { mutableIntStateOf(0) }
    var pendingRecoveryForceP0 by remember(request.streamUrl) { mutableStateOf(false) }
    val adaptiveLoadControl = remember(request.streamUrl) {
        val baseLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 20_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 2_500,
                /* bufferForPlaybackAfterRebufferMs = */ 6_000,
            )
            .setTargetBufferBytes(48 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        AdaptiveLoadControl(
            delegate = baseLoadControl,
            clockMs = { SystemClock.elapsedRealtime() },
            initialAdaptiveEnabled = false,
        )
    }

    val player = remember(request.streamUrl, decoderMode) {
        val renderersFactory = DefaultRenderersFactory(context).apply {
            when (decoderMode) {
                CredentialStore.TV_DECODER_SW -> {
                    setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
                    setEnableDecoderFallback(true)
                    setMediaCodecSelector(
                        MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                            val infos = MediaCodecSelector.DEFAULT.getDecoderInfos(
                                mimeType,
                                requiresSecureDecoder,
                                requiresTunnelingDecoder,
                            )
                            val (sw, hw) = infos.partition { info ->
                                info.softwareOnly ||
                                    info.name.startsWith("c2.android.", ignoreCase = true) ||
                                    info.name.startsWith("omx.google.", ignoreCase = true)
                            }
                            if (sw.isNotEmpty()) sw + hw else infos
                        },
                    )
                }
                CredentialStore.TV_DECODER_HW -> {
                    setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                    setEnableDecoderFallback(true)
                }
                else -> {
                    setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                    setEnableDecoderFallback(true)
                }
            }
        }
        val authToken = if (StreamAuthHeaders.isLocalCoreUrl(request.streamUrl)) {
            RustCoreBridge.authToken
        } else {
            null
        }
        val requestHeaders = StreamAuthHeaders.buildHeaderMap(request.streamUrl, authToken)
        val httpFactory = OkHttpDataSource.Factory(playerOkHttpClient)
            .setDefaultRequestProperties(requestHeaders)
        val isCbrFriendlyContainer = run {
            val m = request.mimeType?.lowercase(Locale.ROOT).orEmpty()
            val t = request.title.lowercase(Locale.ROOT)
            m.contains("mp2t") || m.contains("mpeg") || m.contains("aac") || m.contains("flv") ||
                t.endsWith(".ts") || t.endsWith(".m2ts") || t.endsWith(".mp3") || t.endsWith(".aac") || t.endsWith(".flv")
        }
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(isCbrFriendlyContainer)
            .setConstantBitrateSeekingAlwaysEnabled(false)
        val savedAudioCodes = audioTrackPrefs.getPreferredLanguageCodes(mediaKey)
            .ifEmpty { resolvePrefLangCodes(tvPrefs.getString("audio_lang", null)) }
        val savedSubLabel = tvPrefs.getString("subtitle_lang", null)
        val savedSubEnabled = tvPrefs.getBoolean("subtitle_enabled", !savedSubLabel.equals("Off", ignoreCase = true))
        val savedSubCodes = resolvePrefLangCodes(savedSubLabel)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val resumeTargetMs = if (pendingFallbackResumePosMs >= 0L) {
            pendingFallbackResumePosMs
        } else {
            initialResumePositionMs
        }
        val effectiveStreamUrl = if (pendingFallbackResumePosMs >= 0L) {
            refreshLocalStreamUrlToken(request.streamUrl, request.chatId, request.messageId)
        } else {
            request.streamUrl
        }
        val mediaItem = buildMediaItem(effectiveStreamUrl, request.mimeType)

        ExoPlayer.Builder(context, renderersFactory)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setLoadControl(adaptiveLoadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory, extractorsFactory))
            .build()
            .apply {
                // Phase 4: EXACT seeking ensures accurate presentation timestamp instead of closest sync point
                setSeekParameters(SeekParameters.EXACT)
                if (resumePlan.valid && resumePlan.playbackSpeed != 1.0f) {
                    playbackParameters = PlaybackParameters(resumePlan.playbackSpeed.coerceIn(0.25f, 4.0f))
                }
                trackSelectionParameters = trackSelectionParameters.buildUpon().apply {
                    val prefAudioCodes = if (savedAudioCodes.isNotEmpty()) {
                        savedAudioCodes
                    } else {
                        listOfNotNull(resumePlan.audioTrack?.language)
                    }
                    if (prefAudioCodes.isNotEmpty()) setPreferredAudioLanguages(*prefAudioCodes.toTypedArray())
                    val effectiveSubEnabled = if (resumePlan.valid) resumePlan.subtitlesEnabled else savedSubEnabled
                    val prefSubCodes = if (savedSubCodes.isNotEmpty()) {
                        savedSubCodes
                    } else {
                        listOfNotNull(resumePlan.subtitleTrack?.language)
                    }
                    if (!effectiveSubEnabled || savedSubLabel.equals("Off", ignoreCase = true) && !resumePlan.valid) {
                        setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    } else {
                        setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        if (prefSubCodes.isNotEmpty()) setPreferredTextLanguages(*prefSubCodes.toTypedArray())
                    }
                }.build()
                setMediaItem(mediaItem)
                if (resumeTargetMs > 2_000L || (pendingFallbackResumePosMs > 0L && resumeTargetMs > 0L)) {
                    seekTo(resumeTargetMs)
                }
                prepare()
                playWhenReady = true
            }
    }

    var isPlaying by remember { mutableStateOf(false) }
    var playWhenReadyState by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(initialResumePositionMs) }
    var bufferedPosMs by remember { mutableLongStateOf(0L) }
    var totalDurationMs by remember { mutableLongStateOf((request.durationSec * 1000L).coerceAtLeast(0L)) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubTargetMs by remember { mutableLongStateOf(initialResumePositionMs) }
    val seekAccumulator = remember(request.streamUrl) { SeekAccumulator(debounceMs = 260L) }
    var seekFlushTick by remember { mutableIntStateOf(0) }
    var seekRepeatSeen by remember { mutableStateOf(false) }
    var seekHoldFromHidden by remember { mutableStateOf(false) }
    var hudVisible by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableIntStateOf(0) }
    var playbackSpeed by remember {
        mutableFloatStateOf(if (resumePlan.valid) resumePlan.playbackSpeed.coerceIn(0.25f, 4.0f) else 1f)
    }
    var showQuality by remember { mutableStateOf(false) }
    var showSpeed by remember { mutableStateOf(false) }
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }
    var showDetailsDialog by remember { mutableStateOf(false) }
    var sideSeekDeltaMs by remember { mutableLongStateOf(0L) }
    var sideSeekVisible by remember { mutableStateOf(false) }
    var sideSeekTick by remember { mutableIntStateOf(0) }
    var activeStreamUrl by remember(request.streamUrl) { mutableStateOf(request.streamUrl) }
    var tracksSnapshot by remember { mutableStateOf<Tracks>(Tracks.EMPTY) }
    val videoTracks = remember(tracksSnapshot) { extractTracks(tracksSnapshot, C.TRACK_TYPE_VIDEO) }
    val audioTracks = remember(tracksSnapshot) { extractTracks(tracksSnapshot, C.TRACK_TYPE_AUDIO) }
    val subtitleTracks = remember(tracksSnapshot) { extractTracks(tracksSnapshot, C.TRACK_TYPE_TEXT) }
    val activeVideoBadges = remember(videoTracks) { videoTracks.firstOrNull { it.selected }?.badges.orEmpty() }
    val diagnosticsSummary = remember(videoTracks, audioTracks, playbackCapabilities, request.mimeType) {
        val vFmt = videoTracks.firstOrNull { it.selected }?.let { opt ->
            val fmt = opt.group.getTrackFormat(opt.trackIndex)
            val colorTransfer = fmt.colorInfo?.colorTransfer
            val mime = fmt.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
            val codecs = fmt.codecs?.lowercase(Locale.ROOT).orEmpty()
            val hdr = when {
                mime == "video/dolby-vision" || "dvhe" in codecs || "dvh1" in codecs || "dvav" in codecs -> HdrFormat.DOLBY_VISION
                colorTransfer == C.COLOR_TRANSFER_ST2084 -> HdrFormat.HDR10
                colorTransfer == C.COLOR_TRANSFER_HLG -> HdrFormat.HLG
                else -> null
            }
            val bitDepth = if (hdr != null || "main10" in codecs || "hvc1.2" in codecs || "hev1.2" in codecs) 10 else 8
            VideoFormatDescriptor(
                mimeType = mime,
                codecs = fmt.codecs,
                width = fmt.width.coerceAtLeast(0),
                height = fmt.height.coerceAtLeast(0),
                frameRate = fmt.frameRate.takeIf { it > 0f }?.toDouble() ?: 0.0,
                bitDepth = bitDepth,
                hdrFormat = hdr,
            )
        }
        val aFmt = audioTracks.firstOrNull { it.selected }?.let { opt ->
            val fmt = opt.group.getTrackFormat(opt.trackIndex)
            val mime = fmt.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
            val codecs = fmt.codecs?.lowercase(Locale.ROOT).orEmpty()
            val isAtmos = mime == "audio/eac3-joc" || "joc" in codecs || "ec+3" in codecs
            AudioFormatDescriptor(
                mimeType = mime,
                codecs = fmt.codecs,
                channelCount = fmt.channelCount.coerceAtLeast(0),
                sampleRateHz = fmt.sampleRate.coerceAtLeast(0),
                isAtmos = isAtmos,
            )
        }
        FormatCompatibilityResolver.buildDiagnosticsSnapshot(
            container = request.mimeType?.substringAfter('/'),
            videoFormat = vFmt,
            audioFormat = aFmt,
            capabilities = playbackCapabilities,
        ).toCompactSummary()
    }
    val hasQualityButton = videoTracks.size > 1
    val hasNextEpisode = nextEpisodeLabel != null && onPlayNextEpisode != null
    val rootFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    val nextEpFocus = remember { FocusRequester() }
    val seekbarFocus = remember { FocusRequester() }
    val playPauseFocus = remember { FocusRequester() }
    val qualityFocus = remember { FocusRequester() }
    val audioFocus = remember { FocusRequester() }
    val subtitlesFocus = remember { FocusRequester() }
    val speedFocus = remember { FocusRequester() }
    val moreFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val errorVlcFocus = remember { FocusRequester() }
    var lastFocusedHudTarget by remember { mutableStateOf(playPauseFocus) }
    var pendingDialogReturnTarget by remember { mutableStateOf<FocusRequester?>(null) }

    fun resolveHudTarget(candidate: FocusRequester): FocusRequester {
        return when {
            candidate === qualityFocus && !hasQualityButton -> audioFocus
            candidate === nextEpFocus && !hasNextEpisode -> backFocus
            else -> candidate
        }
    }

    fun effectiveDurationMs(): Long {
        val playerDur = player.duration
        return when {
            playerDur > 0L && playerDur != C.TIME_UNSET -> playerDur
            totalDurationMs > 0L -> totalDurationMs
            else -> 0L
        }
    }

    fun buildTrackDescriptor(opt: TrackOption): StableTrackDescriptor {
        val fmt = opt.group.getTrackFormat(opt.trackIndex)
        return StableTrackDescriptor(
            language = fmt.language,
            label = fmt.label ?: opt.label,
            mimeType = fmt.sampleMimeType ?: fmt.codecs,
            channelCount = fmt.channelCount.coerceAtLeast(0),
        )
    }

    fun persistResumeSnapshot(committedPosMs: Long, force: Boolean, synchronous: Boolean = false) {
        if (committedPosMs < 0L) return
        val dur = effectiveDurationMs()
        val snapshot = PlaybackResumeState(
            chatId = request.chatId,
            messageId = request.messageId,
            mediaIdentity = stableMediaIdentity,
            lastCommittedPositionMs = committedPosMs,
            lastRenderedPositionMs = lastRenderedPosRef.get().coerceAtLeast(0L),
            durationMs = dur,
            playbackSpeed = playbackSpeed.coerceIn(0.25f, 4.0f),
            audioTrack = resumeSelectedAudio.value,
            subtitleTrack = resumeSelectedSubtitle.value,
            subtitlesEnabled = resumeSubtitlesEnabled.value,
            updatedAtMs = System.currentTimeMillis(),
            stateVersion = resumeStateVersion.incrementAndGet(),
            generationId = playbackCoordinator.generation,
            accountSlot = effectiveAccountSlot,
        )
        if (synchronous) {
            runCatching { resumeStore.persist(snapshot, force = force) }
        } else {
            resumeStore.persistAsync(snapshot, force = force)
        }
    }

    fun seekToSafe(targetMs: Long) {
        seekAccumulator.cancel()
        val dur = effectiveDurationMs()
        val clamped = if (dur > 0L) targetMs.coerceIn(0L, dur) else targetMs.coerceAtLeast(0L)
        currentPosMs = clamped
        scrubTargetMs = clamped
        lastCommittedSeekPosRef.set(clamped)
        val newGen = playbackCoordinator.recordSeekCommitted()
        recoveryStateMachine.reset()
        lastTelegramErrorKind = null
        pendingRecoveryForceP0 = false
        perfRecorder.recordSeekRequested(playbackCoordinator.sessionId, newGen, SystemClock.elapsedRealtime())
        player.seekTo(clamped)
        persistResumeSnapshot(clamped, force = true)
        // Track latest generation in coordinator before returning.
        if (newGen > 0L) {
            pendingRecoveryPolicyTrigger++
        }
    }

    fun seekBySafe(deltaMs: Long) {
        val base = if (isScrubbing) scrubTargetMs else currentPosMs.coerceAtLeast(player.currentPosition.coerceAtLeast(0L))
        seekAccumulator.cancel()
        seekToSafe(base + deltaMs)
    }

    fun queueDebouncedSeek(deltaMs: Long) {
        val base = if (isScrubbing) scrubTargetMs else currentPosMs.coerceAtLeast(player.currentPosition.coerceAtLeast(0L))
        val target = seekAccumulator.addSeek(base, effectiveDurationMs(), deltaMs)
        currentPosMs = target
        scrubTargetMs = target
        seekFlushTick++
    }

    fun flushDebouncedSeek() {
        val target = seekAccumulator.flush() ?: return
        currentPosMs = target
        scrubTargetMs = target
        lastCommittedSeekPosRef.set(target)
        playbackCoordinator.recordSeekCommitted()
        recoveryStateMachine.reset()
        lastTelegramErrorKind = null
        pendingRecoveryForceP0 = false
        perfRecorder.recordSeekRequested(playbackCoordinator.sessionId, playbackCoordinator.generation, SystemClock.elapsedRealtime())
        player.seekTo(target)
        persistResumeSnapshot(target, force = true)
        pendingRecoveryPolicyTrigger++
    }

    fun togglePlayPause() {
        flushDebouncedSeek()
        if (player.playWhenReady) {
            player.pause()
        } else {
            player.play()
        }
        hudInteractionTick++
    }

    LaunchedEffect(seekFlushTick) {
        if (seekFlushTick > 0 && seekAccumulator.hasPending()) {
            delay(seekAccumulator.debounceMs)
            flushDebouncedSeek()
        }
    }

    LaunchedEffect(sideSeekTick) {
        if (sideSeekTick > 0) {
            delay(1_100L)
            sideSeekVisible = false
            sideSeekDeltaMs = 0L
        }
    }

    fun triggerSideSeekPill(stepMs: Long) {
        sideSeekDeltaMs = if (
            sideSeekVisible &&
            ((stepMs < 0L && sideSeekDeltaMs < 0L) || (stepMs > 0L && sideSeekDeltaMs > 0L))
        ) {
            sideSeekDeltaMs + stepMs
        } else {
            stepMs
        }
        sideSeekVisible = true
        sideSeekTick++
    }

    fun snapshotPosAndDur(): Pair<Long, Long> {
        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration.takeIf { it > 0 } ?: totalDurationMs
        return pos to dur
    }

    fun persistProgress(pos: Long, dur: Long) {
        if (dur <= 0L) return
        val completed = pos >= (dur * 90L) / 100L
        if (completed) {
            playerProgressIoScope.launch {
                runCatching {
                    val db = TgPowerApp.instance.localDb
                    db.deleteContinueWatching(request.chatId, request.messageId)
                    db.markPlaybackCompleted(
                        chatId = request.chatId,
                        messageId = request.messageId,
                        title = request.title,
                        filename = request.title,
                    )
                }
            }
        } else if (pos >= 2_000L) {
            playerProgressIoScope.launch {
                runCatching {
                    TgPowerApp.instance.localDb.upsertContinueWatching(
                        chatId = request.chatId,
                        messageId = request.messageId,
                        title = request.title,
                        filename = request.title,
                        positionMs = pos,
                        durationMs = dur,
                    )
                }
            }
        }
    }

    fun saveProgressNow() {
        val (pos, dur) = snapshotPosAndDur()
        val pendingSeek = lastCommittedSeekPosRef.get()
        val authoritativePos = if (pendingSeek >= 0L) pendingSeek else pos
        persistProgress(authoritativePos, dur)
        persistResumeSnapshot(authoritativePos, force = true, synchronous = true)
    }

    fun retryPlayback() {
        if (errorCooldownSeconds > 0) return
        playbackError = null
        errorSuppressVlc = false
        isBuffering = true
        seekHoldFromHidden = false
        seekRepeatSeen = false
        val resumeAt = currentPosMs.coerceAtLeast(player.currentPosition.coerceAtLeast(0L))
        val refreshedUrl = refreshLocalStreamUrlToken(activeStreamUrl, request.chatId, request.messageId)
        if (refreshedUrl != activeStreamUrl) {
            activeStreamUrl = refreshedUrl
            player.setMediaItem(buildMediaItem(refreshedUrl, request.mimeType))
        }
        if (resumeAt > 0L) {
            player.seekTo(resumeAt)
        }
        player.prepare()
        player.play()
        hudInteractionTick++
    }

    val recoveryActionExecutor = remember(request.streamUrl, playbackCoordinator, recoveryStateMachine) {
        RecoveryActionExecutor(
            sessionId = playbackCoordinator.sessionId,
            clockMs = { SystemClock.elapsedRealtime() },
            initialGeneration = playbackCoordinator.generation,
            hooks = object : RecoveryRuntimeHooks {
                override fun onSuppressPrefetchAndPrioritizeP0(sessionId: String, generation: Long) {
                    pendingRecoveryForceP0 = true
                    pendingRecoveryPolicyTrigger++
                }

                override fun onRetryTelegramFetch(sessionId: String, generation: Long, cause: RebufferCause) {
                    // Reuse existing retry path (preserves token refresh, resume position, and flood-wait).
                    if (errorCooldownSeconds <= 0) {
                        retryPlayback()
                    }
                }

                override fun onEvaluateDecoderFallback(sessionId: String, generation: Long, decoderName: String?) {
                    // Surface controlled diagnostic without recreating ExoPlayer automatically.
                    TelemetryClient.track(
                        context = context,
                        event = "decoder_fallback_recommended",
                        player = "media3",
                        meta = buildMap {
                            decoderName?.let { put("decoder", it) }
                            put("decoder_mode", decoderMode.lowercase(Locale.ROOT))
                        },
                    )
                    TelemetryClient.logError(
                        context = context,
                        component = "tv_player",
                        level = "warn",
                        errorCode = "decoder_fallback_recommended",
                        message = "Decoder fallback recommended (mode=${decoderMode.lowercase(Locale.ROOT)})",
                        meta = buildMap {
                            decoderName?.let { put("decoder", it) }
                            put("decoder_mode", decoderMode.lowercase(Locale.ROOT))
                        },
                    )
                }

                override fun onWaitForRecoveryBuffer(sessionId: String, generation: Long) {
                    // Allow AdaptiveLoadControl / DefaultLoadControl to keep buffering without restart.
                }

                override fun onResumeProgressivePrefetch(sessionId: String, generation: Long) {
                    pendingRecoveryForceP0 = false
                    pendingRecoveryPolicyTrigger++
                }

                override fun onHoldExhausted(sessionId: String, generation: Long, cause: RebufferCause?) {
                    hudVisible = true
                    TelemetryClient.track(
                        context = context,
                        event = "recovery_exhausted",
                        player = "media3",
                        meta = buildMap {
                            cause?.let { put("cause", it.name.lowercase(Locale.ROOT)) }
                        },
                    )
                    TelemetryClient.logError(
                        context = context,
                        component = "tv_player",
                        level = "error",
                        errorCode = "recovery_exhausted",
                        message = "TV playback recovery exhausted${cause?.let { " (cause=${it.name.lowercase(Locale.ROOT)})" } ?: ""}",
                        meta = buildMap {
                            cause?.let { put("cause", it.name.lowercase(Locale.ROOT)) }
                        },
                    )
                }

                override fun onCancelObsoleteRecovery(sessionId: String, obsoleteGeneration: Long) {
                    pendingRecoveryForceP0 = false
                }
            },
        )
    }

    DisposableEffect(player) {
        val mediaSession = runCatching {
            MediaSession.Builder(context, player)
                .setId("TvPlayer-${System.identityHashCode(player)}")
                .build()
        }.getOrNull()
        var streamReadyReported = false
        var playbackCompleteReported = false
        var audioPrefApplied = false
        TelemetryClient.track(
            context = context,
            event = "playback_start",
            player = "media3",
            meta = buildMap {
                put("decoder_mode", decoderMode.lowercase(Locale.ROOT))
                put("resumed", request.resumePositionMs > 2_000L)
                sanitizeMimeForTelemetry(request.mimeType)?.let { put("mime", it) }
            },
        )
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    playbackCoordinator.recordPlaybackReady(player.isPlaying)
                    if (playbackError != null) {
                        playbackError = null
                    }
                    if (!streamReadyReported) {
                        streamReadyReported = true
                        val ttfbMs = (SystemClock.elapsedRealtime() - playbackStartElapsedMs).coerceAtLeast(0L)
                        TelemetryClient.track(
                            context = context,
                            event = "stream_ready",
                            player = "media3",
                            durationMs = ttfbMs,
                            meta = buildSanitizedPlaybackMeta(
                                tracks = tracksSnapshot,
                                fallbackMime = request.mimeType,
                                error = null,
                                decoderFallbackEnabled = true,
                                decoderMode = decoderMode,
                            ),
                        )
                    }
                } else if (playbackState == Player.STATE_ENDED && !playbackCompleteReported) {
                    playbackCompleteReported = true
                    val elapsedMs = (SystemClock.elapsedRealtime() - playbackStartElapsedMs).coerceAtLeast(0L)
                    TelemetryClient.track(
                        context = context,
                        event = "playback_complete",
                        player = "media3",
                        durationMs = elapsedMs,
                        meta = buildSanitizedPlaybackMeta(
                            tracks = tracksSnapshot,
                            fallbackMime = request.mimeType,
                            error = null,
                            decoderFallbackEnabled = true,
                            decoderMode = decoderMode,
                        ),
                    )
                }
            }

            override fun onRenderedFirstFrame() {
                val nowMs = SystemClock.elapsedRealtime()
                val renderedPos = player.currentPosition.coerceAtLeast(0L)
                lastRenderedPosRef.set(renderedPos)
                if (lastCommittedSeekPosRef.get() >= 0L &&
                    kotlin.math.abs(renderedPos - lastCommittedSeekPosRef.get()) <= 2_500L
                ) {
                    lastCommittedSeekPosRef.set(-1L)
                }
                playbackCoordinator.recordFirstRenderedFrame(nowMs)
                perfRecorder.recordFirstRenderedFrame(playbackCoordinator.sessionId, playbackCoordinator.generation, nowMs)
                if (recoveryStateMachine.state != RecoveryState.NORMAL_PLAYBACK) {
                    val decision = recoveryStateMachine.recordRecoveredFrame(nowMs)
                    recoveryActionExecutor.execute(
                        eventSessionId = playbackCoordinator.sessionId,
                        eventGeneration = playbackCoordinator.generation,
                        decision = decision,
                        decoderName = playbackCoordinator.lastDecoderName,
                        nowMs = nowMs,
                    )
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                playWhenReadyState = player.playWhenReady
                if (!playing && !player.playWhenReady) {
                    saveProgressNow()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                playWhenReadyState = playWhenReady
            }

            override fun onTracksChanged(tracks: Tracks) {
                tracksSnapshot = tracks
                if (!audioPrefApplied) {
                    val audioOpts = extractTracks(tracks, C.TRACK_TYPE_AUDIO)
                    if (audioOpts.isNotEmpty()) {
                        audioPrefApplied = true
                        val candidates = audioOpts.mapIndexed { idx, opt ->
                            val fmt = opt.group.getTrackFormat(opt.trackIndex)
                            AudioTrackCandidate(
                                id = fmt.id ?: "audio_$idx",
                                language = fmt.language,
                                title = fmt.label ?: opt.label,
                                codec = fmt.sampleMimeType ?: fmt.codecs,
                                isSelected = opt.selected,
                            )
                        }
                        val preferred = audioTrackPrefs.resolvePreferredTrack(candidates, mediaKey)
                        val matchOpt = if (preferred != null) {
                            val matchIdx = candidates.indexOfFirst { it.id == preferred.id }
                            audioOpts.getOrNull(matchIdx)
                        } else if (resumePlan.valid && resumePlan.audioTrack != null) {
                            val descriptors = audioOpts.map(::buildTrackDescriptor)
                            resumePlan.audioTrack.findBestMatchIndex(descriptors)?.let { audioOpts.getOrNull(it) }
                        } else {
                            null
                        }
                        if (matchOpt != null && !matchOpt.selected) {
                            player.trackSelectionParameters = player.trackSelectionParameters
                                .buildUpon()
                                .setOverrideForType(
                                    TrackSelectionOverride(
                                        matchOpt.group.mediaTrackGroup,
                                        matchOpt.trackIndex,
                                    ),
                                )
                                .build()
                            resumeSelectedAudio.value = buildTrackDescriptor(matchOpt)
                        } else {
                            audioOpts.firstOrNull { it.selected }?.let {
                                resumeSelectedAudio.value = buildTrackDescriptor(it)
                            }
                        }
                    }
                    if (resumePlan.valid) {
                        if (!resumePlan.subtitlesEnabled) {
                            player.trackSelectionParameters = player.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                .build()
                            resumeSelectedSubtitle.value = null
                            resumeSubtitlesEnabled.value = false
                        } else {
                            val subOpts = extractTracks(tracks, C.TRACK_TYPE_TEXT)
                            if (resumePlan.subtitleTrack != null && subOpts.isNotEmpty()) {
                                val subDescriptors = subOpts.map(::buildTrackDescriptor)
                                val subMatch = resumePlan.subtitleTrack.findBestMatchIndex(subDescriptors)
                                    ?.let { subOpts.getOrNull(it) }
                                if (subMatch != null && !subMatch.selected) {
                                    player.trackSelectionParameters = player.trackSelectionParameters
                                        .buildUpon()
                                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                        .setOverrideForType(
                                            TrackSelectionOverride(
                                                subMatch.group.mediaTrackGroup,
                                                subMatch.trackIndex,
                                            ),
                                        )
                                        .build()
                                    resumeSelectedSubtitle.value = buildTrackDescriptor(subMatch)
                                    resumeSubtitlesEnabled.value = true
                                }
                            }
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                val elapsedMs = (SystemClock.elapsedRealtime() - playbackStartElapsedMs).coerceAtLeast(0L)
                val rendererFormat = (error as? ExoPlaybackException)?.rendererFormat
                val selectedVideoFormat = tracksSnapshot.groups
                    .firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
                    ?.let { group ->
                        (0 until group.length)
                            .firstOrNull { group.isTrackSelected(it) }
                            ?.let { group.getTrackFormat(it) }
                    }
                val effectiveFormat = rendererFormat ?: selectedVideoFormat
                val fallbackSignature = buildDecoderFallbackSignature(
                    mimeType = effectiveFormat?.sampleMimeType ?: request.mimeType,
                    codecs = effectiveFormat?.codecs,
                    width = effectiveFormat?.width ?: 0,
                    height = effectiveFormat?.height ?: 0,
                )
                if (
                    shouldAutoFallbackToSoftware(
                        errorCode = error.errorCode,
                        currentDecoderMode = decoderMode,
                        signature = fallbackSignature,
                        attemptedSignatures = attemptedSwFallbackSignatures,
                    )
                ) {
                    attemptedSwFallbackSignatures.add(fallbackSignature)
                    val previousMode = decoderMode
                    val fallbackPosMs = currentPosMs.coerceAtLeast(player.currentPosition.coerceAtLeast(0L))
                    val fallbackMeta = buildSanitizedPlaybackMeta(
                        tracks = tracksSnapshot,
                        fallbackMime = effectiveFormat?.sampleMimeType ?: request.mimeType,
                        error = error,
                        decoderFallbackEnabled = true,
                        decoderMode = CredentialStore.TV_DECODER_SW,
                    ) + mapOf(
                        "from_decoder_mode" to previousMode.lowercase(Locale.ROOT),
                        "codec_signature" to fallbackSignature,
                    )
                    TelemetryClient.track(
                        context = context,
                        event = "decoder_auto_fallback",
                        player = "media3",
                        durationMs = elapsedMs,
                        errorCode = error.errorCodeName,
                        meta = fallbackMeta,
                    )
                    TelemetryClient.logError(
                        context = context,
                        component = "tv_player",
                        level = "warn",
                        errorCode = "decoder_auto_fallback",
                        message = "Auto-falling back from ${previousMode.lowercase(Locale.ROOT)} to software decoder (${error.errorCodeName})",
                        throwable = error,
                        meta = fallbackMeta,
                    )
                    playbackError = null
                    errorSuppressVlc = false
                    isBuffering = true
                    seekHoldFromHidden = false
                    seekRepeatSeen = false
                    val refreshedUrl = refreshLocalStreamUrlToken(activeStreamUrl, request.chatId, request.messageId)
                    if (refreshedUrl != activeStreamUrl) {
                        activeStreamUrl = refreshedUrl
                    }
                    pendingFallbackResumePosMs = fallbackPosMs
                    currentPosMs = fallbackPosMs
                    decoderMode = CredentialStore.TV_DECODER_SW
                    hudInteractionTick++
                    return
                }
                TelemetryClient.track(
                    context = context,
                    event = "player_error",
                    player = "media3",
                    durationMs = elapsedMs,
                    errorCode = error.errorCodeName,
                    meta = buildSanitizedPlaybackMeta(
                        tracks = tracksSnapshot,
                        fallbackMime = request.mimeType,
                        error = error,
                        decoderFallbackEnabled = true,
                        decoderMode = decoderMode,
                    ),
                )
                TelemetryClient.logError(
                    context = context,
                    component = "tv_player",
                    level = "error",
                    errorCode = error.errorCodeName,
                    message = "TV player error: ${error.errorCodeName}",
                    throwable = error,
                    meta = buildSanitizedPlaybackMeta(
                        tracks = tracksSnapshot,
                        fallbackMime = request.mimeType,
                        error = error,
                        decoderFallbackEnabled = true,
                        decoderMode = decoderMode,
                    ),
                )
                showAudioDialog = false
                showSubtitleDialog = false
                showSpeed = false
                showQuality = false
                showDetailsDialog = false
                pendingDialogReturnTarget = null
                seekHoldFromHidden = false
                seekRepeatSeen = false
                sideSeekVisible = false
                sideSeekDeltaMs = 0L
                playbackError = formatPlaybackError(error)
                val httpCode = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                val isRendererErr = error is ExoPlaybackException && error.type == ExoPlaybackException.TYPE_RENDERER
                if (isRendererErr) {
                    decoderErrorCount++
                }
                errorSuppressVlc = httpCode == 429 || httpCode == 401 || httpCode == 403
                val nowMs = SystemClock.elapsedRealtime()
                errorCooldownSeconds = if (httpCode == 429) {
                    val retryAfter = (error.cause as? HttpDataSource.InvalidResponseCodeException)
                        ?.headerFields
                        ?.entries
                        ?.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                        ?.value
                        ?.firstOrNull()
                        ?.toLongOrNull()
                    val clampedWait = (retryAfter ?: 30L).coerceAtLeast(1L)
                    lastTelegramErrorKind = "flood_wait"
                    recoveryActionExecutor.recordFloodWait(clampedWait, nowMs)
                    clampedWait.toInt()
                } else {
                    lastTelegramErrorKind = when (httpCode) {
                        502, 504 -> "timeout"
                        503 -> "dc_disconnect"
                        else -> null
                    }
                    0
                }
                val errDecision = recoveryStateMachine.onSignals(
                    RecoverySignals(
                        sessionId = playbackCoordinator.sessionId,
                        generation = playbackCoordinator.generation,
                        positionMs = player.currentPosition.coerceAtLeast(0L),
                        bufferAheadMs = PlaybackCoordinator.calculateBufferAheadMs(
                            player.currentPosition,
                            player.bufferedPosition,
                            player.duration,
                        ),
                        hasStartedPlaying = playbackCoordinator.hasStartedPlaying,
                        isBuffering = false,
                        isLoading = player.isLoading,
                        isSeeking = playbackCoordinator.isSeeking,
                        isResuming = playbackCoordinator.isResuming,
                        playWhenReady = player.playWhenReady,
                        isEnded = player.playbackState == Player.STATE_ENDED,
                        networkCondition = lastNetworkCondition,
                        telegramErrorKind = lastTelegramErrorKind,
                        decoderErrorCount = decoderErrorCount,
                        audioUnderrunCount = playbackCoordinator.audioUnderrunCount,
                        decoderName = playbackCoordinator.lastDecoderName,
                        nowMs = nowMs,
                    ),
                )
                recoveryActionExecutor.execute(
                    eventSessionId = playbackCoordinator.sessionId,
                    eventGeneration = playbackCoordinator.generation,
                    decision = errDecision,
                    decoderName = playbackCoordinator.lastDecoderName,
                    nowMs = nowMs,
                )
                hudVisible = true
            }
        }
        val analyticsListener = object : AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                playbackCoordinator.recordDroppedFrames(droppedFrames)
                perfRecorder.recordDroppedFrames(playbackCoordinator.sessionId, playbackCoordinator.generation, droppedFrames)
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                playbackCoordinator.recordDecoderInitialized(decoderName)
                playbackCapabilities = playbackCapabilities.withActiveVideoDecoder(decoderName)
                perfRecorder.recordDecoderInitialized(
                    playbackCoordinator.sessionId,
                    playbackCoordinator.generation,
                    initializationDurationMs,
                    SystemClock.elapsedRealtime(),
                )
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                playbackCapabilities = playbackCapabilities.withActiveAudioDecoder(decoderName)
            }

            override fun onAudioUnderrun(
                eventTime: AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                playbackCoordinator.recordAudioUnderrun()
                perfRecorder.recordAudioUnderrun(playbackCoordinator.sessionId, playbackCoordinator.generation)
            }
        }
        player.addListener(listener)
        player.addAnalyticsListener(analyticsListener)
        onDispose {
            flushDebouncedSeek()
            saveProgressNow()
            player.removeAnalyticsListener(analyticsListener)
            player.removeListener(listener)
            mediaSession?.release()
            player.release()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                flushDebouncedSeek()
                player.pause()
                saveProgressNow()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(player) {
        while (true) {
            if (!isScrubbing && !seekAccumulator.hasPending()) {
                val pos = player.currentPosition.coerceAtLeast(0L)
                currentPosMs = pos
                if (player.isPlaying) {
                    lastRenderedPosRef.set(pos)
                    persistResumeSnapshot(pos, force = false)
                }
            }
            bufferedPosMs = player.bufferedPosition.coerceAtLeast(0L)
            val d = player.duration
            if (d > 0L && d != C.TIME_UNSET) totalDurationMs = d
            delay(350L)
        }
    }

    // Periodically report PlaybackBufferSnapshot to Rust policy bridge (coalesced;
    // halted when paused; off main thread; never recreates ExoPlayer).
    LaunchedEffect(player, playbackCoordinator, pendingRecoveryPolicyTrigger) {
        var lastAppliedSeq = 0L
        var lastAppliedGen = 0L
        while (true) {
            delay(PlaybackCoordinator.DEFAULT_SAMPLE_INTERVAL_MS)
            val nowMs = SystemClock.elapsedRealtime()
            val paused = !player.playWhenReady
            val forceSend = pendingRecoveryPolicyTrigger > 0
            if (!forceSend && !playbackCoordinator.shouldSendSnapshot(nowMs = nowMs, isPaused = paused)) {
                continue
            }
            val api = RustCoreBridge.apiClientOrNull() ?: continue
            val baseSnapshot = playbackCoordinator.buildSnapshot(
                positionMs = player.currentPosition,
                bufferedPositionMs = player.bufferedPosition,
                durationMs = player.duration,
                playbackSpeed = player.playbackParameters.speed.toDouble(),
                playWhenReady = player.playWhenReady,
                isPlaying = player.isPlaying,
                isLoading = player.isLoading,
                isBuffering = player.playbackState == Player.STATE_BUFFERING,
                nowMs = nowMs,
            )
            val snapshot = if (pendingRecoveryForceP0) {
                baseSnapshot.copy(playbackState = com.tgpowersuite.app.tv.player.PlaybackPolicyMode.LOW_BUFFER)
            } else {
                baseSnapshot
            }
            val recDecision = recoveryStateMachine.onSignals(
                RecoverySignals(
                    sessionId = playbackCoordinator.sessionId,
                    generation = playbackCoordinator.generation,
                    positionMs = snapshot.playbackPositionMs,
                    bufferAheadMs = snapshot.bufferAheadMs,
                    hasStartedPlaying = playbackCoordinator.hasStartedPlaying,
                    isBuffering = snapshot.isBuffering,
                    isLoading = snapshot.isLoading,
                    isSeeking = playbackCoordinator.isSeeking,
                    isResuming = playbackCoordinator.isResuming,
                    playWhenReady = player.playWhenReady,
                    isEnded = player.playbackState == Player.STATE_ENDED,
                    networkCondition = lastNetworkCondition,
                    telegramErrorKind = lastTelegramErrorKind,
                    decoderErrorCount = decoderErrorCount,
                    audioUnderrunCount = playbackCoordinator.audioUnderrunCount,
                    decoderName = playbackCoordinator.lastDecoderName,
                    nowMs = nowMs,
                ),
            )
            recoveryActionExecutor.execute(
                eventSessionId = playbackCoordinator.sessionId,
                eventGeneration = playbackCoordinator.generation,
                decision = recDecision,
                decoderName = playbackCoordinator.lastDecoderName,
                nowMs = nowMs,
            )
            val response = withContext(Dispatchers.IO) {
                runCatching { api.postPlaybackPolicy(snapshot) }.getOrNull()
            } ?: continue
            lastNetworkCondition = response.networkCondition
            val validated = AdaptivePolicySnapshot.validate(
                response = response,
                expectedSessionId = playbackCoordinator.sessionId,
                currentGeneration = lastAppliedGen,
                currentSequence = lastAppliedSeq,
                nowMs = SystemClock.elapsedRealtime(),
            ) ?: continue
            lastAppliedGen = validated.generation
            lastAppliedSeq = validated.sequenceNumber
            adaptiveLoadControl.updatePolicy(validated)
        }
    }

    // Periodically persist Continue Watching every 10s (read ExoPlayer on Main, write DB on IO)
    LaunchedEffect(player) {
        while (true) {
            delay(10_000L)
            val (pos, dur) = snapshotPosAndDur()
            persistProgress(pos, dur)
        }
    }

    // Auto-hide HUD after 3s whenever playWhenReady is true (ignore transient buffering/recovery flashes)
    LaunchedEffect(
        hudVisible,
        playWhenReadyState,
        playbackError,
        showAudioDialog,
        showSubtitleDialog,
        showSpeed,
        showQuality,
        showDetailsDialog,
        hudInteractionTick,
        isScrubbing,
        seekFlushTick,
    ) {
        if (
            TvPlayerOverlayState.shouldAutoHideHud(
                hudVisible = hudVisible,
                isPlaying = isPlaying,
                playWhenReady = playWhenReadyState,
                isBuffering = isBuffering,
                hasPendingSeek = seekAccumulator.hasPending(),
                isScrubbing = isScrubbing,
                anyDialogOpen = showAudioDialog || showSubtitleDialog || showSpeed || showQuality || showDetailsDialog,
                hasError = playbackError != null,
                recoveryState = recoveryStateMachine.state,
            )
        ) {
            delay(3_000L)
            hudVisible = false
        }
    }

    val anyDialogOpen = showAudioDialog || showSubtitleDialog || showSpeed || showQuality || showDetailsDialog
    val hasError = playbackError != null
    val hudInteractive = hudVisible && !hasError

    // Focus error overlay Retry button when playback fails
    LaunchedEffect(hasError) {
        if (hasError) {
            requestFocusWithRetry(retryFocus, attempts = 15, delayMs = 20L)
        }
    }

    // Redirect focus if the Quality or Next Episode button disappears while targeted
    LaunchedEffect(hasQualityButton) {
        if (!hasQualityButton) {
            val wasQualityTarget = lastFocusedHudTarget === qualityFocus || pendingDialogReturnTarget === qualityFocus
            if (lastFocusedHudTarget === qualityFocus) {
                lastFocusedHudTarget = audioFocus
            }
            if (pendingDialogReturnTarget === qualityFocus) {
                pendingDialogReturnTarget = audioFocus
            }
            if (wasQualityTarget && hudInteractive && !anyDialogOpen) {
                requestFocusWithRetry(audioFocus, attempts = 15, delayMs = 20L)
            }
        }
    }

    LaunchedEffect(hasNextEpisode) {
        if (!hasNextEpisode) {
            val wasNextTarget = lastFocusedHudTarget === nextEpFocus || pendingDialogReturnTarget === nextEpFocus
            if (lastFocusedHudTarget === nextEpFocus) {
                lastFocusedHudTarget = backFocus
            }
            if (pendingDialogReturnTarget === nextEpFocus) {
                pendingDialogReturnTarget = backFocus
            }
            if (wasNextTarget && hudInteractive && !anyDialogOpen) {
                requestFocusWithRetry(backFocus, attempts = 15, delayMs = 20L)
            }
        }
    }

    // Track state transitions so unrelated recompositions or healthy STATE_READY do not steal focus
    var didInitialHudFocus by remember { mutableStateOf(false) }
    var prevHudVisible by remember { mutableStateOf(hudVisible) }
    var prevHadError by remember { mutableStateOf(hasError) }
    var prevAnyDialogOpen by remember { mutableStateOf(anyDialogOpen) }

    // Transfer D-pad focus reliably when HUD visibility, error overlay, or track picker dialogs change
    LaunchedEffect(hudVisible, hasError, anyDialogOpen) {
        val hudChanged = hudVisible != prevHudVisible
        val errorCleared = prevHadError && !hasError
        val dialogClosed = prevAnyDialogOpen && !anyDialogOpen
        prevHudVisible = hudVisible
        prevHadError = hasError
        prevAnyDialogOpen = anyDialogOpen

        if (!hasError && !anyDialogOpen) {
            if (didInitialHudFocus && !hudChanged && !errorCleared && !dialogClosed) {
                return@LaunchedEffect
            }
            didInitialHudFocus = true
            val rawTarget = if (hudVisible) {
                pendingDialogReturnTarget ?: lastFocusedHudTarget
            } else {
                rootFocus
            }
            val target = if (hudVisible) resolveHudTarget(rawTarget) else rawTarget
            val focused = requestFocusWithRetry(
                target,
                attempts = if (hudVisible) 15 else 6,
                delayMs = if (hudVisible) 20L else 16L,
            )
            if (hudVisible) {
                if (!focused && target !== playPauseFocus) {
                    val fallbackFocused = requestFocusWithRetry(playPauseFocus, attempts = 6, delayMs = 20L)
                    if (fallbackFocused) {
                        lastFocusedHudTarget = playPauseFocus
                    }
                }
                pendingDialogReturnTarget = null
            }
        }
    }

    BackHandler {
        hudInteractionTick++
        seekHoldFromHidden = false
        seekRepeatSeen = false
        when (
            TvPlayerOverlayState.resolveBackAction(
                hasError = hasError,
                anyDialogOpen = anyDialogOpen,
                isScrubbing = isScrubbing,
                hudVisible = hudVisible,
            )
        ) {
            PlayerBackAction.DISMISS_DIALOG -> {
                showAudioDialog = false
                showSubtitleDialog = false
                showSpeed = false
                showQuality = false
                showDetailsDialog = false
            }
            PlayerBackAction.CANCEL_SCRUB -> {
                isScrubbing = false
                scrubTargetMs = currentPosMs
            }
            PlayerBackAction.HIDE_HUD -> {
                hudVisible = false
            }
            PlayerBackAction.EXIT_PLAYER -> {
                flushDebouncedSeek()
                saveProgressNow()
                onClose()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusProperties {
                exit = { FocusRequester.Cancel }
            }
            .focusGroup()
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyUp) {
                    when (ev.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT,
                        KeyEvent.KEYCODE_DPAD_RIGHT,
                        KeyEvent.KEYCODE_MEDIA_REWIND,
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            seekHoldFromHidden = false
                            if (seekRepeatSeen) {
                                seekRepeatSeen = false
                                flushDebouncedSeek()
                            }
                        }
                    }
                    return@onPreviewKeyEvent false
                }
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                hudInteractionTick++
                when (ev.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (!hudVisible && !hasError) {
                            sideSeekVisible = false
                            sideSeekDeltaMs = 0L
                            hudVisible = true
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        val isHeldFromHidden = seekHoldFromHidden && ev.nativeKeyEvent.repeatCount > 0
                        if (seekHoldFromHidden && ev.nativeKeyEvent.repeatCount == 0 && hudVisible) {
                            seekHoldFromHidden = false
                        }
                        if ((!hudVisible || isHeldFromHidden) && !hasError) {
                            if (!hudVisible && ev.nativeKeyEvent.repeatCount == 0) seekHoldFromHidden = true
                            if (ev.nativeKeyEvent.repeatCount > 0) seekRepeatSeen = true
                            val step = if (ev.nativeKeyEvent.repeatCount > 0) -30_000L else -10_000L
                            queueDebouncedSeek(step)
                            triggerSideSeekPill(step)
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val isHeldFromHidden = seekHoldFromHidden && ev.nativeKeyEvent.repeatCount > 0
                        if (seekHoldFromHidden && ev.nativeKeyEvent.repeatCount == 0 && hudVisible) {
                            seekHoldFromHidden = false
                        }
                        if ((!hudVisible || isHeldFromHidden) && !hasError) {
                            if (!hudVisible && ev.nativeKeyEvent.repeatCount == 0) seekHoldFromHidden = true
                            if (ev.nativeKeyEvent.repeatCount > 0) seekRepeatSeen = true
                            val step = if (ev.nativeKeyEvent.repeatCount > 0) 30_000L else 10_000L
                            queueDebouncedSeek(step)
                            triggerSideSeekPill(step)
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        if (hasError) return@onPreviewKeyEvent true
                        if (ev.nativeKeyEvent.repeatCount > 0) seekRepeatSeen = true
                        val step = if (ev.nativeKeyEvent.repeatCount > 0) -30_000L else -10_000L
                        queueDebouncedSeek(step)
                        if (!hudVisible) {
                            triggerSideSeekPill(step)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (hasError) return@onPreviewKeyEvent true
                        if (ev.nativeKeyEvent.repeatCount > 0) seekRepeatSeen = true
                        val step = if (ev.nativeKeyEvent.repeatCount > 0) 30_000L else 10_000L
                        queueDebouncedSeek(step)
                        if (!hudVisible) {
                            triggerSideSeekPill(step)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> {
                        if (hasError) return@onPreviewKeyEvent true
                        flushDebouncedSeek(); player.play(); true
                    }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                        if (hasError) return@onPreviewKeyEvent true
                        flushDebouncedSeek(); player.pause(); sideSeekVisible = false; sideSeekDeltaMs = 0L; hudVisible = true; true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                        if (hasError) return@onPreviewKeyEvent true
                        if (ev.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent true
                        togglePlayPause()
                        sideSeekVisible = false
                        sideSeekDeltaMs = 0L
                        hudVisible = true
                        true
                    }
                    KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                        if (!hasError) {
                            val next = !hudVisible
                            if (next) {
                                sideSeekVisible = false
                                sideSeekDeltaMs = 0L
                            }
                            hudVisible = next
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (!hudVisible && !hasError) {
                            if (ev.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent true
                            togglePlayPause()
                            sideSeekVisible = false
                            sideSeekDeltaMs = 0L
                            hudVisible = true
                            true
                        } else false
                    }
                    else -> false
                }
            }
            .pointerInput(hudVisible, hasError) {
                detectTapGestures(
                    onTap = {
                        if (!hasError) {
                            hudInteractionTick++
                            hudVisible = !hudVisible
                        }
                    },
                )
            },
    ) {
        Box(
            modifier = Modifier
                .size(1.dp)
                .focusRequester(rootFocus)
                .focusProperties {
                    canFocus = !hudInteractive && !hasError && !anyDialogOpen
                }
                .focusable(),
        )
        val appliedSubtitleStyleRef = remember { arrayOfNulls<SubtitleStylePrefs>(1) }
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    keepScreenOn = true
                    useController = false
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    this.player = player
                    applySubtitleStyle(this, subtitleStyle)
                    appliedSubtitleStyleRef[0] = subtitleStyle
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
            },
            update = { view ->
                if (view.player !== player) {
                    view.player = player
                }
                if (appliedSubtitleStyleRef[0] != subtitleStyle) {
                    applySubtitleStyle(view, subtitleStyle)
                    appliedSubtitleStyleRef[0] = subtitleStyle
                }
            },
            onRelease = { view ->
                view.player = null
                appliedSubtitleStyleRef[0] = null
            },
            modifier = Modifier.fillMaxSize(),
        )

        val statusBadge = TvPlayerOverlayState.resolveStatusBadge(
            hasError = playbackError != null,
            isEnded = player.playbackState == Player.STATE_ENDED,
            isSeeking = playbackCoordinator.isSeeking || seekAccumulator.hasPending(),
            recoveryState = recoveryStateMachine.state,
            hasStartedPlaying = playbackCoordinator.hasStartedPlaying,
            isBuffering = isBuffering,
            playWhenReady = playWhenReadyState,
            isPlaying = isPlaying,
        )
        var showStallSpinner by remember { mutableStateOf(false) }
        val hasPendingSeek = seekAccumulator.hasPending()
        LaunchedEffect(isBuffering, isPlaying, playbackCoordinator.hasStartedPlaying, playbackError, hasPendingSeek, statusBadge) {
            when {
                playbackError != null || (playbackCoordinator.hasStartedPlaying && isPlaying && !isBuffering && !hasPendingSeek) -> {
                    showStallSpinner = false
                }
                !playbackCoordinator.hasStartedPlaying && isBuffering -> {
                    showStallSpinner = true
                }
                (isBuffering || statusBadge == PlayerStatusBadge.SEEKING || statusBadge == PlayerStatusBadge.RECOVERING) && !isPlaying -> {
                    delay(1_000L)
                    showStallSpinner = true
                }
                else -> {
                    showStallSpinner = false
                }
            }
        }
        if (showStallSpinner && playbackError == null) {
            CircularProgressIndicator(
                color = playerPalette.accentBright,
                strokeWidth = 3.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(38.dp),
            )
        }

        if (playbackError != null) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(32.dp)
                    .widthIn(max = 520.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.Black.copy(alpha = 0.88f))
                    .border(1.dp, p.danger.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 24.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = playbackError!!,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                )
                Row(
                    modifier = Modifier.focusGroup(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TvPrimaryButton(
                        label = if (errorCooldownSeconds > 0) "Wait ${errorCooldownSeconds}s..." else "Retry",
                        onClick = { retryPlayback() },
                        enabled = errorCooldownSeconds <= 0,
                        modifier = Modifier
                            .focusRequester(retryFocus)
                            .focusProperties {
                                up = retryFocus
                                down = retryFocus
                                left = retryFocus
                                right = if (errorSuppressVlc) retryFocus else errorVlcFocus
                            },
                    )
                    if (!errorSuppressVlc) {
                        TvSecondaryButton(
                            label = "Open in VLC",
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            onClick = {
                                saveProgressNow()
                                val posMs = player.currentPosition.coerceAtLeast(0L)
                                player.pause()
                                onOpenExternalVlc(posMs)
                            },
                            modifier = Modifier
                                .focusRequester(errorVlcFocus)
                                .focusProperties {
                                    up = errorVlcFocus
                                    down = errorVlcFocus
                                    left = retryFocus
                                    right = errorVlcFocus
                                },
                            compact = true,
                        )
                    }
                }
            }
        }

        CompositionLocalProvider(LocalTPotPalette provides playerPalette) {
            // Transient side seek pill shown when seeking while HUD is hidden
            AnimatedVisibility(
                visible = sideSeekVisible && !hudInteractive && !hasError && sideSeekDeltaMs < 0L,
                enter = fadeIn(animationSpec = tween(100)),
                exit = fadeOut(animationSpec = tween(180)),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 48.dp),
            ) {
                val seconds = kotlin.math.abs(sideSeekDeltaMs / 1000L)
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .border(1.dp, playerPalette.accentBright.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FastRewind,
                        contentDescription = null,
                        tint = playerPalette.accentBright,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = "-${seconds}s",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            AnimatedVisibility(
                visible = sideSeekVisible && !hudInteractive && !hasError && sideSeekDeltaMs > 0L,
                enter = fadeIn(animationSpec = tween(100)),
                exit = fadeOut(animationSpec = tween(180)),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 48.dp),
            ) {
                val seconds = kotlin.math.abs(sideSeekDeltaMs / 1000L)
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .border(1.dp, playerPalette.accentBright.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "+${seconds}s",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                    Icon(
                        imageVector = Icons.Rounded.FastForward,
                        contentDescription = null,
                        tint = playerPalette.accentBright,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            AnimatedVisibility(
                visible = hudInteractive,
                enter = fadeIn(animationSpec = tween(150)),
                exit = fadeOut(animationSpec = tween(120)),
                modifier = Modifier.fillMaxSize(),
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusProperties { canFocus = hudInteractive }
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.78f),
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.88f),
                            ),
                        ),
                    )
                    .padding(28.dp),
            ) {
                // Top Bar (clean: Back + title on left, optional Next Episode on right)
                Row(
                    modifier = Modifier.fillMaxWidth().align(Alignment.TopStart),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    TvSecondaryButton(
                        label = "Back",
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        onClick = {
                            hudInteractionTick++
                            flushDebouncedSeek()
                            saveProgressNow()
                            onClose()
                        },
                        modifier = Modifier
                            .focusRequester(backFocus)
                            .onFocusChanged {
                                if (it.isFocused) {
                                    lastFocusedHudTarget = backFocus
                                    hudInteractionTick++
                                }
                            }
                            .focusProperties {
                                canFocus = hudInteractive
                                up = backFocus
                                left = backFocus
                                right = if (hasNextEpisode) nextEpFocus else backFocus
                                down = seekbarFocus
                            },
                        compact = true,
                    )
                    Text(
                        text = request.title,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (nextEpisodeLabel != null && onPlayNextEpisode != null) {
                        TvSecondaryButton(
                            label = nextEpisodeLabel,
                            icon = Icons.Rounded.SkipNext,
                            onClick = {
                                hudInteractionTick++
                                flushDebouncedSeek()
                                saveProgressNow()
                                onPlayNextEpisode()
                            },
                            modifier = Modifier
                                .focusRequester(nextEpFocus)
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedHudTarget = nextEpFocus
                                        hudInteractionTick++
                                    }
                                }
                                .focusProperties {
                                    canFocus = hudInteractive
                                    up = nextEpFocus
                                    left = backFocus
                                    right = nextEpFocus
                                    down = seekbarFocus
                                },
                            compact = true,
                        )
                    }
                }

                // Bottom YouTube-style Timeline Scrub Bar & Controls
                Column(
                    modifier = Modifier.fillMaxWidth().align(Alignment.BottomStart),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val rawDurationMs = effectiveDurationMs()
                    val safeDurationMs = rawDurationMs.coerceAtLeast(1L)
                    val displayPosMs = if (isScrubbing) scrubTargetMs else currentPosMs
                    YouTubeTimelineSeekBar(
                        currentPosMs = displayPosMs,
                        bufferedPosMs = bufferedPosMs,
                        durationMs = rawDurationMs,
                        isScrubbing = isScrubbing,
                        baselinePosMs = currentPosMs,
                        accentColor = playerPalette.accentBright,
                        focusRequester = seekbarFocus,
                        upFocus = backFocus,
                        downFocus = playPauseFocus,
                        canFocus = hudInteractive,
                        onTogglePlayPause = {
                            togglePlayPause()
                        },
                        onScrubStart = { targetMs ->
                            hudInteractionTick++
                            isScrubbing = true
                            scrubTargetMs = targetMs
                        },
                        onScrubMove = { targetMs ->
                            hudInteractionTick++
                            isScrubbing = true
                            scrubTargetMs = targetMs
                        },
                        onScrubCommit = { targetMs ->
                            hudInteractionTick++
                            isScrubbing = false
                            seekToSafe(targetMs)
                        },
                        onScrubCancel = {
                            hudInteractionTick++
                            isScrubbing = false
                            scrubTargetMs = currentPosMs
                        },
                        onFocusChanged = {
                            lastFocusedHudTarget = seekbarFocus
                            hudInteractionTick++
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${formatPlayerMs(displayPosMs)} / ${formatPlayerMs(safeDurationMs)}",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (isScrubbing) {
                            Text(
                                text = "Press OK to jump · Left/Right to scrub",
                                color = playerPalette.accentBright,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvPrimaryButton(
                            label = if (playWhenReadyState) "Pause" else "Play",
                            icon = if (playWhenReadyState) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            onClick = {
                                togglePlayPause()
                            },
                            modifier = Modifier
                                .focusRequester(playPauseFocus)
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedHudTarget = playPauseFocus
                                        hudInteractionTick++
                                    }
                                }
                                .focusProperties {
                                    canFocus = hudInteractive
                                    up = seekbarFocus
                                    down = playPauseFocus
                                    left = playPauseFocus
                                    right = if (hasQualityButton) qualityFocus else audioFocus
                                },
                        )
                        Spacer(Modifier.weight(1f))
                        if (hasQualityButton) {
                            TvSecondaryButton(
                                label = "Quality",
                                onClick = {
                                    hudInteractionTick++
                                    pendingDialogReturnTarget = qualityFocus
                                    showQuality = true
                                },
                                modifier = Modifier
                                    .focusRequester(qualityFocus)
                                    .onFocusChanged {
                                        if (it.isFocused) {
                                            lastFocusedHudTarget = qualityFocus
                                            hudInteractionTick++
                                        }
                                    }
                                    .focusProperties {
                                        canFocus = hudInteractive
                                        up = seekbarFocus
                                        down = qualityFocus
                                        left = playPauseFocus
                                        right = audioFocus
                                    },
                                compact = true,
                            )
                        }
                        TvSecondaryButton(
                            label = "Audio",
                            icon = Icons.Rounded.Audiotrack,
                            onClick = {
                                hudInteractionTick++
                                pendingDialogReturnTarget = audioFocus
                                showAudioDialog = true
                            },
                            modifier = Modifier
                                .focusRequester(audioFocus)
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedHudTarget = audioFocus
                                        hudInteractionTick++
                                    }
                                }
                                .focusProperties {
                                    canFocus = hudInteractive
                                    up = seekbarFocus
                                    down = audioFocus
                                    left = if (hasQualityButton) qualityFocus else playPauseFocus
                                    right = subtitlesFocus
                                },
                            compact = true,
                        )
                        TvSecondaryButton(
                            label = "Subtitles",
                            icon = Icons.Rounded.Subtitles,
                            onClick = {
                                hudInteractionTick++
                                pendingDialogReturnTarget = subtitlesFocus
                                showSubtitleDialog = true
                            },
                            modifier = Modifier
                                .focusRequester(subtitlesFocus)
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedHudTarget = subtitlesFocus
                                        hudInteractionTick++
                                    }
                                }
                                .focusProperties {
                                    canFocus = hudInteractive
                                    up = seekbarFocus
                                    down = subtitlesFocus
                                    left = audioFocus
                                    right = speedFocus
                                },
                            compact = true,
                        )
                        TvSecondaryButton(
                            label = "${playbackSpeed}x",
                            icon = Icons.Rounded.Speed,
                            onClick = {
                                hudInteractionTick++
                                pendingDialogReturnTarget = speedFocus
                                showSpeed = true
                            },
                            modifier = Modifier
                                .focusRequester(speedFocus)
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedHudTarget = speedFocus
                                        hudInteractionTick++
                                    }
                                }
                                .focusProperties {
                                    canFocus = hudInteractive
                                    up = seekbarFocus
                                    down = speedFocus
                                    left = subtitlesFocus
                                    right = moreFocus
                                },
                            compact = true,
                        )
                        TvSecondaryButton(
                            label = "",
                            icon = Icons.Rounded.MoreHoriz,
                            onClick = {
                                hudInteractionTick++
                                pendingDialogReturnTarget = moreFocus
                                showDetailsDialog = true
                            },
                            modifier = Modifier
                                .focusRequester(moreFocus)
                                .onFocusChanged {
                                    if (it.isFocused) {
                                        lastFocusedHudTarget = moreFocus
                                        hudInteractionTick++
                                    }
                                }
                                .focusProperties {
                                    canFocus = hudInteractive
                                    up = seekbarFocus
                                    down = moreFocus
                                    left = speedFocus
                                    right = moreFocus
                                },
                            compact = true,
                        )
                    }
                }
            }
        }

        if (showSpeed) TvSidePanel("Playback speed", { hudInteractionTick++; showSpeed = false }) { first ->
            listOf(1f, 1.25f, 1.5f, 2f).forEachIndexed { i, speed ->
                TvActionButton("${speed}×", {
                    player.playbackParameters = PlaybackParameters(speed)
                    playbackSpeed = speed
                    persistResumeSnapshot(currentPosMs, force = true)
                    hudInteractionTick++
                    showSpeed = false
                }, if (i == 0) first else Modifier.fillMaxWidth(), primary = playbackSpeed == speed)
            }
        }
        if (showQuality) TrackPickerDialog(
            title = "Video quality", options = videoTracks,
            onSelect = { opt ->
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(opt.group.mediaTrackGroup, opt.trackIndex)).build()
                hudInteractionTick++
                showQuality = false
            },
            onDisable = {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
                hudInteractionTick++
                showQuality = false
            }, onDismiss = { hudInteractionTick++; showQuality = false }, resetLabel = "Automatic"
        )
        if (showAudioDialog) {
            TrackPickerDialog(
                title = "Audio Track",
                options = audioTracks,
                onSelect = { opt ->
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(opt.group.mediaTrackGroup, opt.trackIndex))
                        .build()
                    val fmt = opt.group.getTrackFormat(opt.trackIndex)
                    audioTrackPrefs.saveSelection(
                        mediaKey = mediaKey,
                        trackId = fmt.id,
                        language = fmt.language,
                        title = fmt.label ?: opt.label,
                        codec = fmt.sampleMimeType ?: fmt.codecs,
                        updateGlobal = true,
                    )
                    formatLangPrefName(fmt.language)?.let { prefName ->
                        tvPrefs.edit().putString("audio_lang", prefName).apply()
                    }
                    resumeSelectedAudio.value = buildTrackDescriptor(opt)
                    persistResumeSnapshot(currentPosMs, force = true)
                    hudInteractionTick++
                    showAudioDialog = false
                },
                onDisable = null,
                onDismiss = { hudInteractionTick++; showAudioDialog = false },
            )
        }

        if (showSubtitleDialog) {
            SubtitlePickerDialog(
                options = subtitleTracks,
                style = subtitleStyle,
                onStyleChange = { updated ->
                    subtitleStyle = updated
                    updated.saveTo(tvPrefs)
                    credentialStore.tvSubtitleSizeSp = updated.sizeSp
                },
                onSelect = { opt ->
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(opt.group.mediaTrackGroup, opt.trackIndex))
                        .build()
                    val fmt = opt.group.getTrackFormat(opt.trackIndex)
                    val prefName = formatLangPrefName(fmt.language) ?: opt.label
                    tvPrefs.edit()
                        .putBoolean("subtitle_enabled", true)
                        .putString("subtitle_lang", prefName)
                        .apply()
                    resumeSelectedSubtitle.value = buildTrackDescriptor(opt)
                    resumeSubtitlesEnabled.value = true
                    persistResumeSnapshot(currentPosMs, force = true)
                    hudInteractionTick++
                    showSubtitleDialog = false
                },
                onDisable = {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    tvPrefs.edit()
                        .putBoolean("subtitle_enabled", false)
                        .putString("subtitle_lang", "Off")
                        .apply()
                    resumeSelectedSubtitle.value = null
                    resumeSubtitlesEnabled.value = false
                    persistResumeSnapshot(currentPosMs, force = true)
                    hudInteractionTick++
                    showSubtitleDialog = false
                },
                onDismiss = { hudInteractionTick++; showSubtitleDialog = false },
            )
        }
        if (showDetailsDialog) {
            TvSidePanel("Details", { hudInteractionTick++; showDetailsDialog = false }) { first ->
                DetailRow("Title", request.title)
                if (request.fileSize > 0L) {
                    DetailRow("File size", formatFileSizeBytes(request.fileSize))
                }
                if (!request.mimeType.isNullOrBlank()) {
                    DetailRow("Container", request.mimeType)
                }
                if (diagnosticsSummary.isNotBlank()) {
                    DetailRow("Summary", diagnosticsSummary)
                }
                if (activeVideoBadges.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        activeVideoBadges.forEach { badge ->
                            TrackQualityBadge(badge)
                        }
                    }
                }
                val selectedVideoFmt = videoTracks.firstOrNull { it.selected }?.let { opt ->
                    opt.group.getTrackFormat(opt.trackIndex)
                }
                if (selectedVideoFmt != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(playerPalette.borderSubtle.copy(alpha = 0.5f)),
                    )
                    Text(
                        text = "Video",
                        color = playerPalette.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val vCodec = selectedVideoFmt.codecs?.takeIf { it.isNotBlank() }
                        ?: selectedVideoFmt.sampleMimeType
                        ?: "Unknown"
                    DetailRow("Codec", vCodec)
                    if (selectedVideoFmt.width > 0 && selectedVideoFmt.height > 0) {
                        val fpsText = if (selectedVideoFmt.frameRate > 0f) {
                            String.format(Locale.US, " · %.2f fps", selectedVideoFmt.frameRate)
                        } else {
                            ""
                        }
                        DetailRow("Resolution", "${selectedVideoFmt.width}×${selectedVideoFmt.height}$fpsText")
                    }
                    playbackCapabilities.activeSelection.videoDecoderName?.let { dec ->
                        DetailRow("Decoder", dec)
                    }
                }
                val selectedAudioFmt = audioTracks.firstOrNull { it.selected }?.let { opt ->
                    opt.group.getTrackFormat(opt.trackIndex)
                }
                if (selectedAudioFmt != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(playerPalette.borderSubtle.copy(alpha = 0.5f)),
                    )
                    Text(
                        text = "Audio",
                        color = playerPalette.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val aCodec = selectedAudioFmt.codecs?.takeIf { it.isNotBlank() }
                        ?: selectedAudioFmt.sampleMimeType
                        ?: "Unknown"
                    DetailRow("Codec", aCodec)
                    if (selectedAudioFmt.channelCount > 0) {
                        DetailRow("Channels", "${selectedAudioFmt.channelCount}ch")
                    }
                    if (selectedAudioFmt.sampleRate > 0) {
                        DetailRow("Sample rate", "${selectedAudioFmt.sampleRate} Hz")
                    }
                    playbackCapabilities.activeSelection.audioDecoderName?.let { dec ->
                        DetailRow("Decoder", dec)
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(playerPalette.borderSubtle.copy(alpha = 0.5f)),
                )
                TvActionButton(
                    label = "Open in VLC",
                    onClick = {
                        hudInteractionTick++
                        showDetailsDialog = false
                        saveProgressNow()
                        val posMs = player.currentPosition.coerceAtLeast(0L)
                        player.pause()
                        onOpenExternalVlc(posMs)
                    },
                    modifier = first,
                )
            }
        }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    val p = LocalTPotPalette.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            color = p.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = value,
            color = p.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatFileSizeBytes(bytes: Long): String {
    if (bytes <= 0L) return "Unknown"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
        else -> "$bytes B"
    }
}

private fun resolvePrefLangCodes(pref: String?): List<String> {
    if (pref.isNullOrBlank()) return emptyList()
    val lower = pref.lowercase(Locale.ROOT)
    val codes = mutableListOf<String>()
    if ("tamil" in lower || lower == "ta" || lower == "tam") codes += listOf("ta", "tam")
    if ("english" in lower || lower == "en" || lower == "eng") codes += listOf("en", "eng")
    if ("hindi" in lower || lower == "hi" || lower == "hin") codes += listOf("hi", "hin")
    if ("telugu" in lower || lower == "te" || lower == "tel") codes += listOf("te", "tel")
    if ("malayalam" in lower || lower == "ml" || lower == "mal") codes += listOf("ml", "mal")
    if ("kannada" in lower || lower == "kn" || lower == "kan") codes += listOf("kn", "kan")
    if (codes.isEmpty() && lower != "off" && !lower.contains("default") && !lower.contains("any")) {
        codes += lower.take(3)
    }
    return codes.distinct()
}

private fun formatLangPrefName(rawLang: String?): String? {
    val clean = rawLang?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (clean.isBlank() || clean == "und" || clean.none { it.isLetterOrDigit() }) return null
    val display = Locale.forLanguageTag(clean).getDisplayLanguage(Locale.ENGLISH)
    return display.takeIf { it.isNotBlank() && !it.equals(clean, ignoreCase = true) }
        ?: clean.uppercase(Locale.US)
}

private val DTS_LABEL_REGEX = Regex("""\bdts\b""")
private val HDR_LABEL_REGEX = Regex("""\bhdr\b""")

private fun extractAudioBadges(fmt: androidx.media3.common.Format): List<TrackBadge> {
    val mime = fmt.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
    val codecs = fmt.codecs?.lowercase(Locale.ROOT).orEmpty()
    val labelLower = fmt.label?.lowercase(Locale.ROOT).orEmpty()

    val isAtmos = mime == "audio/eac3-joc" ||
        "joc" in codecs ||
        "ec+3" in codecs ||
        "atmos" in labelLower

    val codecBadge = when {
        mime == "audio/true-hd" ||
            mime == "audio/mlp" ||
            "truehd" in codecs ||
            "mlpa" in codecs ||
            "truehd" in labelLower ||
            "true-hd" in labelLower -> TrackBadge("TrueHD", TrackBadgeTone.LOSSLESS)

        mime == "audio/vnd.dts.hd;profile=lbr" ||
            "dtse" in codecs -> TrackBadge("DTS", TrackBadgeTone.CODEC)

        mime == "audio/vnd.dts.hd" ||
            "dts-hd" in labelLower ||
            "dtshd" in labelLower ||
            "dts-ma" in labelLower ||
            "dtsh" in codecs ||
            "dtsl" in codecs -> TrackBadge("DTS-HD", TrackBadgeTone.LOSSLESS)

        mime == "audio/vnd.dts" ||
            "dtsc" in codecs ||
            DTS_LABEL_REGEX.containsMatchIn(labelLower) -> TrackBadge("DTS", TrackBadgeTone.CODEC)

        mime == "audio/eac3" ||
            mime == "audio/eac3-joc" ||
            "ec-3" in codecs ||
            "ec+3" in codecs ||
            "eac3" in codecs -> TrackBadge("DD+", TrackBadgeTone.CODEC)

        mime == "audio/ac3" ||
            "ac-3" in codecs ||
            "ac3" in codecs -> TrackBadge("AC3", TrackBadgeTone.CODEC)

        mime == "audio/flac" || "flac" in codecs -> TrackBadge("FLAC", TrackBadgeTone.LOSSLESS)
        mime == "audio/opus" || "opus" in codecs -> TrackBadge("OPUS", TrackBadgeTone.CODEC)
        mime == "audio/mp4a-latm" || "mp4a" in codecs || "aac" in codecs -> TrackBadge("AAC", TrackBadgeTone.CODEC)
        mime == "audio/mpeg" -> TrackBadge("MP3", TrackBadgeTone.CODEC)
        else -> fmt.codecs
            ?.substringBefore('.')
            ?.uppercase(Locale.US)
            ?.takeIf { it.isNotBlank() && it.length <= 6 }
            ?.let { TrackBadge(it, TrackBadgeTone.CODEC) }
    }

    val channelBadge = when {
        fmt.channelCount >= 8 -> TrackBadge("7.1", TrackBadgeTone.CHANNEL)
        fmt.channelCount == 6 -> TrackBadge("5.1", TrackBadgeTone.CHANNEL)
        fmt.channelCount == 3 -> TrackBadge("2.1", TrackBadgeTone.CHANNEL)
        fmt.channelCount == 2 -> TrackBadge("2.0", TrackBadgeTone.CHANNEL)
        fmt.channelCount == 1 -> TrackBadge("Mono", TrackBadgeTone.CHANNEL)
        fmt.channelCount > 0 -> TrackBadge("${fmt.channelCount}ch", TrackBadgeTone.CHANNEL)
        else -> null
    }

    return buildList {
        if (isAtmos) add(TrackBadge("ATMOS", TrackBadgeTone.PREMIUM))
        if (codecBadge != null) add(codecBadge)
        if (channelBadge != null) add(channelBadge)
    }
}

private fun extractVideoBadges(fmt: androidx.media3.common.Format): List<TrackBadge> {
    val mime = fmt.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
    val codecs = fmt.codecs?.lowercase(Locale.ROOT).orEmpty()
    val labelLower = fmt.label?.lowercase(Locale.ROOT).orEmpty()

    val isDolbyVision = mime == "video/dolby-vision" ||
        "dvhe" in codecs ||
        "dvav" in codecs ||
        "dva1" in codecs ||
        "dvh1" in codecs
    val isHdr10Plus = "hdr10+" in labelLower ||
        "hdr10plus" in labelLower ||
        "hdr10+" in codecs
    val colorTransfer = fmt.colorInfo?.colorTransfer
    val isHdr = colorTransfer == C.COLOR_TRANSFER_ST2084 ||
        colorTransfer == C.COLOR_TRANSFER_HLG ||
        HDR_LABEL_REGEX.containsMatchIn(labelLower)

    return buildList {
        when {
            isDolbyVision -> add(TrackBadge("DV", TrackBadgeTone.PREMIUM))
            isHdr10Plus -> add(TrackBadge("HDR10+", TrackBadgeTone.PREMIUM))
            isHdr -> add(TrackBadge("HDR", TrackBadgeTone.LOSSLESS))
        }
    }
}

private fun extractTracks(tracks: Tracks, trackType: Int): List<TrackOption> {
    val result = mutableListOf<TrackOption>()
    for (group in tracks.groups) {
        if (group.type != trackType) continue
        for (i in 0 until group.length) {
            if (!group.isTrackSupported(i)) continue
            val fmt = group.getTrackFormat(i)
            val langName = formatLangPrefName(fmt.language)
            val trackTitle = fmt.label?.trim()?.takeIf {
                it.isNotBlank() && !it.equals("und", ignoreCase = true) && it.any { ch -> ch.isLetterOrDigit() }
            }
            val badges = when (trackType) {
                C.TRACK_TYPE_AUDIO -> extractAudioBadges(fmt)
                C.TRACK_TYPE_VIDEO -> extractVideoBadges(fmt)
                else -> emptyList()
            }
            val parts = buildList {
                if (trackType == C.TRACK_TYPE_VIDEO && fmt.height > 0) add("${fmt.height}p")
                if (langName != null) add(langName)
                if (trackTitle != null && !trackTitle.equals(langName, ignoreCase = true)) add(trackTitle)
            }
            val label = parts.joinToString(" · ").ifBlank { "Track ${result.size + 1}" }
            result.add(
                TrackOption(
                    label = label,
                    badges = badges,
                    group = group,
                    trackIndex = i,
                    selected = group.isTrackSelected(i),
                ),
            )
        }
    }
    return result
}

@Composable
private fun TrackQualityBadge(badge: TrackBadge) {
    val p = LocalTPotPalette.current
    val (bg, fg) = when (badge.tone) {
        TrackBadgeTone.PREMIUM -> p.accentAmber.copy(alpha = 0.22f) to p.accentAmber
        TrackBadgeTone.LOSSLESS -> p.accentBlue.copy(alpha = 0.22f) to p.accentBlue
        TrackBadgeTone.CODEC -> p.accentDim to p.accentBright
        TrackBadgeTone.CHANNEL -> p.textPrimary.copy(alpha = 0.12f) to p.textSecondary
    }
    TvBadge(text = badge.text, bgColor = bg, textColor = fg)
}

@Composable
private fun TrackPickerRow(
    label: String,
    badges: List<TrackBadge>,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalTPotPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = when {
            pressed -> TvTokens.PressScale
            focused -> TvTokens.FocusScale
            else -> 1f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "trackRowScale",
    )
    val targetBg = when {
        pressed -> p.accent.copy(alpha = 0.26f).compositeOver(p.bgSurfaceAlt)
        focused -> p.accent.copy(alpha = 0.22f).compositeOver(p.bgSurfaceAlt)
        selected -> p.accent.copy(alpha = 0.14f).compositeOver(p.bgSurfaceAlt)
        else -> p.bgSurfaceAlt.copy(alpha = 0.65f)
    }
    val bg by animateColorAsState(targetBg, label = "trackRowBg")
    val borderColor = when {
        focused -> p.accentBright
        selected -> p.accent.copy(alpha = 0.72f)
        else -> p.borderSubtle.copy(alpha = 0.75f)
    }
    val borderWidth = when {
        focused -> 3.dp
        selected -> 1.5.dp
        else -> TvTokens.BorderThin
    }
    val shape = RoundedCornerShape(TvTokens.ButtonRadius)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .zIndex(if (focused) 1f else 0f)
            .scale(scale)
            .clip(shape)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = p.accentBright),
                onClick = onClick,
            ),
        shape = shape,
        color = bg,
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
        border = BorderStroke(width = borderWidth, color = borderColor),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            val rowMaxWidth = maxWidth
            val isNarrow = rowMaxWidth < 420.dp
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isNarrow) 8.dp else 10.dp),
            ) {
                if (selected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Selected",
                        tint = p.accentBright,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(
                    text = label,
                    color = if (selected || focused) p.textPrimary else p.textSecondary,
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (badges.isNotEmpty()) {
                    Row(
                        modifier = Modifier.widthIn(max = rowMaxWidth * if (isNarrow) 0.42f else 0.55f),
                        horizontalArrangement = Arrangement.spacedBy(if (isNarrow) 4.dp else 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        badges.forEach { badge ->
                            TrackQualityBadge(badge)
                        }
                    }
                }
            }
        }
    }
}

private enum class SubtitleTextSize(val label: String, val fraction: Float, val previewSp: Float, val sizeSp: Int) {
    SMALL("Small", 0.040f, 12f, 20),
    NORMAL("Normal", 0.0533f, 15f, 24),
    LARGE("Large", 0.068f, 18f, 28),
    XL("XL", 0.084f, 21f, 32),
}

private fun subtitleTextSizeForSp(sizeSp: Int): SubtitleTextSize = when {
    sizeSp <= 20 -> SubtitleTextSize.SMALL
    sizeSp <= 26 -> SubtitleTextSize.NORMAL
    sizeSp <= 30 -> SubtitleTextSize.LARGE
    else -> SubtitleTextSize.XL
}

private enum class SubtitleTextColor(val label: String, val argb: Int) {
    WHITE("White", 0xFFFFFFFF.toInt()),
    YELLOW("Yellow", 0xFFFFE500.toInt()),
    CYAN("Cyan", 0xFF00E5FF.toInt()),
    GREEN("Green", 0xFF69F0AE.toInt()),
}

private enum class SubtitleBackground(val label: String, val bgArgb: Int, val edgeType: Int) {
    NONE("None", android.graphics.Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_NONE),
    SHADOW("Shadow", android.graphics.Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW),
    BOX("Box", 0xB3000000.toInt(), CaptionStyleCompat.EDGE_TYPE_NONE),
    SOLID("Solid", 0xFF000000.toInt(), CaptionStyleCompat.EDGE_TYPE_NONE),
}

private enum class SubtitlePosition(val label: String, val bottomPaddingFraction: Float) {
    LOW("Low", 0.04f),
    NORMAL("Normal", 0.08f),
    HIGH("High", 0.15f),
}

private data class SubtitleStylePrefs(
    val textSize: SubtitleTextSize = SubtitleTextSize.NORMAL,
    val textColor: SubtitleTextColor = SubtitleTextColor.WHITE,
    val background: SubtitleBackground = SubtitleBackground.SHADOW,
    val position: SubtitlePosition = SubtitlePosition.NORMAL,
    val sizeSp: Int = CredentialStore.DEFAULT_TV_SUBTITLE_SIZE_SP,
) {
    val isCustomized: Boolean
        get() = this != DEFAULT

    fun saveTo(prefs: SharedPreferences) {
        prefs.edit()
            .putString(KEY_SIZE, textSize.name)
            .putString(KEY_COLOR, textColor.name)
            .putString(KEY_BG, background.name)
            .putString(KEY_POS, position.name)
            .apply()
    }

    companion object {
        val DEFAULT = SubtitleStylePrefs()
        private const val KEY_SIZE = "sub_style_size"
        private const val KEY_COLOR = "sub_style_color"
        private const val KEY_BG = "sub_style_bg"
        private const val KEY_POS = "sub_style_pos"

        fun loadFrom(prefs: SharedPreferences, defaultSizeSp: Int = CredentialStore.DEFAULT_TV_SUBTITLE_SIZE_SP): SubtitleStylePrefs {
            val resolvedSizeSp = defaultSizeSp.coerceIn(14, 48)
            val size = subtitleTextSizeForSp(resolvedSizeSp)
            val color = prefs.getString(KEY_COLOR, null)
                ?.let { runCatching { SubtitleTextColor.valueOf(it) }.getOrNull() }
                ?: DEFAULT.textColor
            val bg = prefs.getString(KEY_BG, null)
                ?.let { runCatching { SubtitleBackground.valueOf(it) }.getOrNull() }
                ?: DEFAULT.background
            val pos = prefs.getString(KEY_POS, null)
                ?.let { runCatching { SubtitlePosition.valueOf(it) }.getOrNull() }
                ?: DEFAULT.position
            return SubtitleStylePrefs(size, color, bg, pos, resolvedSizeSp)
        }
    }
}

private fun applySubtitleStyle(playerView: PlayerView, prefs: SubtitleStylePrefs) {
    val subView = playerView.subtitleView ?: return
    val isCustom = prefs.isCustomized
    subView.setApplyEmbeddedStyles(!isCustom)
    subView.setApplyEmbeddedFontSizes(!isCustom)
    subView.setStyle(
        CaptionStyleCompat(
            prefs.textColor.argb,
            prefs.background.bgArgb,
            android.graphics.Color.TRANSPARENT,
            prefs.background.edgeType,
            android.graphics.Color.BLACK,
            null,
        ),
    )
    if (prefs.sizeSp != CredentialStore.DEFAULT_TV_SUBTITLE_SIZE_SP || prefs.textSize != SubtitleTextSize.NORMAL) {
        subView.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.sizeSp.toFloat())
    } else {
        subView.setFractionalTextSize(prefs.textSize.fraction)
    }
    subView.setBottomPaddingFraction(prefs.position.bottomPaddingFraction)
}

@Composable
private fun SubtitleStylePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalTPotPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = when {
            pressed -> TvTokens.PressScale
            focused -> TvTokens.FocusScale
            else -> 1f
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "subStylePillScale",
    )
    val bg by animateColorAsState(
        targetValue = when {
            focused -> p.accentBright
            selected -> p.accentDim
            else -> p.bgSurfaceAlt
        },
        label = "subStylePillBg",
    )
    val fg by animateColorAsState(
        targetValue = when {
            focused -> p.onAccent
            selected -> p.accentBright
            else -> p.textSecondary
        },
        label = "subStylePillFg",
    )
    val borderColor = when {
        focused -> p.accentBright
        selected -> p.accentBright.copy(alpha = 0.65f)
        else -> p.borderSubtle.copy(alpha = 0.7f)
    }
    val shape = RoundedCornerShape(TvTokens.ButtonRadius)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .zIndex(if (focused) 1f else 0f)
            .scale(scale)
            .clip(shape)
            .background(bg)
            .border(TvTokens.BorderThin, borderColor, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 13.sp,
            fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun SubtitlePickerDialog(
    options: List<TrackOption>,
    style: SubtitleStylePrefs,
    onStyleChange: (SubtitleStylePrefs) -> Unit,
    onSelect: (TrackOption) -> Unit,
    onDisable: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalTPotPalette.current
    var showStyleTab by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val first = remember { FocusRequester() }
        val slide = remember { Animatable(1f) }
        LaunchedEffect(Unit) {
            launch { slide.animateTo(0f, tween(200)) }
            requestFocusWithRetry(first)
        }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.40f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusProperties { canFocus = false }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
            val panelWidth = (maxWidth * 0.50f)
                .coerceAtLeast(420.dp.coerceAtMost(maxWidth))
                .coerceAtMost(640.dp.coerceAtMost(maxWidth))
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(panelWidth)
                    .fillMaxHeight()
                    .graphicsLayer { translationX = size.width * slide.value }
                    .clip(RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp))
                    .background(p.bgSurface)
                    .border(
                        width = 1.dp,
                        color = p.borderSubtle.copy(alpha = 0.8f),
                        shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
                    )
                    .pointerInput(Unit) {
                        detectTapGestures {}
                    }
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Subtitles",
                    color = p.textPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SubtitleStylePill(
                        label = "Tracks",
                        selected = !showStyleTab,
                        onClick = { showStyleTab = false },
                        modifier = Modifier.weight(1f).focusRequester(first),
                    )
                    SubtitleStylePill(
                        label = "Style",
                        selected = showStyleTab,
                        onClick = { showStyleTab = true },
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(2.dp))
                if (!showStyleTab) {
                    TrackPickerRow(
                        label = "Off",
                        badges = emptyList(),
                        selected = options.none { it.selected },
                        onClick = onDisable,
                    )
                    options.forEach { opt ->
                        TrackPickerRow(
                            label = opt.label,
                            badges = opt.badges,
                            selected = opt.selected,
                            onClick = { onSelect(opt) },
                        )
                    }
                } else {
                    val previewBg = Color(style.background.bgArgb)
                    val previewShadow = if (style.background == SubtitleBackground.SHADOW) {
                        Shadow(color = Color.Black, offset = Offset(2f, 2f), blurRadius = 4f)
                    } else {
                        null
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.bgSurfaceAlt)
                            .border(1.dp, p.borderSubtle.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 16.dp, vertical = 18.dp),
                    ) {
                        Text(
                            text = "Sample subtitle preview",
                            textAlign = TextAlign.Center,
                            style = TextStyle(
                                color = Color(style.textColor.argb),
                                fontSize = style.textSize.previewSp.sp,
                                fontWeight = FontWeight.SemiBold,
                                shadow = previewShadow,
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(previewBg)
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }

                    Text("Size", color = p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SubtitleTextSize.entries.forEach { opt ->
                            SubtitleStylePill(
                                label = opt.label,
                                selected = style.textSize == opt,
                                onClick = { onStyleChange(style.copy(textSize = opt, sizeSp = opt.sizeSp)) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    Text("Color", color = p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SubtitleTextColor.entries.forEach { opt ->
                            SubtitleStylePill(
                                label = opt.label,
                                selected = style.textColor == opt,
                                onClick = { onStyleChange(style.copy(textColor = opt)) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    Text("Background", color = p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SubtitleBackground.entries.forEach { opt ->
                            SubtitleStylePill(
                                label = opt.label,
                                selected = style.background == opt,
                                onClick = { onStyleChange(style.copy(background = opt)) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    Text("Position", color = p.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SubtitlePosition.entries.forEach { opt ->
                            SubtitleStylePill(
                                label = opt.label,
                                selected = style.position == opt,
                                onClick = { onStyleChange(style.copy(position = opt)) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }

                    Spacer(Modifier.height(2.dp))
                    TvSecondaryButton(
                        label = "Reset to Default",
                        onClick = { onStyleChange(SubtitleStylePrefs.DEFAULT) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(4.dp))
                TvSecondaryButton("Back", onDismiss, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun TrackPickerDialog(
    title: String,
    options: List<TrackOption>,
    onSelect: (TrackOption) -> Unit,
    onDisable: (() -> Unit)?,
    onDismiss: () -> Unit,
    resetLabel: String = "Off",
) {
    val p = LocalTPotPalette.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val first = remember { FocusRequester() }
        val slide = remember { Animatable(1f) }
        LaunchedEffect(Unit) {
            launch { slide.animateTo(0f, tween(200)) }
            requestFocusWithRetry(first)
        }
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.40f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .focusProperties { canFocus = false }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )
            val panelWidth = (maxWidth * 0.50f)
                .coerceAtLeast(420.dp.coerceAtMost(maxWidth))
                .coerceAtMost(640.dp.coerceAtMost(maxWidth))
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(panelWidth)
                    .fillMaxHeight()
                    .graphicsLayer { translationX = size.width * slide.value }
                    .clip(RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp))
                    .background(p.bgSurface)
                    .border(
                        width = 1.dp,
                        color = p.borderSubtle.copy(alpha = 0.8f),
                        shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
                    )
                    .pointerInput(Unit) {
                        detectTapGestures {}
                    }
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = title,
                    color = p.textPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                if (onDisable != null) {
                    TrackPickerRow(
                        label = resetLabel,
                        badges = emptyList(),
                        selected = options.none { it.selected },
                        onClick = onDisable,
                        modifier = Modifier.focusRequester(first),
                    )
                }
                if (options.isEmpty() && onDisable == null) {
                    TvSecondaryButton("No tracks available", onDismiss, Modifier.fillMaxWidth().focusRequester(first))
                }
                options.forEachIndexed { i, opt ->
                    val rowModifier = if (i == 0 && onDisable == null) {
                        Modifier.focusRequester(first)
                    } else {
                        Modifier
                    }
                    TrackPickerRow(
                        label = opt.label,
                        badges = opt.badges,
                        selected = opt.selected,
                        onClick = { onSelect(opt) },
                        modifier = rowModifier,
                    )
                }
                Spacer(Modifier.height(4.dp))
                TvSecondaryButton("Back", onDismiss, Modifier.fillMaxWidth())
            }
        }
    }
}

private val SAFE_MIME_REGEX = Regex("""^[a-z0-9.+-]+/[a-z0-9.+-]+$""")

private fun sanitizeMimeForTelemetry(rawMime: String?): String? {
    val clean = rawMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (clean.isEmpty() || clean.length > 64) return null
    return clean.takeIf { SAFE_MIME_REGEX.matches(it) }
}

private fun resolutionBucket(height: Int, rawErrorLower: String): String {
    return when {
        height >= 2000 -> "4k"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height > 0 -> "sd"
        "3840, 2160" in rawErrorLower || "3840x2160" in rawErrorLower || "2160p" in rawErrorLower -> "4k"
        "1920, 1080" in rawErrorLower || "1920x1080" in rawErrorLower || "1080p" in rawErrorLower -> "1080p"
        "1280, 720" in rawErrorLower || "1280x720" in rawErrorLower || "720p" in rawErrorLower -> "720p"
        else -> "unknown"
    }
}

internal fun buildDecoderFallbackSignature(
    mimeType: String?,
    codecs: String?,
    width: Int,
    height: Int,
): String {
    val normMime = mimeType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "unknown"
    val normCodecs = codecs?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: "unknown"
    val safeW = width.coerceAtLeast(0)
    val safeH = height.coerceAtLeast(0)
    return "$normMime|$normCodecs|${safeW}x${safeH}"
}

internal fun shouldAutoFallbackToSoftware(
    errorCode: Int,
    currentDecoderMode: String,
    signature: String,
    attemptedSignatures: Set<String>,
): Boolean {
    val isDecoderError = errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
    if (!isDecoderError) return false
    if (currentDecoderMode.equals(CredentialStore.TV_DECODER_SW, ignoreCase = true)) return false
    return signature !in attemptedSignatures
}

private fun buildSanitizedPlaybackMeta(
    tracks: Tracks,
    fallbackMime: String?,
    error: PlaybackException?,
    decoderFallbackEnabled: Boolean,
    decoderMode: String,
): Map<String, Any?> {
    val rawError = if (error != null) {
        buildString {
            append(error.message.orEmpty())
            val causeMsg = error.cause?.message
            if (!causeMsg.isNullOrBlank()) {
                append(' ')
                append(causeMsg)
            }
        }
    } else {
        ""
    }
    val lower = rawError.lowercase(Locale.ROOT)
    val selectedVideoFormat = tracks.groups
        .firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
        ?.let { group ->
            (0 until group.length)
                .firstOrNull { group.isTrackSelected(it) }
                ?.let { group.getTrackFormat(it) }
        }
    val safeMime = sanitizeMimeForTelemetry(selectedVideoFormat?.sampleMimeType)
        ?: sanitizeMimeForTelemetry(fallbackMime)
    val codecsLower = selectedVideoFormat?.codecs?.lowercase(Locale.ROOT).orEmpty()
    val isHevc = safeMime == "video/hevc" ||
        "hvc1" in codecsLower ||
        "hev1" in codecsLower ||
        "video/hevc" in lower ||
        "hevc" in lower ||
        "hvc1" in lower ||
        "hev1" in lower

    return buildMap {
        if (error != null) {
            put("error_code", error.errorCode)
        }
        put("decoder_fallback", decoderFallbackEnabled)
        put("decoder_mode", decoderMode.lowercase(Locale.ROOT))
        if (safeMime != null) {
            put("mime", safeMime)
        }
        put("is_hevc", isHevc)
        put("resolution", resolutionBucket(selectedVideoFormat?.height ?: 0, lower))
    }
}

@OptIn(UnstableApi::class)
private fun formatPlaybackError(error: PlaybackException): String {
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
            "Network error while loading the video. Check your connection and try again."
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
            val httpEx = error.cause as? HttpDataSource.InvalidResponseCodeException
            when (val code = httpEx?.responseCode) {
                429 -> {
                    val retryAfter = httpEx.headerFields.entries
                        .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                        ?.value
                        ?.firstOrNull()
                        ?.toLongOrNull()
                    "Telegram rate limit (429). Playback paused — wait ${retryAfter ?: 30}s before retrying."
                }
                401, 403 ->
                    "Session expired or unauthorized ($code). Please sign in again."
                503 ->
                    "Stream temporarily unavailable (503). Wait a moment before retrying."
                else ->
                    "The stream server returned an error. Try retrying or opening in VLC."
            }
        }
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
            "Video stream not found."
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ->
            "Seek position out of range. Try retrying from the current position."
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> {
            val format = (error as? ExoPlaybackException)?.rendererFormat
            formatDecoderErrorMessage(
                mimeType = format?.sampleMimeType,
                codecs = format?.codecs,
                width = format?.width ?: 0,
                height = format?.height ?: 0,
            )
        }
        else -> {
            val cause = error.cause
            val causeDetail = if (cause != null) {
                val typeName = cause.javaClass.simpleName.ifBlank { "Error" }
                val msg = cause.message?.trim()?.take(180)?.takeIf { it.isNotBlank() }
                if (msg != null) "$typeName: $msg" else typeName
            } else {
                null
            }
            val base = error.localizedMessage?.takeIf { it.isNotBlank() }
                ?: "Playback failed (${error.errorCodeName})"
            val isUnexpected = error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED ||
                (error as? ExoPlaybackException)?.type == ExoPlaybackException.TYPE_UNEXPECTED
            when {
                isUnexpected && causeDetail != null -> "$base — $causeDetail"
                causeDetail != null && !base.contains(causeDetail, ignoreCase = true) -> "$base ($causeDetail)"
                else -> base
            }
        }
    }
}

internal fun formatDecoderErrorMessage(
    mimeType: String?,
    codecs: String?,
    width: Int,
    height: Int,
): String {
    val normalizedMime = mimeType?.trim()?.lowercase(Locale.ROOT)
    val normalizedCodecs = codecs?.trim()?.lowercase(Locale.ROOT)
    val videoLabel = when (normalizedMime) {
        "video/hevc" -> {
            if (normalizedCodecs != null &&
                (normalizedCodecs.startsWith("hvc1.2.") || normalizedCodecs.startsWith("hev1.2."))
            ) {
                "10-bit HEVC Main 10"
            } else {
                "HEVC"
            }
        }
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/avc" -> "H.264"
        else -> null
    }
    val audioLabel = when (normalizedMime) {
        "audio/vnd.dts",
        "audio/vnd.dts.hd",
        "audio/vnd.dts.uhd" -> "DTS"
        "audio/true-hd" -> "TrueHD"
        "audio/eac3",
        "audio/eac3-joc" -> "E-AC-3"
        "audio/ac3" -> "AC-3"
        else -> null
    }
    val label = when {
        videoLabel != null && width > 0 && height > 0 -> "$videoLabel (${width}×${height})"
        videoLabel != null -> videoLabel
        else -> audioLabel
    }
    if (label != null) {
        return "$label is not supported by this device's decoder. Try opening in VLC."
    }
    return if (normalizedMime?.startsWith("audio/") == true) {
        "This device cannot decode the audio format. Try opening in VLC."
    } else {
        "This device cannot decode the video format. Try opening in VLC."
    }
}

private fun formatPlayerMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}

@Composable
private fun YouTubeTimelineSeekBar(
    currentPosMs: Long,
    bufferedPosMs: Long,
    durationMs: Long,
    isScrubbing: Boolean,
    baselinePosMs: Long,
    accentColor: Color,
    focusRequester: FocusRequester,
    upFocus: FocusRequester,
    downFocus: FocusRequester,
    canFocus: Boolean = true,
    onTogglePlayPause: () -> Unit,
    onScrubStart: (Long) -> Unit,
    onScrubMove: (Long) -> Unit,
    onScrubCommit: (Long) -> Unit,
    onScrubCancel: () -> Unit,
    onFocusChanged: () -> Unit = {},
) {
    val safeDuration = durationMs.coerceAtLeast(1L)
    val fraction = (currentPosMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    val bufferedFraction = (bufferedPosMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val density = LocalDensity.current

    val trackHeight by animateDpAsState(if (focused || isScrubbing) 8.dp else 5.dp, label = "ytTrackH")
    val thumbSize by animateDpAsState(if (focused || isScrubbing) 18.dp else 12.dp, label = "ytThumb")
    val focusScale by animateFloatAsState(if (focused || isScrubbing) 1.015f else 1f, label = "ytSeekScale")
    var barWidthPx by remember { mutableIntStateOf(1) }

    fun xToMs(x: Float): Long {
        val w = barWidthPx.coerceAtLeast(1).toFloat()
        val f = (x / w).coerceIn(0f, 1f)
        return (f * safeDuration).toLong()
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Floating YouTube-style timestamp preview pill when focused or scrubbing
        BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(28.dp)) {
            if (focused || isScrubbing) {
                val deltaMs = currentPosMs - baselinePosMs
                val deltaText = when {
                    !isScrubbing || kotlin.math.abs(deltaMs) < 1_000L -> ""
                    deltaMs > 0L -> " (+${formatPlayerMs(deltaMs)})"
                    else -> " (-${formatPlayerMs(-deltaMs)})"
                }
                val maxW = constraints.maxWidth
                val thumbCenterPx = (fraction * maxW).toInt()
                val pillHalfPx = with(density) { 48.dp.roundToPx() }
                val clampedX = (thumbCenterPx - pillHalfPx).coerceIn(0, (maxW - pillHalfPx * 2).coerceAtLeast(0))
                Box(
                    modifier = Modifier
                        .offset { IntOffset(clampedX, 0) }
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.88f))
                        .border(1.dp, accentColor.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = "${formatPlayerMs(currentPosMs)}$deltaText",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }
        }

        // Interactive track + buffered bar + glowing scrubber thumb
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .zIndex(if (focused || isScrubbing) 1f else 0f)
                .scale(focusScale)
                .clip(RoundedCornerShape(10.dp))
                .background(if (focused || isScrubbing) accentColor.copy(alpha = 0.18f) else Color.Transparent)
                .border(
                    width = if (focused || isScrubbing) 2.5.dp else 0.dp,
                    color = if (focused || isScrubbing) accentColor else Color.Transparent,
                    shape = RoundedCornerShape(10.dp),
                )
                .padding(horizontal = 10.dp)
                .focusRequester(focusRequester)
                .focusProperties {
                    this.canFocus = canFocus
                    up = upFocus
                    down = downFocus
                    left = focusRequester
                    right = focusRequester
                }
                .onFocusChanged { state ->
                    if (state.isFocused) {
                        onFocusChanged()
                    } else if (isScrubbing) {
                        onScrubCancel()
                    }
                }
                .pointerHoverIcon(PointerIcon.Hand)
                .onSizeChanged { barWidthPx = it.width.coerceAtLeast(1) }
                .pointerInput(safeDuration) {
                    detectTapGestures(
                        onTap = { offset ->
                            onScrubCommit(xToMs(offset.x))
                        },
                    )
                }
                .pointerInput(safeDuration) {
                    var lastDragMs = currentPosMs
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            lastDragMs = xToMs(offset.x)
                            onScrubStart(lastDragMs)
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            lastDragMs = xToMs(change.position.x)
                            onScrubMove(lastDragMs)
                        },
                        onDragEnd = {
                            onScrubCommit(lastDragMs)
                        },
                        onDragCancel = {
                            onScrubCancel()
                        },
                    )
                }
                .onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val stepMs = if (ev.nativeKeyEvent.repeatCount > 2) 30_000L else 10_000L
                    when (ev.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP,
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (isScrubbing) {
                                onScrubCancel()
                            }
                            false
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (durationMs <= 0L) return@onPreviewKeyEvent false
                            val next = (currentPosMs - stepMs).coerceAtLeast(0L)
                            onScrubMove(next)
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (durationMs <= 0L) return@onPreviewKeyEvent false
                            val next = (currentPosMs + stepMs).coerceAtMost(safeDuration)
                            onScrubMove(next)
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER,
                        KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            if (ev.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent true
                            if (isScrubbing) {
                                onScrubCommit(currentPosMs)
                                true
                            } else {
                                onTogglePlayPause()
                                true
                            }
                        }
                        else -> false
                    }
                }
                .focusable(interactionSource = interactionSource),
            contentAlignment = Alignment.CenterStart,
        ) {
            // Base track
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(trackHeight)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.White.copy(alpha = 0.24f)),
            ) {
                // Buffered track
                Box(
                    modifier = Modifier
                        .fillMaxWidth(bufferedFraction)
                        .fillMaxHeight()
                        .background(Color.White.copy(alpha = 0.42f)),
                )
                // Played / Scrubbed track
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .background(accentColor),
                )
            }

            // Thumb
            val thumbPx = with(density) { thumbSize.roundToPx() }
            val thumbOffsetX = ((fraction * barWidthPx) - thumbPx / 2f).toInt()
                .coerceIn(0, (barWidthPx - thumbPx).coerceAtLeast(0))
            Box(
                modifier = Modifier
                    .offset { IntOffset(thumbOffsetX, 0) }
                    .size(thumbSize)
                    .shadow(if (focused || isScrubbing) 10.dp else 2.dp, CircleShape)
                    .clip(CircleShape)
                    .background(if (focused || isScrubbing) Color.White else accentColor)
                    .border(
                        width = if (focused || isScrubbing) 2.5.dp else 1.5.dp,
                        color = if (focused || isScrubbing) accentColor else Color.White,
                        shape = CircleShape,
                    ),
            )
        }
    }
}
