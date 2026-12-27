package com.tgpowersuite.app.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Confidence-tiered playback preparation helper shared by Android Phone and Android TV.
 *
 * Mirrors the Web `prewarm.ts` contract:
 *  - [LOW]:      local metadata only (never issues a network or MTProto request)
 *  - [MEDIUM]:   debounced preparation on sustained focus or explicit detail selection
 *  - [HIGH]:     elevated preparation (e.g., next episode / resume intent)
 *  - [CRITICAL]: immediate playback-intent bypass (0 ms debounce, never cancelled by speculative work)
 *
 * Only confirmed successful preparations are recorded in the bounded TTL cache so failed
 * requests remain immediately retryable.
 */
enum class PrewarmConfidence(val rank: Int) {
    LOW(0),
    MEDIUM(1),
    HIGH(2),
    CRITICAL(3),
}

enum class PrewarmMode {
    OFF,
    CONSERVATIVE,
    BALANCED,
    PERFORMANCE,
    AUTOMATIC,
}

object PrewarmHelper {
    private const val DEFAULT_DEBOUNCE_MS = 250L
    private const val DEFAULT_TTL_MS = 30_000L
    private const val DEFAULT_FAILURE_TTL_MS = 10_000L
    private const val DEFAULT_FLOOD_FAILURE_TTL_MS = 60_000L
    private const val MAX_CACHE_ENTRIES = 128
    private const val MAX_FAILURE_ENTRIES = 128

    @Volatile
    var mode: PrewarmMode = PrewarmMode.AUTOMATIC

    @Volatile
    var suspendedForBuffering: Boolean = false

    @Volatile
    var lowBandwidth: Boolean = false

    private data class CacheEntry(
        val confidence: PrewarmConfidence,
        val atMs: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val recentSuccess = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val recentFailures = object : LinkedHashMap<String, Long>(MAX_FAILURE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_FAILURE_ENTRIES
    }

    private var activeJob: Job? = null
    private var activeKey: String? = null
    private var activeConfidence: PrewarmConfidence? = null

    private fun mediaKey(chatId: Long, messageId: Long): String = "$chatId:$messageId"

    fun cancelPending(includeCritical: Boolean = false) {
        synchronized(lock) {
            if (activeConfidence != PrewarmConfidence.CRITICAL || includeCritical) {
                activeJob?.cancel()
                activeJob = null
                activeKey = null
                activeConfidence = null
            }
        }
    }

    fun clearCache() {
        synchronized(lock) {
            activeJob?.cancel()
            activeJob = null
            activeKey = null
            activeConfidence = null
            recentSuccess.clear()
            recentFailures.clear()
        }
    }

    internal fun recordFailure(key: String, retryAfterMs: Long, nowMs: Long) {
        synchronized(lock) {
            val safeBackoff = retryAfterMs.coerceAtLeast(1L)
            recentFailures[key] = nowMs + safeBackoff
        }
    }

    /**
     * Checks whether a preparation call should execute right now given TTL dedup,
     * confidence escalation, and active critical protection. Visible for JVM tests.
     */
    internal fun resolveEffectiveConfidence(requested: PrewarmConfidence): PrewarmConfidence? {
        if (requested == PrewarmConfidence.CRITICAL) return PrewarmConfidence.CRITICAL
        if (requested == PrewarmConfidence.LOW) return null
        if (suspendedForBuffering) return null
        if (mode == PrewarmMode.OFF) return null
        val effectiveMode = when (mode) {
            PrewarmMode.AUTOMATIC -> if (lowBandwidth) PrewarmMode.CONSERVATIVE else PrewarmMode.BALANCED
            else -> mode
        }
        return when (effectiveMode) {
            PrewarmMode.CONSERVATIVE -> PrewarmConfidence.MEDIUM
            PrewarmMode.BALANCED, PrewarmMode.PERFORMANCE, PrewarmMode.AUTOMATIC -> requested
            PrewarmMode.OFF -> null
        }
    }

    internal fun shouldSchedule(
        key: String,
        confidence: PrewarmConfidence,
        nowMs: Long,
        ttlMs: Long = DEFAULT_TTL_MS,
        force: Boolean = false,
    ): Boolean = synchronized(lock) {
        val eff = resolveEffectiveConfidence(confidence) ?: return false
        if (activeConfidence == PrewarmConfidence.CRITICAL && activeJob?.isActive == true && eff != PrewarmConfidence.CRITICAL) {
            return false
        }
        if (!force && activeKey == key && activeJob?.isActive == true && (activeConfidence?.rank ?: -1) >= eff.rank) {
            return false
        }
        val retryNotBefore = recentFailures[key]
        if (!force && retryNotBefore != null && nowMs < retryNotBefore) {
            return false
        }
        val existing = recentSuccess[key]
        if (!force && existing != null && (nowMs - existing.atMs) < ttlMs && existing.confidence.rank >= eff.rank) {
            return false
        }
        true
    }

    /**
     * Schedules a debounced preparation via the embedded Rust core's `/v1/stream/url`
     * endpoint (which triggers `spawn_prewarm` and caches resolved media metadata).
     */
    fun schedule(
        api: CoreApiClient,
        chatId: Long,
        messageId: Long,
        filename: String? = null,
        confidence: PrewarmConfidence = PrewarmConfidence.MEDIUM,
        debounceMs: Long = if (confidence == PrewarmConfidence.CRITICAL) 0L else DEFAULT_DEBOUNCE_MS,
        ttlMs: Long = DEFAULT_TTL_MS,
        force: Boolean = false,
        clockMs: () -> Long = { System.currentTimeMillis() },
    ) {
        if (chatId == 0L || messageId == 0L || confidence == PrewarmConfidence.LOW) return
        val key = mediaKey(chatId, messageId)
        val now = clockMs()
        val eff = resolveEffectiveConfidence(confidence) ?: return
        if (!shouldSchedule(key, confidence, now, ttlMs, force)) return

        synchronized(lock) {
            if (activeConfidence == PrewarmConfidence.CRITICAL && activeJob?.isActive == true && eff != PrewarmConfidence.CRITICAL) {
                return
            }
            activeJob?.cancel()
            activeKey = key
            activeConfidence = eff
            activeJob = scope.launch {
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                try {
                    api.getStreamUrl(chatId = chatId, messageId = messageId, filename = filename)
                    synchronized(lock) {
                        recentSuccess[key] = CacheEntry(confidence = eff, atMs = clockMs())
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val backoffMs = if (t is CoreApiException && t.isFloodWait) {
                        ((t.retryAfterSeconds ?: (DEFAULT_FLOOD_FAILURE_TTL_MS / 1_000L)) * 1_000L)
                            .coerceAtLeast(DEFAULT_FAILURE_TTL_MS)
                    } else {
                        DEFAULT_FAILURE_TTL_MS
                    }
                    recordFailure(key, backoffMs, clockMs())
                } finally {
                    synchronized(lock) {
                        if (activeKey == key && activeConfidence == eff) {
                            activeJob = null
                            activeKey = null
                            activeConfidence = null
                        }
                    }
                }
            }
        }
    }
}
