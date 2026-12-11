package com.tgpowersuite.app.tv.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.leanback.app.BrowseSupportFragment
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.HeaderItem
import androidx.leanback.widget.ListRow
import androidx.leanback.widget.ListRowPresenter
import androidx.leanback.widget.OnItemViewClickedListener
import androidx.leanback.widget.Presenter
import androidx.lifecycle.lifecycleScope
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.BackendLibraryItem
import com.tgpowersuite.app.core.CoreApiClient
import com.tgpowersuite.app.core.CoreMessage
import com.tgpowersuite.app.core.CoreStreamUrl
import com.tgpowersuite.app.data.ContinueWatchingEntry
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.service.PlaybackContext
import com.tgpowersuite.app.service.StreamingForegroundService
import com.tgpowersuite.app.ui.ThumbnailCache
import com.tgpowersuite.app.ui.UiFormatters
import kotlinx.coroutines.launch

class TvBrowseFragment : BrowseSupportFragment() {

    private lateinit var rowsAdapter: ArrayObjectAdapter
    private var pendingPlayback: PlaybackContext? = null

    private val externalPlayerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val playback = pendingPlayback
        pendingPlayback = null
        StreamingForegroundService.stopStreamingSession(requireContext())
        if (playback != null) {
            ExternalPlayerLauncher.extractAndSavePlaybackResult(
                db = TgPowerApp.instance.localDb,
                data = result.data,
                playback = playback,
            )
            loadBrowseRows()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        title = getString(R.string.tv_4k_cinema_vault)
        rowsAdapter = ArrayObjectAdapter(ListRowPresenter())
        adapter = rowsAdapter

        headersState = HEADERS_ENABLED
        isHeadersTransitionOnBackEnabled = true

        onItemViewClickedListener = OnItemViewClickedListener { _, item, _, _ ->
            when (item) {
                is ContinueWatchingEntry -> {
                    launchPlayback(
                        playback = PlaybackContext(
                            chatId = item.chatId,
                            messageId = item.messageId,
                            title = item.title.ifBlank { item.filename },
                            filename = item.filename,
                            knownDurationMs = item.durationMs,
                        ),
                        mimeType = null,
                        resumePositionMs = item.positionMs,
                    )
                }
                is CoreMessage -> {
                    val media = item.media ?: return@OnItemViewClickedListener
                    val existingPos = TgPowerApp.instance.localDb
                        .getContinueWatchingEntry(item.chatId, item.messageId)?.positionMs ?: 0L
                    val displayTitle = media.filename.ifBlank {
                        item.text.lineSequence().firstOrNull()?.take(60).orEmpty()
                            .ifBlank { "Video #${item.messageId}" }
                    }
                    launchPlayback(
                        playback = PlaybackContext(
                            chatId = item.chatId,
                            messageId = item.messageId,
                            title = displayTitle,
                            filename = media.filename,
                            knownDurationMs = media.durationSecs.toLong() * 1000L,
                        ),
                        mimeType = media.mimeType,
                        resumePositionMs = existingPos,
                    )
                }
            }
        }

        loadBrowseRows()
    }

    override fun onResume() {
        super.onResume()
        loadBrowseRows()
    }

    private fun loadBrowseRows() {
        val presenter = MediaCardPresenter()
        viewLifecycleOwner.lifecycleScope.launch {
            rowsAdapter.clear()
            var nextRowId = 0L

            val continueItems = TgPowerApp.instance.localDb.getContinueWatching(limit = 20)
            if (continueItems.isNotEmpty()) {
                val cwAdapter = ArrayObjectAdapter(presenter)
                continueItems.forEach { cwAdapter.add(it) }
                rowsAdapter.add(ListRow(HeaderItem(nextRowId++, "Continue Watching"), cwAdapter))
            }

            val creds = TgPowerApp.instance.credentialStore
            val db = TgPowerApp.instance.localDb
            if (creds.hasBackendLanConfig()) {
                val cached = db.getCachedLibrary(limit = 500)
                val synced: List<BackendLibraryItem>? = runCatching {
                    val resp = CoreApiClient.fetchLibraryFromBackend(
                        lanUrl = creds.backendLanUrl,
                        token = creds.backendAuthToken,
                        scope = "all",
                        category = "all",
                    )
                    db.replaceLibraryCache(resp.items, scope = "all", category = "all")
                    resp.items
                }.getOrNull()

                val libraryItems = synced ?: cached
                if (libraryItems.isNotEmpty()) {
                    val grouped = libraryItems.groupBy { it.chatTitle.ifBlank { "Library" } }
                    for ((groupTitle, items) in grouped.entries.take(6)) {
                        val rowAdapter = ArrayObjectAdapter(presenter)
                        items.take(25).forEach { rowAdapter.add(it.toCoreMessage()) }
                        rowsAdapter.add(ListRow(HeaderItem(nextRowId++, groupTitle), rowAdapter))
                    }
                    return@launch
                }
            }

            val api = runCatching {
                TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
            }.getOrNull() ?: return@launch

            val dialogs = runCatching { api.getDialogs(limit = 30) }.getOrDefault(emptyList())
            val candidateDialogs = dialogs.filter { it.kind == "channel" || it.kind == "group" }
                .ifEmpty { dialogs }
                .take(4)

            for (dialog in candidateDialogs) {
                val mediaMessages = runCatching {
                    api.getMessages(
                        chatId = dialog.chatId,
                        limit = 25,
                        offsetId = 0L,
                        filter = "media",
                    ).filter { it.media != null }
                }.getOrDefault(emptyList())

                if (mediaMessages.isNotEmpty()) {
                    val rowAdapter = ArrayObjectAdapter(presenter)
                    mediaMessages.forEach { rowAdapter.add(it) }
                    rowsAdapter.add(ListRow(HeaderItem(nextRowId++, dialog.title), rowAdapter))
                }
            }
        }
    }

    private fun launchPlayback(
        playback: PlaybackContext,
        mimeType: String?,
        resumePositionMs: Long,
    ) {
        val ctx = requireContext()
        Toast.makeText(ctx, "Preparing stream...", Toast.LENGTH_SHORT).show()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val localStream = runCatching {
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                    api.getStreamUrl(
                        chatId = playback.chatId,
                        messageId = playback.messageId,
                        filename = playback.filename.ifBlank { null },
                    )
                }
                localStream.getOrElse { localErr ->
                    val creds = TgPowerApp.instance.credentialStore
                    if (creds.hasBackendLanConfig()) {
                        val lanBase = creds.backendLanUrl.trimEnd('/')
                        CoreStreamUrl(
                            url = "$lanBase/api/cinema/stream/${playback.chatId}/${playback.messageId}",
                            sizeBytes = 0L,
                            mimeType = mimeType ?: "video/mp4",
                        )
                    } else {
                        throw localErr
                    }
                }
            }.onSuccess { streamInfo ->
                pendingPlayback = playback
                val targetPkg = UiFormatters.resolvePreferredPlayerPackage(
                    ctx,
                    TgPowerApp.instance.credentialStore.preferredPlayerPackage,
                )
                ExternalPlayerLauncher.launchForResult(
                    context = ctx,
                    launcher = externalPlayerLauncher,
                    streamUrl = streamInfo.url,
                    playback = playback,
                    mimeType = ExternalPlayerLauncher.resolveMimeType(playback.filename, mimeType ?: streamInfo.mimeType),
                    resumePositionMs = resumePositionMs,
                    targetPackage = targetPkg,
                ).onFailure { err ->
                    pendingPlayback = null
                    StreamingForegroundService.stopStreamingSession(ctx)
                    Toast.makeText(ctx, err.message ?: "No compatible player installed", Toast.LENGTH_LONG).show()
                }
            }.onFailure { err ->
                Toast.makeText(ctx, err.message ?: "Failed to start stream", Toast.LENGTH_LONG).show()
            }
        }
    }

    private inner class MediaCardPresenter : Presenter() {
        override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_tv_cinema_card, parent, false)
            val density = parent.context.resources.displayMetrics.density
            view.layoutParams = ViewGroup.LayoutParams(
                (240 * density).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            return ViewHolder(view)
        }

        override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
            val root = viewHolder.view
            val thumb = root.findViewById<ImageView>(R.id.ivTvCinemaThumb)
            val badge = root.findViewById<TextView>(R.id.tvTvCinemaBadge)
            val progress = root.findViewById<ProgressBar>(R.id.pbTvCinemaProgress)
            val title = root.findViewById<TextView>(R.id.tvTvCinemaTitle)
            val meta = root.findViewById<TextView>(R.id.tvTvCinemaMeta)

            when (item) {
                is ContinueWatchingEntry -> {
                    title.text = item.title.ifBlank { item.filename }
                    badge.visibility = View.VISIBLE
                    badge.text = "Resume"
                    progress.visibility = View.VISIBLE
                    progress.progress = item.progressPercent
                    val posText = UiFormatters.formatDurationMs(item.positionMs)
                    val durText = if (item.durationMs > 0L) UiFormatters.formatDurationMs(item.durationMs) else ""
                    meta.text = if (durText.isNotEmpty()) "$posText / $durText" else posText
                    ThumbnailCache.loadInto(
                        imageView = thumb,
                        scope = viewLifecycleOwner.lifecycleScope,
                        chatId = item.chatId,
                        messageId = item.messageId,
                        hasThumb = true,
                        placeholderRes = R.drawable.ic_nav_cinema,
                    )
                }
                is CoreMessage -> {
                    val media = item.media
                    title.text = media?.filename?.takeIf { it.isNotBlank() }
                        ?: item.text.lineSequence().firstOrNull()?.take(60).orEmpty()
                            .ifBlank { "Video #${item.messageId}" }
                    val durSecs = media?.durationSecs ?: 0
                    if (durSecs > 0) {
                        badge.visibility = View.VISIBLE
                        badge.text = UiFormatters.formatDurationSecs(durSecs)
                    } else {
                        badge.visibility = View.GONE
                    }
                    val cw = TgPowerApp.instance.localDb.getContinueWatchingEntry(item.chatId, item.messageId)
                    if (cw != null && cw.progressPercent > 0) {
                        progress.visibility = View.VISIBLE
                        progress.progress = cw.progressPercent
                    } else {
                        progress.visibility = View.GONE
                    }
                    meta.text = if ((media?.sizeBytes ?: 0L) > 0L) {
                        UiFormatters.formatBytes(media!!.sizeBytes)
                    } else {
                        media?.kind ?: "Media"
                    }
                    ThumbnailCache.loadInto(
                        imageView = thumb,
                        scope = viewLifecycleOwner.lifecycleScope,
                        chatId = item.chatId,
                        messageId = item.messageId,
                        hasThumb = media?.hasThumb == true,
                        placeholderRes = R.drawable.ic_nav_cinema,
                    )
                }
            }
        }

        override fun onUnbindViewHolder(viewHolder: ViewHolder) = Unit
    }
}
