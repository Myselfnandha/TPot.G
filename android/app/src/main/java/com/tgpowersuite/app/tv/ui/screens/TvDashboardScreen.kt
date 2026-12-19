package com.tgpowersuite.app.tv.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.service.SnifferWatchlistWorker
import com.tgpowersuite.app.service.StreamingForegroundService
import com.tgpowersuite.app.tv.ui.models.TvDetectionItem
import com.tgpowersuite.app.tv.ui.models.TvHistoryItem
import com.tgpowersuite.app.tv.ui.models.TvTransferItem
import com.tgpowersuite.app.tv.ui.models.TvWatchlistItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun TvDashboardScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val svcState by StreamingForegroundService.state.collectAsState()

    var rules by remember { mutableStateOf<List<TvWatchlistItem>>(emptyList()) }
    var detections by remember { mutableStateOf<List<TvDetectionItem>>(emptyList()) }
    var historyItems by remember { mutableStateOf<List<TvHistoryItem>>(emptyList()) }

    fun reloadAll() {
        scope.launch {
            val db = TgPowerApp.instance.localDb
            rules = withContext(Dispatchers.IO) {
                db.getWatchlistRules().map {
                    TvWatchlistItem(it.id, it.pattern, it.chatTitle, it.enabled, it.lastWatchedSeason, it.lastWatchedEpisode)
                }
            }
            detections = withContext(Dispatchers.IO) {
                db.getSnifferDetections(limit = 50).map {
                    TvDetectionItem(it.id, it.title, it.filename, it.sizeBytes, it.watched)
                }
            }
            historyItems = withContext(Dispatchers.IO) {
                db.getTransferHistory(limit = 200).map {
                    TvHistoryItem(it.id, it.filename, it.kind, it.sizeBytes, it.status)
                }
            }
        }
    }

    LaunchedEffect(Unit) { reloadAll() }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        val selfUserId = TgPowerApp.instance.credentialStore.getAccountMetadata(0)?.userId?.takeIf { it > 0L } ?: 0L
        uris.forEach { uri ->
            StreamingForegroundService.enqueueUpload(context = context, chatId = selfUserId, sourceUriOrPath = uri.toString())
        }
        if (uris.isNotEmpty()) {
            Toast.makeText(context, "Queued ${uris.size} upload(s) to Saved Messages", Toast.LENGTH_SHORT).show()
        }
    }

    val transfers = remember(svcState.activeTransfers) {
        svcState.activeTransfers.map {
            TvTransferItem(it.id, it.filename, it.kind, it.progressPercent, it.progressBytes, it.totalBytes)
        }
    }

    TvDashboardContent(
        rules = rules,
        detections = detections,
        historyItems = historyItems,
        onScanSniffer = {
            SnifferWatchlistWorker.runNow(context)
            Toast.makeText(context, "Sniffer scan queued", Toast.LENGTH_SHORT).show()
        },
        onAddRule = { kw ->
            scope.launch {
                withContext(Dispatchers.IO) {
                    TgPowerApp.instance.localDb.insertWatchlistRule(chatId = 0L, chatTitle = "All Watched Chats", pattern = kw)
                }
                reloadAll()
            }
        },
        onToggleRule = { rule ->
            scope.launch {
                withContext(Dispatchers.IO) {
                    TgPowerApp.instance.localDb.setWatchlistRuleEnabled(rule.id, !rule.enabled)
                }
                reloadAll()
            }
        },
        onDeleteRule = { rule ->
            scope.launch {
                withContext(Dispatchers.IO) {
                    TgPowerApp.instance.localDb.deleteWatchlistRule(rule.id)
                }
                reloadAll()
            }
        },
        onRefreshHistory = { reloadAll() },
    )
}
