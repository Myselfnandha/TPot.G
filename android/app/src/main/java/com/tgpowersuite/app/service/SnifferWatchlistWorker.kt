package com.tgpowersuite.app.service

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.tgpowersuite.app.R
import com.tgpowersuite.app.TgPowerApp
import com.tgpowersuite.app.core.CoreApiException
import com.tgpowersuite.app.core.CoreMessage
import com.tgpowersuite.app.data.WatchlistRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Periodic WorkManager worker that polls enabled `watchlist_rules` against Rust Core messages,
 * records new matches into `sniffer_detections`, and dispatches Android notifications.
 */
class SnifferWatchlistWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? TgPowerApp ?: return Result.success()
        val creds = app.credentialStore
        val db = app.localDb

        if (!creds.hasApiCredentials()) return Result.success()

        val rules = db.getWatchlistRules(enabledOnly = true)
        if (rules.isEmpty()) return Result.success()

        val api = app.ensureCoreReady(restoreSavedSlots = true).getOrElse {
            return Result.retry()
        }

        val accountsResult = runCatching { api.getAccounts() }
        val accountsErr = accountsResult.exceptionOrNull()
        if (accountsErr != null) {
            if (accountsErr is CancellationException) throw accountsErr
            if (accountsErr is CoreApiException && accountsErr.isFloodWait) return Result.retry()
            if (accountsErr is CoreApiException && accountsErr.isAuthRevoked) return Result.success()
            return Result.retry()
        }
        val authorized = accountsResult.getOrNull().orEmpty().any { it.authorized }
        if (!authorized) return Result.success()

        // Fetch dialogs at most once per run when any wildcard rule exists.
        val wildcardDialogs: List<Pair<Long, String>> = if (rules.any { it.chatId == 0L }) {
            val dialogsResult = runCatching { api.getDialogs(limit = MAX_CHAT_POLLS_PER_RUN) }
            val dialogsErr = dialogsResult.exceptionOrNull()
            if (dialogsErr != null) {
                if (dialogsErr is CancellationException) throw dialogsErr
                if (dialogsErr is CoreApiException && dialogsErr.isFloodWait) return Result.retry()
                if (dialogsErr is CoreApiException && dialogsErr.isAuthRevoked) return Result.success()
                emptyList()
            } else {
                dialogsResult.getOrNull().orEmpty().map { it.chatId to it.title }
            }
        } else {
            emptyList()
        }

        // Deduplicate target chatIds across all rules and enforce per-run RPC budget.
        val targetChats = selectTargetChatsWithBudget(
            rules = rules,
            wildcardDialogs = wildcardDialogs,
            maxChats = MAX_CHAT_POLLS_PER_RUN,
        )
        val messagesByChat = LinkedHashMap<Long, List<CoreMessage>>(targetChats.size)
        val chatTitlesById = targetChats.associate { it.first to it.second }

        for ((index, target) in targetChats.withIndex()) {
            val chatId = target.first
            if (index > 0) {
                delay(nextChatPollDelayMs())
            }
            val msgResult = runCatching {
                api.getMessages(
                    chatId = chatId,
                    limit = 30,
                    offsetId = 0L,
                    filter = "all",
                )
            }
            val msgErr = msgResult.exceptionOrNull()
            if (msgErr != null) {
                if (msgErr is CancellationException) throw msgErr
                if (msgErr is CoreApiException && msgErr.isFloodWait) {
                    // Abort immediately so we do not keep hammering Telegram during a flood wait.
                    return Result.retry()
                }
                if (msgErr is CoreApiException && msgErr.isAuthRevoked) {
                    return Result.success()
                }
                continue
            }
            messagesByChat[chatId] = msgResult.getOrNull().orEmpty()
        }

        var totalNewDetections = 0
        var latestChatTitle = ""
        var latestMatchedName = ""

        for (rule in rules) {
            val ruleChatIds = if (rule.chatId == 0L) {
                wildcardDialogs.map { it.first }
            } else {
                listOf(rule.chatId)
            }

            var maxSeenId = rule.lastSeenMsgId
            for (chatId in ruleChatIds) {
                val messages = messagesByChat[chatId] ?: continue
                val chatTitle = if (rule.chatId == 0L) {
                    chatTitlesById[chatId] ?: rule.chatTitle
                } else {
                    rule.chatTitle
                }

                for (msg in messages) {
                    if (msg.messageId > maxSeenId) {
                        maxSeenId = msg.messageId
                    }
                    if (msg.messageId <= rule.lastSeenMsgId) continue
                    if (!matchesPattern(rule.pattern, msg)) continue

                    val media = msg.media
                    val filename = media?.filename ?: ""
                    val title = filename.ifBlank {
                        msg.text.lineSequence().firstOrNull()?.take(80).orEmpty()
                            .ifBlank { "Message #${msg.messageId}" }
                    }

                    val insertedRowId = db.insertDetectionIfNew(
                        ruleId = rule.id,
                        chatId = chatId,
                        messageId = msg.messageId,
                        title = title,
                        filename = filename,
                        sizeBytes = media?.sizeBytes ?: 0L,
                    )
                    if (insertedRowId != -1L) {
                        totalNewDetections++
                        latestChatTitle = chatTitle
                        latestMatchedName = title
                    }
                }
            }

            if (maxSeenId > rule.lastSeenMsgId) {
                db.updateWatchlistLastSeen(rule.id, maxSeenId)
            }
        }

        if (totalNewDetections > 0) {
            postDetectionNotification(totalNewDetections, latestChatTitle, latestMatchedName)
        }

        return Result.success()
    }

    private fun postDetectionNotification(count: Int, chatTitle: String, latestTitle: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val launchIntent = applicationContext.packageManager
            .getLaunchIntentForPackage(applicationContext.packageName)
            ?: applicationContext.packageManager
                .getLeanbackLaunchIntentForPackage(applicationContext.packageName)
        val contentPending = launchIntent?.let {
            PendingIntent.getActivity(
                applicationContext,
                3001,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val title = if (count == 1) {
            applicationContext.getString(R.string.notif_sniffer_match_title, chatTitle)
        } else {
            "$count new watchlist matches"
        }
        val body = if (count == 1) {
            latestTitle
        } else {
            "Latest in $chatTitle: $latestTitle"
        }

        val notif = NotificationCompat.Builder(applicationContext, TgPowerApp.CHANNEL_SNIFFER)
            .setSmallIcon(R.drawable.ic_notification_bolt)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .apply { if (contentPending != null) setContentIntent(contentPending) }
            .build()

        nm.notify(NOTIFICATION_ID_SNIFFER, notif)
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "tg_sniffer_watchlist_periodic"
        private const val IMMEDIATE_WORK_NAME = "tg_sniffer_watchlist_once"
        private const val NOTIFICATION_ID_SNIFFER = 301
        internal const val MAX_CHAT_POLLS_PER_RUN = 30
        internal const val MIN_CHAT_POLL_DELAY_MS = 300L
        internal const val MAX_CHAT_POLL_DELAY_MS = 1_000L

        internal fun nextChatPollDelayMs(
            random: Random = Random.Default,
        ): Long = random.nextLong(MIN_CHAT_POLL_DELAY_MS, MAX_CHAT_POLL_DELAY_MS + 1L)

        internal fun selectTargetChatsWithBudget(
            rules: List<WatchlistRule>,
            wildcardDialogs: List<Pair<Long, String>>,
            maxChats: Int = MAX_CHAT_POLLS_PER_RUN,
        ): List<Pair<Long, String>> {
            if (maxChats <= 0) return emptyList()
            val deduped = LinkedHashMap<Long, String>()
            for (rule in rules) {
                if (rule.chatId == 0L) {
                    for ((chatId, title) in wildcardDialogs) {
                        if (chatId != 0L && deduped.size < maxChats) {
                            deduped.putIfAbsent(chatId, title)
                        }
                    }
                } else if (deduped.size < maxChats) {
                    deduped.putIfAbsent(rule.chatId, rule.chatTitle)
                }
                if (deduped.size >= maxChats) break
            }
            return deduped.entries.map { it.key to it.value }
        }

        fun schedulePeriodic(context: Context, intervalMins: Int) {
            val minutes = intervalMins.coerceIn(15, 720).toLong()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<SnifferWatchlistWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        fun runNow(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<SnifferWatchlistWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        internal fun matchesPattern(pattern: String, msg: CoreMessage): Boolean {
            val trimmed = pattern.trim()
            if (trimmed.isEmpty() || trimmed == "*") {
                return msg.media != null
            }

            val haystack = buildString {
                append(msg.text)
                if (msg.media != null) {
                    append('\n')
                    append(msg.media.filename)
                }
            }

            if (trimmed.startsWith("regex:", ignoreCase = true)) {
                val expr = trimmed.substringAfter(':').trim()
                if (expr.isEmpty()) return false
                return runCatching {
                    Regex(expr, RegexOption.IGNORE_CASE).containsMatchIn(haystack)
                }.getOrDefault(false)
            }

            val terms = trimmed.split(',', '|')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            return terms.any { term -> haystack.contains(term, ignoreCase = true) }
        }
    }
}
