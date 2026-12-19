package com.tgpowersuite.app.tv.ui.player

import android.net.Uri
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.tv.ui.components.TvActionButton
import com.tgpowersuite.app.tv.ui.components.TvPrimaryButton
import com.tgpowersuite.app.tv.ui.components.TvSecondaryButton
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

data class TvPlayerRequest(
    val title: String,
    val streamUrl: String,
    val chatId: Long,
    val messageId: Long,
    val durationSec: Int,
    val resumePositionMs: Long = 0L,
    val fileSize: Long = 0L,
    val mimeType: String? = null,
)

private data class TrackOption(
    val label: String,
    val group: Tracks.Group,
    val trackIndex: Int,
    val selected: Boolean,
)

@OptIn(UnstableApi::class)
@Composable
fun TvPlayerScreen(
    request: TvPlayerRequest,
    onClose: () -> Unit,
    onOpenExternalVlc: () -> Unit,
) {
    val context = LocalContext.current
    val p = LocalTPotPalette.current

    var playbackError by remember { mutableStateOf<String?>(null) }

    val tvPrefs = remember { context.getSharedPreferences("tv_ui_prefs", android.content.Context.MODE_PRIVATE) }

    val player = remember(request.streamUrl) {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setDefaultRequestProperties(mapOf("Connection" to "close"))
        val savedAudioCodes = resolvePrefLangCodes(tvPrefs.getString("audio_lang", null))
        val savedSubLabel = tvPrefs.getString("subtitle_lang", null)
        val savedSubEnabled = tvPrefs.getBoolean("subtitle_enabled", !savedSubLabel.equals("Off", ignoreCase = true))
        val savedSubCodes = resolvePrefLangCodes(savedSubLabel)

        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()
            .apply {
                trackSelectionParameters = trackSelectionParameters.buildUpon().apply {
                    if (savedAudioCodes.isNotEmpty()) setPreferredAudioLanguages(*savedAudioCodes.toTypedArray())
                    if (!savedSubEnabled || savedSubLabel.equals("Off", ignoreCase = true)) {
                        setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    } else {
                        setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        if (savedSubCodes.isNotEmpty()) setPreferredTextLanguages(*savedSubCodes.toTypedArray())
                    }
                }.build()
                setMediaItem(MediaItem.fromUri(Uri.parse(request.streamUrl)))
                if (request.resumePositionMs > 2_000L) {
                    seekTo(request.resumePositionMs)
                }
                prepare()
                playWhenReady = true
            }
    }

    var isPlaying by remember { mutableStateOf(true) }
    var currentPosMs by remember { mutableLongStateOf(request.resumePositionMs) }
    var totalDurationMs by remember { mutableLongStateOf((request.durationSec * 1000L).coerceAtLeast(1L)) }
    var hudVisible by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableIntStateOf(0) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }
    var tracksSnapshot by remember { mutableStateOf<Tracks>(Tracks.EMPTY) }
    val rootFocus = remember { FocusRequester() }
    val playPauseFocus = remember { FocusRequester() }

    fun snapshotPosAndDur(): Pair<Long, Long> {
        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration.takeIf { it > 0 } ?: totalDurationMs
        return pos to dur
    }

    fun persistProgress(pos: Long, dur: Long) {
        if (dur > 0L) {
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

    fun saveProgressNow() {
        val (pos, dur) = snapshotPosAndDur()
        persistProgress(pos, dur)
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onTracksChanged(tracks: Tracks) {
                tracksSnapshot = tracks
            }

            override fun onPlayerError(error: PlaybackException) {
                playbackError = error.localizedMessage ?: "Playback failed (${error.errorCodeName})"
                hudVisible = true
            }
        }
        player.addListener(listener)
        onDispose {
            saveProgressNow()
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player) {
        while (true) {
            currentPosMs = player.currentPosition.coerceAtLeast(0L)
            val d = player.duration
            if (d > 0L) totalDurationMs = d
            delay(500L)
        }
    }

    // Periodically persist Continue Watching every 10s (read ExoPlayer on Main, write DB on IO)
    LaunchedEffect(player) {
        while (true) {
            delay(10_000L)
            val (pos, dur) = snapshotPosAndDur()
            withContext(Dispatchers.IO) { persistProgress(pos, dur) }
        }
    }

    // Auto-hide HUD after 5s when playing
    LaunchedEffect(hudVisible, isPlaying, showAudioDialog, showSubtitleDialog, hudInteractionTick) {
        if (hudVisible && isPlaying && !showAudioDialog && !showSubtitleDialog) {
            delay(5_000L)
            hudVisible = false
        }
    }

    // Transfer D-pad focus reliably when HUD visibility changes
    LaunchedEffect(hudVisible) {
        withFrameNanos {}
        if (hudVisible) {
            runCatching { playPauseFocus.requestFocus() }
        } else {
            runCatching { rootFocus.requestFocus() }
        }
    }

    BackHandler {
        if (hudVisible) {
            hudVisible = false
        } else {
            saveProgressNow()
            onClose()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                hudInteractionTick++
                when (ev.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (!hudVisible) {
                            hudVisible = true
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (!hudVisible) {
                            player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L))
                            hudVisible = true
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (!hudVisible) {
                            player.seekTo((player.currentPosition + 10_000L).coerceAtMost(totalDurationMs))
                            hudVisible = true
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L))
                        hudVisible = true
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        player.seekTo((player.currentPosition + 10_000L).coerceAtMost(totalDurationMs))
                        hudVisible = true
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                        if (player.isPlaying) player.pause() else player.play()
                        hudVisible = true
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (!hudVisible) {
                            if (player.isPlaying) player.pause() else player.play()
                            hudVisible = true
                            true
                        } else false
                    }
                    else -> false
                }
            },
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    this.player = player
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        AnimatedVisibility(
            visible = hudVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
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
                // Top Bar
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
                            saveProgressNow()
                            onClose()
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
                    TvSecondaryButton(
                        label = "Open in VLC",
                        icon = Icons.AutoMirrored.Rounded.OpenInNew,
                        onClick = {
                            hudInteractionTick++
                            saveProgressNow()
                            player.pause()
                            onOpenExternalVlc()
                        },
                        compact = true,
                    )
                }

                // Bottom Seekbar & Controls
                Column(
                    modifier = Modifier.fillMaxWidth().align(Alignment.BottomStart),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val progress = (currentPosMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { progress },
                        color = p.accentBright,
                        trackColor = Color.White.copy(alpha = 0.25f),
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = formatPlayerMs(currentPosMs),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = formatPlayerMs(totalDurationMs),
                            color = Color.White.copy(alpha = 0.75f),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvSecondaryButton(
                            label = "-10s",
                            icon = Icons.Rounded.FastRewind,
                            onClick = {
                                hudInteractionTick++
                                player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L))
                            },
                            compact = true,
                        )
                        TvPrimaryButton(
                            label = if (isPlaying) "Pause" else "Play",
                            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            onClick = {
                                hudInteractionTick++
                                if (player.isPlaying) player.pause() else player.play()
                            },
                            modifier = Modifier.focusRequester(playPauseFocus),
                        )
                        TvSecondaryButton(
                            label = "+10s",
                            icon = Icons.Rounded.FastForward,
                            onClick = {
                                hudInteractionTick++
                                player.seekTo((player.currentPosition + 10_000L).coerceAtMost(totalDurationMs))
                            },
                            compact = true,
                        )
                        Spacer(Modifier.weight(1f))
                        TvSecondaryButton(
                            label = "Audio",
                            icon = Icons.Rounded.Audiotrack,
                            onClick = {
                                hudInteractionTick++
                                showAudioDialog = true
                            },
                            compact = true,
                        )
                        TvSecondaryButton(
                            label = "Subtitles",
                            icon = Icons.Rounded.Subtitles,
                            onClick = {
                                hudInteractionTick++
                                showSubtitleDialog = true
                            },
                            compact = true,
                        )
                        TvSecondaryButton(
                            label = "${playbackSpeed}x",
                            icon = Icons.Rounded.Speed,
                            onClick = {
                                hudInteractionTick++
                                val next = when (playbackSpeed) {
                                    1f -> 1.25f
                                    1.25f -> 1.5f
                                    1.5f -> 2f
                                    else -> 1f
                                }
                                playbackSpeed = next
                                player.playbackParameters = PlaybackParameters(next)
                            },
                            compact = true,
                        )
                    }
                }
            }
        }

        if (showAudioDialog) {
            TrackPickerDialog(
                title = "Audio Track",
                options = extractTracks(tracksSnapshot, C.TRACK_TYPE_AUDIO),
                onSelect = { opt ->
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(opt.group.mediaTrackGroup, opt.trackIndex))
                        .build()
                    val fmt = opt.group.getTrackFormat(opt.trackIndex)
                    formatLangPrefName(fmt.language)?.let { prefName ->
                        tvPrefs.edit().putString("audio_lang", prefName).apply()
                    }
                    showAudioDialog = false
                },
                onDisable = null,
                onDismiss = { showAudioDialog = false },
            )
        }

        if (showSubtitleDialog) {
            TrackPickerDialog(
                title = "Subtitles",
                options = extractTracks(tracksSnapshot, C.TRACK_TYPE_TEXT),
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
                    showSubtitleDialog = false
                },
                onDismiss = { showSubtitleDialog = false },
            )
        }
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
    if (clean.isBlank() || clean == "und") return null
    val display = Locale.forLanguageTag(clean).getDisplayLanguage(Locale.ENGLISH)
    return display.takeIf { it.isNotBlank() && !it.equals(clean, ignoreCase = true) }
        ?: clean.uppercase(Locale.US)
}

private fun formatAudioMeta(fmt: androidx.media3.common.Format): String? {
    val ch = when (fmt.channelCount) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> if (fmt.channelCount > 0) "${fmt.channelCount}ch" else null
    }
    val codec = when (fmt.sampleMimeType?.lowercase(Locale.ROOT)) {
        "audio/eac3", "audio/eac3-joc" -> "EAC3"
        "audio/ac3" -> "AC3"
        "audio/mp4a-latm" -> "AAC"
        "audio/vnd.dts", "audio/vnd.dts.hd" -> "DTS"
        "audio/opus" -> "Opus"
        "audio/flac" -> "FLAC"
        "audio/mpeg" -> "MP3"
        else -> fmt.codecs?.substringBefore('.')?.uppercase(Locale.US)?.takeIf { it.isNotBlank() }
    }
    return listOfNotNull(ch, codec).joinToString(" ").takeIf { it.isNotBlank() }
}

private fun extractTracks(tracks: Tracks, trackType: Int): List<TrackOption> {
    val result = mutableListOf<TrackOption>()
    for (group in tracks.groups) {
        if (group.type != trackType) continue
        for (i in 0 until group.length) {
            if (!group.isTrackSupported(i)) continue
            val fmt = group.getTrackFormat(i)
            val langName = formatLangPrefName(fmt.language)
            val trackTitle = fmt.label?.trim()?.takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) }
            val meta = if (trackType == C.TRACK_TYPE_AUDIO) formatAudioMeta(fmt) else null
            val parts = buildList {
                if (langName != null) add(langName)
                if (trackTitle != null && !trackTitle.equals(langName, ignoreCase = true)) add(trackTitle)
                if (meta != null) add(meta)
            }
            val label = parts.joinToString(" · ").ifBlank { "Track ${result.size + 1}" }
            result.add(
                TrackOption(
                    label = label,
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
private fun TrackPickerDialog(
    title: String,
    options: List<TrackOption>,
    onSelect: (TrackOption) -> Unit,
    onDisable: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val p = LocalTPotPalette.current
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos {}
        runCatching { firstFocus.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.bgSurface,
        titleContentColor = p.textPrimary,
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onDisable != null) {
                    TvActionButton(
                        label = "Off (Disable Subtitles)",
                        primary = options.none { it.selected },
                        onClick = onDisable,
                        modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
                        compact = true,
                    )
                }
                if (options.isEmpty()) {
                    Text("No tracks detected in this stream.", color = p.textSecondary, fontSize = 13.sp)
                } else {
                    options.forEachIndexed { idx, opt ->
                        val itemModifier = if (onDisable == null && idx == 0) {
                            Modifier.fillMaxWidth().focusRequester(firstFocus)
                        } else {
                            Modifier.fillMaxWidth()
                        }
                        TvActionButton(
                            label = opt.label,
                            primary = opt.selected,
                            onClick = { onSelect(opt) },
                            modifier = itemModifier,
                            compact = true,
                        )
                    }
                }
            }
        },
        confirmButton = {
            val closeModifier = if (onDisable == null && options.isEmpty()) {
                Modifier.focusRequester(firstFocus)
            } else {
                Modifier
            }
            TvSecondaryButton(label = "Close", onClick = onDismiss, modifier = closeModifier, compact = true)
        },
    )
}

private fun formatPlayerMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}
