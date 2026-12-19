package com.tgpowersuite.app.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tgpowersuite.app.tv.ui.components.TvActionButton
import com.tgpowersuite.app.tv.ui.components.TvBadge
import com.tgpowersuite.app.tv.ui.components.TvDpadTextField
import com.tgpowersuite.app.tv.ui.components.TvFocusPill
import com.tgpowersuite.app.tv.ui.components.TvIconButton
import com.tgpowersuite.app.tv.ui.components.TvPrimaryButton
import com.tgpowersuite.app.tv.ui.components.TvSecondaryButton
import com.tgpowersuite.app.tv.ui.components.TvSurfaceCard
import com.tgpowersuite.app.tv.ui.models.TvDetectionItem
import com.tgpowersuite.app.tv.ui.models.TvFormatters
import com.tgpowersuite.app.tv.ui.models.TvHistoryItem
import com.tgpowersuite.app.tv.ui.models.TvTransferItem
import com.tgpowersuite.app.tv.ui.models.TvWatchlistItem
import com.tgpowersuite.app.tv.ui.theme.LocalTPotPalette
import com.tgpowersuite.app.tv.ui.theme.TvTokens
import java.util.Locale

enum class TvDashboardSubTab(val label: String) {
    SNIFFER("Sniffer"),
    HISTORY("History"),
}

private enum class TvHistoryFilter(val label: String) {
    ALL("All Transfers"),
    COMPLETED("Completed"),
    FAILED("Failed"),
}

@Composable
fun TvDashboardContent(
    rules: List<TvWatchlistItem>,
    detections: List<TvDetectionItem>,
    historyItems: List<TvHistoryItem>,
    onScanSniffer: () -> Unit,
    onAddRule: (String) -> Unit,
    onToggleRule: (TvWatchlistItem) -> Unit,
    onDeleteRule: (TvWatchlistItem) -> Unit,
    onRefreshHistory: () -> Unit,
) {
    val p = LocalTPotPalette.current
    var subTab by remember { mutableStateOf(TvDashboardSubTab.SNIFFER) }
    val failedCount = remember(historyItems) { historyItems.count { it.status.equals("failed", true) } }

    Column(modifier = Modifier.fillMaxSize().background(p.bgRoot)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(p.bgSurface.copy(alpha = 0.85f))
                .padding(horizontal = TvTokens.ScreenPadding, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvFocusPill(label = TvDashboardSubTab.SNIFFER.label, icon = Icons.Rounded.Radio, selected = subTab == TvDashboardSubTab.SNIFFER, onClick = { subTab = TvDashboardSubTab.SNIFFER })
            TvFocusPill(
                label = TvDashboardSubTab.HISTORY.label,
                icon = Icons.Rounded.History,
                selected = subTab == TvDashboardSubTab.HISTORY,
                failedCount = failedCount,
                onClick = { subTab = TvDashboardSubTab.HISTORY },
            )
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(p.borderSubtle.copy(alpha = 0.7f)))

        Box(modifier = Modifier.weight(1f).fillMaxWidth().padding(TvTokens.ScreenPadding)) {
            when (subTab) {
                TvDashboardSubTab.SNIFFER -> SnifferTabContent(rules, detections, onScanSniffer, onAddRule, onToggleRule, onDeleteRule)
                TvDashboardSubTab.HISTORY -> HistoryTabContent(historyItems, onRefreshHistory)
            }
        }
    }
}

@Composable
private fun SnifferTabContent(
    rules: List<TvWatchlistItem>,
    detections: List<TvDetectionItem>,
    onScanSniffer: () -> Unit,
    onAddRule: (String) -> Unit,
    onToggleRule: (TvWatchlistItem) -> Unit,
    onDeleteRule: (TvWatchlistItem) -> Unit,
) {
    val p = LocalTPotPalette.current
    var keywordInput by remember { mutableStateOf("") }
    var showTrackDialog by remember { mutableStateOf(false) }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
        item {
            TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Channel Sniffer & Auto-Catch Engine", color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            TvBadge("Listening", p.accentDim, p.accentBright)
                        }
                        TvPrimaryButton(label = "Scan Now", icon = Icons.Rounded.Refresh, onClick = onScanSniffer, compact = true)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        TvDpadTextField(value = keywordInput, onValueChange = { keywordInput = it }, label = "Add watched @channel or show keyword", modifier = Modifier.weight(1f))
                        TvPrimaryButton(
                            label = "Add",
                            icon = Icons.Rounded.Add,
                            enabled = keywordInput.trim().isNotEmpty(),
                            onClick = {
                                val kw = keywordInput.trim()
                                if (kw.isNotEmpty()) {
                                    onAddRule(kw)
                                    keywordInput = ""
                                }
                            },
                        )
                    }
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Auto Watch Series (${rules.size})", color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                TvPrimaryButton(label = "Track Show", icon = Icons.Rounded.Add, onClick = { showTrackDialog = true }, compact = true)
            }
        }

        items(rules, key = { "rule_${it.id}" }) { rule ->
            TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(rule.pattern, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            TvBadge("S%02dE%02d+".format(rule.lastSeason, rule.lastEpisode), p.accentDim, p.accentBright)
                            TvBadge(if (rule.enabled) "Active" else "Paused", if (rule.enabled) p.accent else p.bgSurfaceAlt, if (rule.enabled) p.onAccent else p.textSecondary)
                        }
                        Text("${rule.chatTitle} · Last watched: S%02dE%02d".format(rule.lastSeason, rule.lastEpisode), color = p.textSecondary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                    TvSecondaryButton(label = if (rule.enabled) "Pause" else "Resume", icon = if (rule.enabled) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, onClick = { onToggleRule(rule) }, compact = true)
                    TvSecondaryButton(label = "Delete", icon = Icons.Rounded.Delete, onClick = { onDeleteRule(rule) }, compact = true, accentColor = p.danger)
                }
            }
        }

        item { Text("Detected Episodes (${detections.size})", color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) }

        items(detections, key = { "det_${it.id}" }) { det ->
            TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TvBadge(det.title.ifBlank { "#${det.id}" }, p.accentDim, p.accentBright)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(det.filename, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(TvFormatters.formatBytes(det.sizeBytes), color = p.textMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                    TvBadge(if (det.watched) "Watched" else "New", if (det.watched) p.bgSurfaceAlt else p.accent, if (det.watched) p.textSecondary else p.onAccent)
                }
            }
        }
    }

    if (showTrackDialog) {
        var showName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTrackDialog = false },
            containerColor = p.bgSurface,
            titleContentColor = p.textPrimary,
            title = { Text("Track New Series", fontWeight = FontWeight.Bold) },
            text = { TvDpadTextField(value = showName, onValueChange = { showName = it }, label = "Show Keyword") },
            confirmButton = {
                TvPrimaryButton(
                    label = "Save Rule",
                    enabled = showName.trim().isNotEmpty(),
                    onClick = {
                        val kw = showName.trim()
                        if (kw.isNotEmpty()) {
                            onAddRule(kw)
                            showTrackDialog = false
                        }
                    },
                    compact = true,
                )
            },
            dismissButton = { TvSecondaryButton(label = "Cancel", onClick = { showTrackDialog = false }, compact = true) },
        )
    }
}

@Composable
private fun UploadTabContent(
    activeTransfers: List<TvTransferItem>,
    onSelectUploadFiles: (Boolean) -> Unit,
    onStopAllTransfers: () -> Unit,
) {
    val p = LocalTPotPalette.current
    var concurrency by remember { mutableIntStateOf(1) }
    var sendAsMedia by remember { mutableStateOf(true) }
    var silent by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Saved Messages (Personal Cloud)", color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text("Turbo Upload Pool · Auto-splits files >2 GB", color = p.textSecondary, fontSize = 12.sp)
                    }
                    TvPrimaryButton(label = "Select Files", icon = Icons.Rounded.Upload, onClick = { onSelectUploadFiles(sendAsMedia) }, compact = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    TvActionButton(label = "Concurrent: ${concurrency}x", onClick = { concurrency = if (concurrency >= 3) 1 else concurrency + 1 }, compact = true)
                    TvActionButton(label = if (sendAsMedia) "Format: Streaming" else "Format: File", onClick = { sendAsMedia = !sendAsMedia }, compact = true)
                    TvActionButton(label = if (silent) "Silent: ON" else "Silent: OFF", primary = silent, onClick = { silent = !silent }, compact = true)
                }
            }
        }

        Text("Active Transfer Queue (${activeTransfers.size})", color = p.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)

        if (activeTransfers.isEmpty()) {
            TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("Queue is ready. Select files to upload to Telegram.", color = p.textMuted, fontSize = 13.sp)
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(activeTransfers, key = { it.id }) { item ->
                    TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(item.filename, color = p.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                TvBadge(item.kind.uppercase(Locale.US), p.accentDim, p.accentBright)
                            }
                            LinearProgressIndicator(
                                progress = { (item.progressPercent / 100f).coerceIn(0f, 1f) },
                                color = p.accent,
                                trackColor = p.bgSurfaceAlt,
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("${item.progressPercent}% · ${TvFormatters.formatBytes(item.progressBytes)} / ${TvFormatters.formatBytes(item.totalBytes)}", color = p.textSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                TvSecondaryButton(label = "Stop All", icon = Icons.Rounded.Close, onClick = onStopAllTransfers, compact = true, accentColor = p.danger)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryTabContent(
    historyItems: List<TvHistoryItem>,
    onRefreshHistory: () -> Unit,
) {
    val p = LocalTPotPalette.current
    var filter by remember { mutableStateOf(TvHistoryFilter.ALL) }
    var search by remember { mutableStateOf("") }

    val filtered = remember(historyItems, filter, search) {
        val q = search.trim().lowercase(Locale.US)
        historyItems.filter { e ->
            val matchStatus = when (filter) {
                TvHistoryFilter.ALL -> true
                TvHistoryFilter.COMPLETED -> e.status.equals("completed", true)
                TvHistoryFilter.FAILED -> e.status.equals("failed", true)
            }
            val matchSearch = q.isEmpty() || e.filename.lowercase(Locale.US).contains(q)
            matchStatus && matchSearch
        }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TvHistoryFilter.entries.forEach { f ->
                TvFocusPill(label = f.label, selected = filter == f, onClick = { filter = f })
            }
            TvDpadTextField(value = search, onValueChange = { search = it }, label = "Search history...", modifier = Modifier.weight(1f).widthIn(min = 160.dp))
            TvIconButton(icon = Icons.Rounded.Refresh, contentDescription = "Refresh history", onClick = onRefreshHistory)
        }

        if (filtered.isEmpty()) {
            TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("No transfer records found.", color = p.textMuted, fontSize = 13.sp)
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(filtered, key = { it.id }) { item ->
                    val isFailed = item.status.equals("failed", true)
                    TvSurfaceCard(modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TvBadge(item.kind.uppercase(Locale.US), p.accentDim, p.accentBright)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.filename, color = p.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(TvFormatters.formatBytes(item.sizeBytes), color = p.textMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                            TvBadge(item.status.uppercase(Locale.US), if (isFailed) p.danger else p.accent, p.onAccent)
                        }
                    }
                }
            }
        }
    }
}
