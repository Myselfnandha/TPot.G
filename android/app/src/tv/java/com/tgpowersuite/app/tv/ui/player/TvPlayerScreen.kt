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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.tgpowersuite.app.tv.ui.components.TvFocusPill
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

    val player = remember(request.streamUrl) {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setDefaultRequestProperties(mapOf("Connection" to "close"))
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()
            .apply {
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
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    var showAudioDialog by remember { mutableStateOf(false) }
    var showSubtitleDialog by remember { mutableStateOf(false) }
    var tracksSnapshot by remember { mutableStateOf<Tracks>(Tracks.EMPTY) }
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
    LaunchedEffect(hudVisible, isPlaying, showAudioDialog, showSubtitleDialog) {
        if (hudVisible && isPlaying && !showAudioDialog && !showSubtitleDialog) {
            delay(5_000L)
            hudVisible = false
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
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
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
            LaunchedEffect(Unit) {
                runCatching { playPauseFocus.requestFocus() }
            }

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
                    TvFocusPill(
                        label = "Back",
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        selected = false,
                        onClick = {
                            saveProgressNow()
                            onClose()
                        },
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
                    TvFocusPill(
                        label = "Open in VLC",
                        icon = Icons.AutoMirrored.Rounded.OpenInNew,
                        selected = false,
                        onClick = {
                            saveProgressNow()
                            player.pause()
                            onOpenExternalVlc()
                        },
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
                        TvFocusPill(
                            label = "-10s",
                            icon = Icons.Rounded.FastRewind,
                            selected = false,
                            onClick = { player.seekTo((player.currentPosition - 10_000L).coerceAtLeast(0L)) },
                        )
                        TvFocusPill(
                            label = if (isPlaying) "Pause" else "Play",
                            icon = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            selected = true,
                            onClick = { if (player.isPlaying) player.pause() else player.play() },
                            modifier = Modifier.focusRequester(playPauseFocus),
                        )
                        TvFocusPill(
                            label = "+10s",
                            icon = Icons.Rounded.FastForward,
                            selected = false,
                            onClick = { player.seekTo((player.currentPosition + 10_000L).coerceAtMost(totalDurationMs)) },
                        )
                        Spacer(Modifier.weight(1f))
                        TvFocusPill(
                            label = "Audio",
                            icon = Icons.Rounded.Audiotrack,
                            selected = false,
                            onClick = { showAudioDialog = true },
                        )
                        TvFocusPill(
                            label = "Subtitles",
                            icon = Icons.Rounded.Subtitles,
                            selected = false,
                            onClick = { showSubtitleDialog = true },
                        )
                        TvFocusPill(
                            label = "${playbackSpeed}x",
                            icon = Icons.Rounded.Speed,
                            selected = false,
                            onClick = {
                                val next = when (playbackSpeed) {
                                    1f -> 1.25f
                                    1.25f -> 1.5f
                                    1.5f -> 2f
                                    else -> 1f
                                }
                                playbackSpeed = next
                                player.playbackParameters = PlaybackParameters(next)
                            },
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
                    showSubtitleDialog = false
                },
                onDisable = {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build()
                    showSubtitleDialog = false
                },
                onDismiss = { showSubtitleDialog = false },
            )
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
            val lang = fmt.language ?: "und"
            val label = listOfNotNull(fmt.label, lang.uppercase(Locale.US)).distinct().joinToString(" · ")
            result.add(
                TrackOption(
                    label = label.ifBlank { "Track ${result.size + 1}" },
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
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.bgSurface,
        titleContentColor = p.textPrimary,
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (onDisable != null) {
                    TvFocusPill(label = "Off (Disable Subtitles)", selected = options.none { it.selected }, onClick = onDisable)
                }
                if (options.isEmpty()) {
                    Text("No tracks detected in this stream.", color = p.textSecondary, fontSize = 13.sp)
                } else {
                    options.forEach { opt ->
                        TvFocusPill(
                            label = opt.label,
                            selected = opt.selected,
                            onClick = { onSelect(opt) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TvFocusPill(label = "Close", selected = false, onClick = onDismiss)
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
