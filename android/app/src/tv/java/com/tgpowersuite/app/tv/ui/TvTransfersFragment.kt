package com.tgpowersuite.app.tv.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.textfield.TextInputEditText
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.ui.ThemeManager

data class TvTransferItem(
    val title: String,
    val subtitle: String,
    val status: String,
    val direction: String, // "download" | "upload"
    val progress: Float, // 0-1
)

class TvTransfersFragment : Fragment() {

    private lateinit var adapter: TransferAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        return inflater.inflate(R.layout.activity_tv_transfers, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Apply TV theme
        ThemeManager.applyTheme(requireActivity(), TgPowerApp.instance.credentialStore)

        val rv = view.findViewById<RecyclerView>(R.id.rvTransfers)
        rv.layoutManager = LinearLayoutManager(requireContext())
        adapter = TransferAdapter(seedItems().toMutableList())
        rv.adapter = adapter

        // Direction toggle
        val toggle = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleTransferMode)
        val uploadPanel = view.findViewById<View>(R.id.panelTransferUpload)
        val downloadPanel = view.findViewById<View>(R.id.panelTransferDownload)
        val btnUpload = view.findViewById<MaterialButton>(R.id.btnTransferModeUpload)
        val btnDownload = view.findViewById<MaterialButton>(R.id.btnTransferModeDownload)

        toggle.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) {
                val isUpload = toggle.checkedButtonId == R.id.btnTransferModeUpload
                uploadPanel.visibility = if (isUpload) View.VISIBLE else View.GONE
                downloadPanel.visibility = if (isUpload) View.GONE else View.VISIBLE
                btnUpload.isEnabled = !isUpload
                btnDownload.isEnabled = isUpload
            }
        }
        btnUpload.isEnabled = true
        btnDownload.isEnabled = false

        // Filter chips
        val chipGroup = view.findViewById<ChipGroup>(R.id.chipGroupTransferFilters)
        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: View.NO_ID
            val filter = when (checkedId) {
                R.id.chipFilterDownload -> "download"
                R.id.chipFilterUpload -> "upload"
                R.id.chipFilterDone -> "done"
                R.id.chipFilterFailed -> "failed"
                else -> null
            }
            adapter.filter = filter
        }

        // Bulk actions
        val btnPauseAll = view.findViewById<MaterialButton>(R.id.btnPauseAll)
        val btnClearHistory = view.findViewById<MaterialButton>(R.id.btnClearHistory)
        btnPauseAll.setOnClickListener { adapter.togglePauseAll() }
        btnClearHistory.setOnClickListener { adapter.clearDone() }

        // Upload actions
        view.findViewById<MaterialButton>(R.id.btnPickSingleFile).setOnClickListener {
            // TODO: open file picker
        }
        view.findViewById<MaterialButton>(R.id.btnPickMultipleFiles).setOnClickListener {
            // TODO: open multi file picker
        }
        view.findViewById<MaterialButton>(R.id.btnQueueDownload).setOnClickListener {
            val input = view.findViewById<TextInputEditText>(R.id.etDownloadLink)
            val text = input.text.toString().trim()
            if (text.isNotEmpty()) {
                val name = text.substringAfterLast('/').takeIf { it.isNotEmpty() } ?: "Criterion_4K_Stream.mkv"
                adapter.prepend(TvTransferItem(name, "0.2 / 4.8 GB · 22.0 MB/s", "↓ Download · @alex_media", "download", 0.05f))
                input.text?.clear()
            }
        }
    }

    private fun seedItems(): List<TvTransferItem> {
        return listOf(
            TvTransferItem("Dune_Part_Two_2160p.mkv", "12.4 / 18.9 GB · 28.4 MB/s", "↓ Download · @alex_media", "download", 0.66f),
            TvTransferItem("Project_Assets_v4.tar.zst", "1.8 / 4.2 GB · 14.4 MB/s", "↑ Upload · @work_ops", "upload", 0.43f),
            TvTransferItem("Solaris_4K_HDR.mkv", "DC5 reset · 6.2 / 24.1 GB", "↓ Download · Failed", "download", 0.26f),
            TvTransferItem("Fallen_Angels_1080p.mkv", "↓ Download · 8.6 GB · 11:14", "Done", "download", 1.0f),
        )
    }

    private inner class TransferAdapter(private var items: MutableList<TvTransferItem>) :
        RecyclerView.Adapter<TransferAdapter.ViewHolder>() {

        var filter: String? = null

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvTransferTitle)
            val subtitle: TextView = view.findViewById(R.id.tvTransferSubtitle)
            val status: TextView = view.findViewById(R.id.tvTransferStatus)
            val btnUp: MaterialButton = view.findViewById(R.id.btnTransferMoveUp)
            val btnPause: MaterialButton = view.findViewById(R.id.btnTransferPause)
            val btnCancel: MaterialButton = view.findViewById(R.id.btnTransferCancel)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_tv_transfer, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.subtitle.text = item.subtitle
            holder.status.text = item.status
            holder.status.setBackgroundResource(
                when {
                    item.status.contains("Done", ignoreCase = true) -> R.drawable.tv_status_pill
                    item.status.contains("Failed", ignoreCase = true) -> R.drawable.tv_status_pill
                    else -> R.drawable.tv_status_pill
                }
            )

            holder.btnUp.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos > 0) {
                    val item = items.removeAt(pos)
                    items.add(pos - 1, item)
                    notifyItemMoved(pos, pos - 1)
                }
            }

            var paused = item.status.contains("Paused", ignoreCase = true)
            holder.btnPause.text = if (paused) "▸" else "❚❚"
            holder.btnPause.setOnClickListener {
                paused = !paused
                holder.btnPause.text = if (paused) "▸" else "❚❚"
                items[position] = item.copy(
                    status = if (paused) item.status.replace("Download", "Paused").replace("Upload", "Paused")
                        else item.status.replace("Paused", "Download").replace("Paused", "Upload")
                )
                notifyItemChanged(position)
            }

            holder.btnCancel.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    items.removeAt(pos)
                    notifyItemRemoved(pos)
                }
            }
        }

        override fun getItemCount(): Int = items.count { filter == null || it.direction == filter || it.status.lowercase().contains(filter ?: "") }

        fun togglePauseAll() {
            items = items.map {
                val nextStatus = if (it.status.contains("Paused", ignoreCase = true)) {
                    it.status.replace("Paused", "Download")
                } else {
                    it.status.replace("Download", "Paused").replace("Upload", "Paused")
                }
                it.copy(status = nextStatus)
            }.toMutableList()
            notifyDataSetChanged()
        }

        fun clearDone() {
            val before = items.size
            items.removeAll { it.status.contains("Done", ignoreCase = true) }
            if (items.size < before) notifyDataSetChanged()
        }

        fun prepend(item: TvTransferItem) {
            items.add(0, item)
            notifyItemInserted(0)
        }
    }
}
