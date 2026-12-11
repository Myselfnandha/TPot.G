package com.tgpowersuite.app.tv.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.CoreDialog
import com.tgpowersuite.app.data.LocalDbHelper
import com.tgpowersuite.app.data.SnifferDetection
import com.tgpowersuite.app.data.WatchlistRule
import com.tgpowersuite.app.service.ExternalPlayerLauncher
import com.tgpowersuite.app.service.PlaybackContext
import com.tgpowersuite.app.service.SnifferWatchlistWorker
import com.tgpowersuite.app.service.StreamingForegroundService
import com.tgpowersuite.app.ui.AuthDialogs
import com.tgpowersuite.app.ui.SnifferGroupingHelper
import com.tgpowersuite.app.ui.ThemeManager
import com.tgpowersuite.app.ui.UiFormatters
import kotlinx.coroutines.launch

sealed class TvOccurRow {
    data class ShowHeader(
        val showTitle: String,
        val summary: String,
        val watchedBadge: String,
    ) : TvOccurRow()

    data class EpisodeCard(val detection: SnifferDetection) : TvOccurRow()
}

class TvSnifferFragment : Fragment() {

    private lateinit var ruleAdapter: RuleAdapter
    private lateinit var occurAdapter: OccurAdapter
    private var pendingPlayback: PlaybackContext? = null

    private val externalPlayerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val playback = pendingPlayback
        pendingPlayback = null
        StreamingForegroundService.stopStreamingSession(requireContext())
        if (playback != null) {
            val saved = ExternalPlayerLauncher.extractAndSavePlaybackResult(
                db = TgPowerApp.instance.localDb,
                data = result.data,
                playback = playback,
            )
            if (saved != null) {
                refreshFromDb()
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return inflater.inflate(R.layout.activity_tv_sniffer, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Apply TV theme
        ThemeManager.applyTheme(requireActivity(), TgPowerApp.instance.credentialStore)

        // Rules list
        val rulesRv = view.findViewById<RecyclerView>(R.id.watchlistRulesList)
        rulesRv.layoutManager = LinearLayoutManager(requireContext())
        ruleAdapter = RuleAdapter(mutableListOf())
        rulesRv.adapter = ruleAdapter

        // Grouped occurrence / episode feed
        val occurRv = view.findViewById<RecyclerView>(R.id.occurrenceFeed)
        occurRv.layoutManager = LinearLayoutManager(requireContext())
        occurAdapter = OccurAdapter(mutableListOf())
        occurRv.adapter = occurAdapter

        // Background sniffer toggle
        val creds = TgPowerApp.instance.credentialStore
        val bgToggle = view.findViewById<MaterialButton>(R.id.bgSnifferToggle)
        val tvLiveBadge = view.findViewById<TextView>(R.id.snifferLiveBadge)
        val tvStatus = view.findViewById<TextView>(R.id.snifferStatusPill)
        var bgOn = creds.snifferPollingEnabled
        bgToggle.text = if (bgOn) "Live" else "Paused"
        tvLiveBadge.text = if (bgOn) "Live" else "Paused"
        bgToggle.setOnClickListener {
            bgOn = !bgOn
            bgToggle.text = if (bgOn) "Live" else "Paused"
            tvLiveBadge.text = if (bgOn) "Live" else "Paused"
            creds.snifferPollingEnabled = bgOn
            if (!bgOn) {
                SnifferWatchlistWorker.cancel(requireContext())
                tvStatus.text = "Paused · Manual only"
            } else {
                val mins = creds.snifferIntervalMins.takeIf { it > 0 } ?: 15
                creds.snifferIntervalMins = mins
                SnifferWatchlistWorker.schedulePeriodic(requireContext(), mins)
                tvStatus.text = "Polling every ${mins}m"
            }
        }

        // Poll mode group
        val pollGroup = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleSnifferPollMode)
        pollGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val mins = when (checkedId) {
                R.id.btnPoll5m -> 5
                R.id.btnPoll15m -> 15
                R.id.btnPoll1h -> 60
                else -> 0
            }
            creds.snifferIntervalMins = mins
            creds.snifferPollingEnabled = mins > 0
            bgOn = mins > 0
            bgToggle.text = if (bgOn) "Live" else "Paused"
            tvLiveBadge.text = if (bgOn) "Live" else "Paused"
            if (mins > 0) {
                SnifferWatchlistWorker.schedulePeriodic(requireContext(), mins)
                tvStatus.text = "Polling every ${mins}m"
            } else {
                SnifferWatchlistWorker.cancel(requireContext())
                tvStatus.text = "Manual · Ready"
            }
        }

        // Auto-queue / Notify toggles (persisted in SharedPreferences)
        val snifferPrefs = requireContext().getSharedPreferences(PREFS_SNIFFER, Context.MODE_PRIVATE)
        val autoQueue = view.findViewById<MaterialButton>(R.id.autoQueueToggle)
        val notifyOccur = view.findViewById<MaterialButton>(R.id.notifyOccurToggle)
        var autoQueueOn = snifferPrefs.getBoolean(KEY_AUTO_QUEUE, false)
        var notifyOccurOn = snifferPrefs.getBoolean(KEY_NOTIFY_OCCUR, true)

        fun renderTogglePill(btn: MaterialButton, enabled: Boolean) {
            btn.text = if (enabled) "On" else "Off"
            val bg = ContextCompat.getColor(
                requireContext(),
                if (enabled) R.color.tv_accent_primary else R.color.tv_surface_variant,
            )
            val fg = ContextCompat.getColor(
                requireContext(),
                if (enabled) R.color.tv_on_accent_primary else R.color.tv_text_secondary,
            )
            btn.backgroundTintList = ColorStateList.valueOf(bg)
            btn.setTextColor(fg)
        }

        renderTogglePill(autoQueue, autoQueueOn)
        renderTogglePill(notifyOccur, notifyOccurOn)

        autoQueue.setOnClickListener {
            autoQueueOn = !autoQueueOn
            snifferPrefs.edit().putBoolean(KEY_AUTO_QUEUE, autoQueueOn).apply()
            renderTogglePill(autoQueue, autoQueueOn)
        }
        notifyOccur.setOnClickListener {
            notifyOccurOn = !notifyOccurOn
            snifferPrefs.edit().putBoolean(KEY_NOTIFY_OCCUR, notifyOccurOn).apply()
            renderTogglePill(notifyOccur, notifyOccurOn)
        }

        // Create Watchlist Rule dialog
        view.findViewById<MaterialButton>(R.id.btnTvCreateRule).setOnClickListener {
            showWatchlistRuleDialog(existing = null)
        }

        // Queue All unwatched detections
        view.findViewById<MaterialButton>(R.id.addRuleBtn).setOnClickListener {
            val unwatched = TgPowerApp.instance.localDb.getSnifferDetections(limit = 50, unwatchedOnly = true)
            if (unwatched.isEmpty()) {
                Toast.makeText(requireContext(), "No unwatched episodes to queue", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            unwatched.forEach { downloadDetection(it) }
            Toast.makeText(requireContext(), "Queued ${unwatched.size} download(s)", Toast.LENGTH_SHORT).show()
        }

        // Scan now
        view.findViewById<MaterialButton>(R.id.scanNowBtn).setOnClickListener {
            val rules = TgPowerApp.instance.localDb.getWatchlistRules(enabledOnly = true)
            if (rules.isEmpty()) {
                Toast.makeText(requireContext(), "Add and enable a watchlist rule first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            SnifferWatchlistWorker.runNow(requireContext())
            tvStatus.text = "Scanning ${rules.size} rule(s)..."
            view.postDelayed({
                if (isAdded) refreshFromDb()
            }, 1500)
        }

        refreshFromDb()
    }

    override fun onResume() {
        super.onResume()
        refreshFromDb()
    }

    private fun refreshFromDb() {
        val db = TgPowerApp.instance.localDb
        val rules = db.getWatchlistRules(enabledOnly = false)
        val detections = db.getSnifferDetections(limit = 100, unwatchedOnly = false)

        ruleAdapter.replaceAll(rules)

        val rows = mutableListOf<TvOccurRow>()
        val grouped = SnifferGroupingHelper.groupByTrackedShow(rules, detections)
        for (group in grouped) {
            rows += TvOccurRow.ShowHeader(
                showTitle = "${group.showTitle} (${group.summary})",
                summary = group.summary,
                watchedBadge = group.watchedBadge,
            )
            group.detections.forEach { rows += TvOccurRow.EpisodeCard(it) }
        }
        occurAdapter.replaceAll(rows)

        view?.findViewById<TextView>(R.id.snifferStatusPill)?.text =
            "Watchlist · ${rules.size} rules · ${detections.count { !it.watched }} new"
    }

    private fun launchDetection(det: SnifferDetection, forcePackage: String? = null) {
        val ctx = requireContext()
        val db = TgPowerApp.instance.localDb
        val existingPos = db.getContinueWatchingEntry(det.chatId, det.messageId)?.positionMs ?: 0L
        val filename = det.filename.ifBlank { det.title }
        val title = det.title.ifBlank { filename }
        val playback = PlaybackContext(
            chatId = det.chatId,
            messageId = det.messageId,
            title = title,
            filename = filename,
        )
        Toast.makeText(ctx, "Preparing stream...", Toast.LENGTH_SHORT).show()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                api.getStreamUrl(
                    chatId = det.chatId,
                    messageId = det.messageId,
                    filename = filename.ifBlank { null },
                )
            }.onSuccess { streamInfo ->
                pendingPlayback = playback
                val targetPkg = forcePackage ?: UiFormatters.resolvePreferredPlayerPackage(
                    ctx,
                    TgPowerApp.instance.credentialStore.preferredPlayerPackage,
                )
                ExternalPlayerLauncher.launchForResult(
                    context = ctx,
                    launcher = externalPlayerLauncher,
                    streamUrl = streamInfo.url,
                    playback = playback,
                    mimeType = ExternalPlayerLauncher.resolveMimeType(filename, streamInfo.mimeType),
                    resumePositionMs = existingPos,
                    targetPackage = targetPkg,
                ).onFailure { err ->
                    pendingPlayback = null
                    StreamingForegroundService.stopStreamingSession(ctx)
                    Toast.makeText(ctx, err.message ?: "No player found", Toast.LENGTH_LONG).show()
                }
            }.onFailure { err ->
                Toast.makeText(ctx, err.message ?: "Failed to stream", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun saveDetection(det: SnifferDetection) {
        viewLifecycleOwner.lifecycleScope.launch {
            val dialogs = runCatching {
                val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                api.getDialogs(limit = 50)
            }.getOrDefault(emptyList())
            SnifferGroupingHelper.saveDetection(det, dialogs)
                .onSuccess { msg ->
                    if (isAdded) Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    if (isAdded) Toast.makeText(requireContext(), err.message ?: "Save failed", Toast.LENGTH_LONG).show()
                }
        }
    }

    private fun downloadDetection(det: SnifferDetection) {
        val filename = det.filename.ifBlank { "${det.title}.bin" }
        StreamingForegroundService.enqueueDownload(
            context = requireContext(),
            chatId = det.chatId,
            messageId = det.messageId,
            filename = filename,
            mimeType = ExternalPlayerLauncher.resolveMimeType(filename, null),
            sizeBytes = det.sizeBytes,
        )
        Toast.makeText(requireContext(), "Queued download: $filename", Toast.LENGTH_SHORT).show()
    }

    private inner class RuleAdapter(private var items: MutableList<WatchlistRule>) :
        RecyclerView.Adapter<RuleAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvSnifferRuleTitle)
            val badge: TextView = view.findViewById(R.id.tvSnifferRuleBadge)
            val pattern: TextView = view.findViewById(R.id.tvSnifferRulePattern)
            val btnToggle: MaterialButton = view.findViewById(R.id.btnSnifferToggleRule)
            val btnDelete: MaterialButton = view.findViewById(R.id.btnSnifferDeleteRule)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_tv_sniffer_rule, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.title.text = item.chatTitle
            holder.badge.text = if (item.lastWatchedEpisode > 0) {
                "S%02dE%02d".format(item.lastWatchedSeason, item.lastWatchedEpisode)
            } else if (item.enabled) {
                "Active"
            } else {
                "Paused"
            }
            holder.pattern.text = "Pattern: ${item.pattern}"
            holder.btnToggle.text = if (!item.enabled) "▸" else "❚❚"
            holder.btnToggle.setOnClickListener {
                TgPowerApp.instance.localDb.setWatchlistRuleEnabled(item.id, !item.enabled)
                refreshFromDb()
            }
            holder.btnDelete.setOnClickListener {
                TgPowerApp.instance.localDb.deleteWatchlistRule(item.id)
                refreshFromDb()
            }
            holder.itemView.setOnClickListener {
                showWatchlistRuleDialog(existing = item)
            }
        }

        override fun getItemCount(): Int = items.size

        fun replaceAll(next: List<WatchlistRule>) {
            items.clear()
            items.addAll(next)
            notifyDataSetChanged()
        }
    }

    private inner class OccurAdapter(private var items: MutableList<TvOccurRow>) :
        RecyclerView.Adapter<OccurAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val groupHeader: View = view.findViewById(R.id.tvShowGroupHeader)
            val groupTitle: TextView = view.findViewById(R.id.tvGroupShowTitle)
            val groupBadge: TextView = view.findViewById(R.id.tvGroupWatchedBadge)
            val episodeCard: View = view.findViewById(R.id.tvEpisodeCard)
            val title: TextView = view.findViewById(R.id.tvOccurrenceTitle)
            val meta: TextView = view.findViewById(R.id.tvOccurrenceMeta)
            val status: TextView = view.findViewById(R.id.tvOccurrenceStatus)
            val btnPlay: MaterialButton = view.findViewById(R.id.btnTvPlay)
            val btnVlc: MaterialButton = view.findViewById(R.id.btnTvVlc)
            val btnSave: MaterialButton = view.findViewById(R.id.btnTvSave)
            val btnDownload: MaterialButton = view.findViewById(R.id.btnTvDownload)
            val btnWatched: MaterialButton = view.findViewById(R.id.btnTvWatched)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_tv_occurrence, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            when (val row = items[position]) {
                is TvOccurRow.ShowHeader -> {
                    holder.groupHeader.visibility = View.VISIBLE
                    holder.episodeCard.visibility = View.GONE
                    holder.groupTitle.text = row.showTitle
                    holder.groupBadge.text = row.watchedBadge
                }
                is TvOccurRow.EpisodeCard -> {
                    val det = row.detection
                    holder.groupHeader.visibility = View.GONE
                    holder.episodeCard.visibility = View.VISIBLE
                    holder.title.text = det.title.ifBlank { det.filename }

                    val parsed = LocalDbHelper.parseEpisodeInfo(det.filename.ifBlank { det.title }, det.title)
                    val quality = SnifferGroupingHelper.extractQualityLabel(det.filename, det.title)
                    val size = if (det.sizeBytes > 0L) UiFormatters.formatBytes(det.sizeBytes) else "Media"
                    holder.meta.text = listOfNotNull(parsed?.episodeLabel, quality, size).joinToString(" · ")
                    holder.status.text = if (det.watched) "WATCHED" else "NEW"
                    holder.btnWatched.text = if (det.watched) "Unwatched" else "Watched"

                    holder.btnPlay.setOnClickListener { launchDetection(det, forcePackage = null) }
                    holder.btnVlc.setOnClickListener {
                        launchDetection(det, forcePackage = ExternalPlayerLauncher.PKG_VLC)
                    }
                    holder.btnSave.setOnClickListener { saveDetection(det) }
                    holder.btnDownload.setOnClickListener { downloadDetection(det) }
                    holder.btnWatched.setOnClickListener {
                        TgPowerApp.instance.localDb.markDetectionWatched(det.id, !det.watched)
                        refreshFromDb()
                    }
                }
            }
        }

        override fun getItemCount(): Int = items.size

        fun replaceAll(next: List<TvOccurRow>) {
            items.clear()
            items.addAll(next)
            notifyDataSetChanged()
        }
    }

    private fun showWatchlistRuleDialog(existing: WatchlistRule?) {
        val ctx = requireContext()
        val dialogView = LayoutInflater.from(ctx).inflate(R.layout.dialog_tv_watchlist_rule, null)
        val btnPickChat = dialogView.findViewById<MaterialButton>(R.id.btnTvRulePickChat)
        val etPattern = dialogView.findViewById<TextInputEditText>(R.id.etTvRulePattern)
        val swEnabled = dialogView.findViewById<MaterialSwitch>(R.id.swTvRuleEnabled)
        val tvError = dialogView.findViewById<TextView>(R.id.tvTvRuleDialogError)

        var chosenChatId: Long = existing?.chatId ?: 0L
        var chosenChatTitle: String = existing?.chatTitle ?: ""
        var cachedDialogs: List<CoreDialog> = emptyList()

        if (existing != null) {
            btnPickChat.text = "${existing.chatTitle} ▾"
            etPattern.setText(existing.pattern)
            swEnabled.isChecked = existing.enabled
        }

        viewLifecycleOwner.lifecycleScope.launch {
            cachedDialogs = runCatching {
                val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrThrow()
                api.getDialogs(limit = 50)
            }.getOrDefault(emptyList())
            if (existing == null && chosenChatId == 0L && cachedDialogs.isNotEmpty()) {
                val first = cachedDialogs.firstOrNull { it.kind == "channel" } ?: cachedDialogs.first()
                chosenChatId = first.chatId
                chosenChatTitle = first.title
                btnPickChat.text = "${first.title} ▾"
            }
        }

        btnPickChat.setOnClickListener {
            if (cachedDialogs.isEmpty()) {
                Toast.makeText(ctx, "Loading chats from core...", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AuthDialogs.showChatPickerDialog(
                context = ctx,
                dialogs = cachedDialogs,
                title = "Select Watchlist Channel / Chat",
            ) { chosen ->
                chosenChatId = chosen.chatId
                chosenChatTitle = chosen.title
                btnPickChat.text = "${chosen.title} ▾"
            }
        }

        val dialog = MaterialAlertDialogBuilder(ctx, R.style.ThemeOverlay_TGPowerSuite_AlertDialog)
            .setTitle(if (existing == null) "Add Watchlist Rule" else "Edit Watchlist Rule")
            .setView(dialogView)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(if (existing == null) "Create Rule" else "Save Changes", null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val pattern = etPattern.text?.toString()?.trim().orEmpty()
                if (chosenChatId == 0L || chosenChatTitle.isBlank()) {
                    tvError.visibility = View.VISIBLE
                    tvError.text = "Select a target channel or chat first."
                    return@setOnClickListener
                }
                if (pattern.isBlank()) {
                    tvError.visibility = View.VISIBLE
                    tvError.text = "Enter a match pattern (e.g. 2160p|S01)."
                    return@setOnClickListener
                }
                tvError.visibility = View.GONE
                val db = TgPowerApp.instance.localDb
                if (existing != null) {
                    db.deleteWatchlistRule(existing.id)
                    db.insertWatchlistRule(
                        chatId = chosenChatId,
                        chatTitle = chosenChatTitle,
                        pattern = pattern,
                        enabled = swEnabled.isChecked,
                        lastSeenMsgId = existing.lastSeenMsgId,
                    )
                } else {
                    db.insertWatchlistRule(
                        chatId = chosenChatId,
                        chatTitle = chosenChatTitle,
                        pattern = pattern,
                        enabled = swEnabled.isChecked,
                    )
                }
                refreshFromDb()
                dialog.dismiss()
                Toast.makeText(
                    ctx,
                    if (existing == null) "Rule added for $chosenChatTitle" else "Rule updated for $chosenChatTitle",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        dialog.show()
        btnPickChat.requestFocus()
    }

    private companion object {
        const val PREFS_SNIFFER = "tg_sniffer_prefs"
        const val KEY_AUTO_QUEUE = "sniffer_auto_queue"
        const val KEY_NOTIFY_OCCUR = "sniffer_notify_occur"
    }
}
