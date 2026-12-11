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
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.CoreApiClient
import com.tgpowersuite.app.core.CoreDialog
import com.tgpowersuite.app.core.CoreMessage
import com.tgpowersuite.app.core.CoreStreamUrl
import com.tgpowersuite.app.data.ContinueWatchingEntry
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.service.PlaybackContext
import com.tgpowersuite.app.service.StreamingForegroundService
import com.tgpowersuite.app.ui.AuthDialogs
import com.tgpowersuite.app.ui.ThemeManager
import com.tgpowersuite.app.ui.ThumbnailCache
import com.tgpowersuite.app.ui.UiFormatters
import kotlinx.coroutines.launch

class TvCinemaFragment : Fragment() {

    private lateinit var continueAdapter: ContinueAdapter
    private lateinit var libraryAdapter: CinemaAdapter

    private lateinit var btnSelectChat: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var pbLoading: ProgressBar
    private lateinit var tvContinueHeader: TextView
    private lateinit var rvContinue: RecyclerView
    private lateinit var tvLibraryHeader: TextView
    private lateinit var rvMovies: RecyclerView
    private lateinit var tvEmpty: TextView

    private var dialogs: List<CoreDialog> = emptyList()
    private var selectedDialog: CoreDialog? = null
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
            refreshContinueWatching()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return inflater.inflate(R.layout.activity_tv_cinema, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ThemeManager.applyTheme(requireActivity(), TgPowerApp.instance.credentialStore)

        btnSelectChat = view.findViewById(R.id.btnTvCinemaSelectChat)
        btnRefresh = view.findViewById(R.id.btnTvCinemaRefresh)
        pbLoading = view.findViewById(R.id.pbTvCinemaLoading)
        tvContinueHeader = view.findViewById(R.id.tvCinemaContinueHeader)
        rvContinue = view.findViewById(R.id.rvCinemaContinue)
        tvLibraryHeader = view.findViewById(R.id.tvCinemaLibraryHeader)
        rvMovies = view.findViewById(R.id.rvCinemaMovies)
        tvEmpty = view.findViewById(R.id.tvCinemaEmpty)

        continueAdapter = ContinueAdapter(mutableListOf()) { entry ->
            launchPlayback(
                playback = PlaybackContext(
                    chatId = entry.chatId,
                    messageId = entry.messageId,
                    title = entry.title.ifBlank { entry.filename },
                    filename = entry.filename,
                    knownDurationMs = entry.durationMs,
                ),
                mimeType = null,
                resumePositionMs = entry.positionMs,
            )
        }
        rvContinue.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        rvContinue.adapter = continueAdapter

        libraryAdapter = CinemaAdapter(mutableListOf()) { msg ->
            val media = msg.media ?: return@CinemaAdapter
            val existingPos = TgPowerApp.instance.localDb
                .getContinueWatchingEntry(msg.chatId, msg.messageId)?.positionMs ?: 0L
            val title = media.filename.ifBlank {
                msg.text.lineSequence().firstOrNull()?.take(60).orEmpty()
                    .ifBlank { "Video #${msg.messageId}" }
            }
            launchPlayback(
                playback = PlaybackContext(
                    chatId = msg.chatId,
                    messageId = msg.messageId,
                    title = title,
                    filename = media.filename,
                    knownDurationMs = media.durationSecs.toLong() * 1000L,
                ),
                mimeType = media.mimeType,
                resumePositionMs = existingPos,
            )
        }
        rvMovies.layoutManager = GridLayoutManager(requireContext(), 4)
        rvMovies.adapter = libraryAdapter

        btnSelectChat.setOnClickListener {
            if (dialogs.isEmpty()) {
                loadDialogsAndMedia()
                return@setOnClickListener
            }
            AuthDialogs.showChatPickerDialog(
                context = requireContext(),
                dialogs = dialogs,
                title = "Select Cinema Channel or Chat",
            ) { chosen ->
                selectedDialog = chosen
                btnSelectChat.text = "${chosen.title} ▾"
                loadMediaForDialog(chosen)
            }
        }

        btnRefresh.setOnClickListener {
            refreshContinueWatching()
            val creds = TgPowerApp.instance.credentialStore
            val active = selectedDialog
            if (creds.hasBackendLanConfig()) {
                loadDialogsAndMedia()
            } else if (active != null) {
                loadMediaForDialog(active)
            } else {
                loadDialogsAndMedia()
            }
        }

        refreshContinueWatching()
        loadDialogsAndMedia()
    }

    override fun onResume() {
        super.onResume()
        refreshContinueWatching()
    }

    private fun refreshContinueWatching() {
        val entries = TgPowerApp.instance.localDb.getContinueWatching(limit = 20)
        continueAdapter.replaceAll(entries)
        val hasContinue = entries.isNotEmpty()
        tvContinueHeader.visibility = if (hasContinue) View.VISIBLE else View.GONE
        rvContinue.visibility = if (hasContinue) View.VISIBLE else View.GONE
    }

    private fun loadDialogsAndMedia() {
        val creds = TgPowerApp.instance.credentialStore
        if (creds.hasBackendLanConfig()) {
            loadFromBackendOrCache(creds.backendLanUrl, creds.backendAuthToken)
            return
        }
        loadLocalDialogsAndMedia()
    }

    private fun loadFromBackendOrCache(lanUrl: String, token: String) {
        val db = TgPowerApp.instance.localDb
        val cached = db.getCachedLibrary(limit = 500)
        if (cached.isNotEmpty()) {
            libraryAdapter.replaceAll(cached.map { it.toCoreMessage() })
            tvLibraryHeader.text = "Media Library · LAN Cache (${cached.size})"
            tvEmpty.visibility = View.GONE
        }

        pbLoading.visibility = View.VISIBLE
        if (cached.isEmpty()) tvEmpty.visibility = View.GONE

        viewLifecycleOwner.lifecycleScope.launch {
            val res = runCatching {
                CoreApiClient.fetchLibraryFromBackend(
                    lanUrl = lanUrl,
                    token = token,
                    scope = "all",
                    category = "all",
                )
            }
            pbLoading.visibility = View.GONE
            res.onSuccess { resp ->
                db.replaceLibraryCache(resp.items, scope = "all", category = "all")
                val messages = resp.items.map { it.toCoreMessage() }
                libraryAdapter.replaceAll(messages)
                tvLibraryHeader.text = "Media Library · LAN (${messages.size})"
                btnSelectChat.text = "All Chats (LAN) ▾"
                if (messages.isEmpty()) {
                    tvEmpty.text = "No indexed media on LAN backend"
                    tvEmpty.visibility = View.VISIBLE
                } else {
                    tvEmpty.visibility = View.GONE
                }
            }.onFailure { err ->
                if (cached.isNotEmpty()) {
                    if (isAdded) {
                        Toast.makeText(
                            requireContext(),
                            "LAN offline — showing ${cached.size} cached items",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    if (isAdded) {
                        Toast.makeText(
                            requireContext(),
                            "LAN sync failed (${err.message ?: "offline"}), falling back to local core",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    loadLocalDialogsAndMedia()
                }
            }
        }
    }

    private fun loadLocalDialogsAndMedia() {
        pbLoading.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                api.getDialogs(limit = 50)
            }
            result.onSuccess { list ->
                dialogs = list
                val target = selectedDialog
                    ?: list.firstOrNull { it.kind == "channel" }
                    ?: list.firstOrNull { it.kind == "group" }
                    ?: list.firstOrNull()
                if (target != null) {
                    selectedDialog = target
                    btnSelectChat.text = "${target.title} ▾"
                    loadMediaForDialog(target)
                } else {
                    pbLoading.visibility = View.GONE
                    libraryAdapter.replaceAll(emptyList())
                    tvEmpty.text = "No channels or chats available"
                    tvEmpty.visibility = View.VISIBLE
                }
            }.onFailure { err ->
                pbLoading.visibility = View.GONE
                if (isAdded) {
                    Toast.makeText(requireContext(), err.message ?: "Failed to load chats", Toast.LENGTH_LONG).show()
                }
                if (libraryAdapter.itemCount == 0) {
                    tvEmpty.text = err.message ?: "Unable to connect to MTProto core"
                    tvEmpty.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun loadMediaForDialog(dialog: CoreDialog) {
        pbLoading.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE
        tvLibraryHeader.text = "Media Library · ${dialog.title}"
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                val videos = api.getMessages(
                    chatId = dialog.chatId,
                    limit = 40,
                    offsetId = 0L,
                    filter = "video",
                ).filter { it.media != null }
                if (videos.isNotEmpty()) {
                    videos
                } else {
                    api.getMessages(
                        chatId = dialog.chatId,
                        limit = 40,
                        offsetId = 0L,
                        filter = "media",
                    ).filter { it.media != null }
                }
            }
            pbLoading.visibility = View.GONE
            result.onSuccess { media ->
                libraryAdapter.replaceAll(media)
                tvEmpty.visibility = if (media.isEmpty()) View.VISIBLE else View.GONE
                if (media.isEmpty()) {
                    tvEmpty.text = "No streamable media in ${dialog.title}"
                }
            }.onFailure { err ->
                if (isAdded) {
                    Toast.makeText(requireContext(), err.message ?: "Failed to load media", Toast.LENGTH_LONG).show()
                }
                if (libraryAdapter.itemCount == 0) {
                    tvEmpty.text = err.message ?: "Failed to load media"
                    tvEmpty.visibility = View.VISIBLE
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

    private inner class ContinueAdapter(
        private val items: MutableList<ContinueWatchingEntry>,
        private val onClick: (ContinueWatchingEntry) -> Unit,
    ) : RecyclerView.Adapter<ContinueAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.ivTvCinemaThumb)
            val badge: TextView = view.findViewById(R.id.tvTvCinemaBadge)
            val progress: ProgressBar = view.findViewById(R.id.pbTvCinemaProgress)
            val title: TextView = view.findViewById(R.id.tvTvCinemaTitle)
            val meta: TextView = view.findViewById(R.id.tvTvCinemaMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_tv_cinema_card, parent, false)
            view.layoutParams = RecyclerView.LayoutParams(
                (240 * parent.context.resources.displayMetrics.density).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                val margin = (8 * parent.context.resources.displayMetrics.density).toInt()
                setMargins(margin, margin, margin, margin)
            }
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.title.text = item.title.ifBlank { item.filename }
            holder.badge.visibility = View.VISIBLE
            holder.badge.text = "Resume"
            holder.progress.visibility = View.VISIBLE
            holder.progress.progress = item.progressPercent
            val posText = UiFormatters.formatDurationMs(item.positionMs)
            val durText = if (item.durationMs > 0L) UiFormatters.formatDurationMs(item.durationMs) else ""
            holder.meta.text = if (durText.isNotEmpty()) "$posText / $durText" else posText
            ThumbnailCache.loadInto(
                imageView = holder.thumb,
                scope = viewLifecycleOwner.lifecycleScope,
                chatId = item.chatId,
                messageId = item.messageId,
                hasThumb = true,
                placeholderRes = R.drawable.ic_nav_cinema,
            )
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        fun replaceAll(next: List<ContinueWatchingEntry>) {
            items.clear()
            items.addAll(next)
            notifyDataSetChanged()
        }
    }

    private inner class CinemaAdapter(
        private val items: MutableList<CoreMessage>,
        private val onClick: (CoreMessage) -> Unit,
    ) : RecyclerView.Adapter<CinemaAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.ivTvCinemaThumb)
            val badge: TextView = view.findViewById(R.id.tvTvCinemaBadge)
            val progress: ProgressBar = view.findViewById(R.id.pbTvCinemaProgress)
            val title: TextView = view.findViewById(R.id.tvTvCinemaTitle)
            val meta: TextView = view.findViewById(R.id.tvTvCinemaMeta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_tv_cinema_card, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val msg = items[position]
            val media = msg.media
            val displayTitle = media?.filename?.takeIf { it.isNotBlank() }
                ?: msg.text.lineSequence().firstOrNull()?.take(60).orEmpty()
                    .ifBlank { "Video #${msg.messageId}" }
            holder.title.text = displayTitle

            val durSecs = media?.durationSecs ?: 0
            if (durSecs > 0) {
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = UiFormatters.formatDurationSecs(durSecs)
            } else {
                holder.badge.visibility = View.GONE
            }

            val cw = TgPowerApp.instance.localDb.getContinueWatchingEntry(msg.chatId, msg.messageId)
            if (cw != null && cw.progressPercent > 0) {
                holder.progress.visibility = View.VISIBLE
                holder.progress.progress = cw.progressPercent
            } else {
                holder.progress.visibility = View.GONE
            }

            val sizeText = if ((media?.sizeBytes ?: 0L) > 0L) {
                UiFormatters.formatBytes(media!!.sizeBytes)
            } else {
                media?.kind ?: "Media"
            }
            val resText = if ((media?.width ?: 0) > 0 && (media?.height ?: 0) > 0) {
                "${media!!.width}×${media.height}"
            } else {
                null
            }
            holder.meta.text = listOfNotNull(sizeText, resText).joinToString(" · ")

            ThumbnailCache.loadInto(
                imageView = holder.thumb,
                scope = viewLifecycleOwner.lifecycleScope,
                chatId = msg.chatId,
                messageId = msg.messageId,
                hasThumb = media?.hasThumb == true,
                placeholderRes = R.drawable.ic_nav_cinema,
            )

            holder.itemView.setOnClickListener { onClick(msg) }
        }

        override fun getItemCount(): Int = items.size

        fun replaceAll(next: List<CoreMessage>) {
            items.clear()
            items.addAll(next)
            notifyDataSetChanged()
        }
    }
}
