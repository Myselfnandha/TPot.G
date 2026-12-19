package com.tgpowersuite.app.tv.ui.screens

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.tv.ui.models.TvChatMsgItem
import com.tgpowersuite.app.tv.ui.models.TvDialogItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun TvChatsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialogs by remember { mutableStateOf<List<TvDialogItem>>(emptyList()) }
    var selectedDialog by remember { mutableStateOf<TvDialogItem?>(null) }
    var messages by remember { mutableStateOf<List<TvChatMsgItem>>(emptyList()) }
    var loadingDialogs by remember { mutableStateOf(true) }
    var loadingMessages by remember { mutableStateOf(false) }

    fun loadDialogs() {
        scope.launch {
            loadingDialogs = true
            val loaded = withContext(Dispatchers.IO) {
                val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull() ?: return@withContext emptyList()
                runCatching { api.getDialogs(limit = 100) }.getOrDefault(emptyList()).map {
                    TvDialogItem(it.chatId, it.title, it.username, it.kind, it.unreadCount)
                }
            }
            dialogs = loaded
            if (selectedDialog == null && loaded.isNotEmpty()) {
                selectedDialog = loaded.firstOrNull { it.kind == "saved_messages" } ?: loaded.first()
            }
            loadingDialogs = false
        }
    }

    LaunchedEffect(Unit) { loadDialogs() }

    LaunchedEffect(selectedDialog?.chatId) {
        val dlg = selectedDialog ?: return@LaunchedEffect
        loadingMessages = true
        messages = withContext(Dispatchers.IO) {
            val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull() ?: return@withContext emptyList()
            runCatching { api.getMessages(chatId = dlg.chatId, limit = 50) }.getOrDefault(emptyList()).map { msg ->
                TvChatMsgItem(
                    messageId = msg.messageId,
                    text = msg.text,
                    mediaBadge = msg.media?.let { it.filename.ifBlank { it.kind.uppercase(Locale.US) } },
                )
            }
        }
        loadingMessages = false
    }

    TvChatsContent(
        dialogs = dialogs,
        selectedDialog = selectedDialog,
        messages = messages,
        loadingDialogs = loadingDialogs,
        loadingMessages = loadingMessages,
        onRefreshDialogs = { loadDialogs() },
        onSelectDialog = { selectedDialog = it },
        onSendMessage = { chatId, txt ->
            scope.launch {
                val sent = withContext(Dispatchers.IO) {
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull() ?: return@withContext null
                    runCatching { api.sendMessage(chatId = chatId, text = txt) }.getOrNull()
                }
                if (sent != null) {
                    val api = TgPowerApp.instance.ensureCoreReady(restoreSavedSlots = false).getOrNull()
                    if (api != null) {
                        messages = withContext(Dispatchers.IO) {
                            runCatching { api.getMessages(chatId = chatId, limit = 50) }.getOrDefault(emptyList()).map { msg ->
                                TvChatMsgItem(
                                    messageId = msg.messageId,
                                    text = msg.text,
                                    mediaBadge = msg.media?.let { it.filename.ifBlank { it.kind.uppercase(Locale.US) } },
                                )
                            }
                        }
                    }
                } else {
                    Toast.makeText(context, "Failed to send message", Toast.LENGTH_SHORT).show()
                }
            }
        },
    )
}
