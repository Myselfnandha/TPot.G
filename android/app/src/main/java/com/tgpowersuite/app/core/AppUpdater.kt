package com.tgpowersuite.app.core

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.tgpowersuite.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {

    private const val RELEASES_LATEST_URL =
        "https://api.github.com/repos/Myselfnandha/TPot.G/releases/latest"
    private const val RELEASES_LIST_URL =
        "https://api.github.com/repos/Myselfnandha/TPot.G/releases?per_page=15"
    private const val PREFS_NAME = "tg_power_updates"
    private const val KEY_AUTO_CHECK = "auto_check_updates"
    private const val KEY_INCLUDE_MINOR = "include_minor_updates"
    private const val KEY_INCLUDE_BETA = "include_beta_updates"
    private const val UPDATES_DIR = "updates"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val assetName: String,
        val downloadUrl: String,
        val assetSizeBytes: Long,
        val releaseNotes: String,
    )

    sealed class UpdateCheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
        data class UpToDate(val currentVersion: String, val latestTag: String?) : UpdateCheckResult()
        data class Error(val message: String) : UpdateCheckResult()
    }

    sealed class InstallLaunchResult {
        data object Launched : InstallLaunchResult()
        data object NeedsUnknownSourcesPermission : InstallLaunchResult()
        data class Error(val message: String) : InstallLaunchResult()
    }

    fun isAutoCheckEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CHECK, true)
    }

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CHECK, enabled)
            .apply()
    }

    fun isMinorUpdatesEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_INCLUDE_MINOR, false)
    }

    fun setMinorUpdatesEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_INCLUDE_MINOR, enabled)
            .apply()
    }

    fun isBetaUpdatesEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_INCLUDE_BETA, false)
    }

    fun setBetaUpdatesEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_INCLUDE_BETA, enabled)
            .apply()
    }

    fun currentVersionName(): String = BuildConfig.VERSION_NAME

    fun isTvDevice(context: Context): Boolean {
        if (BuildConfig.FLAVOR == "tv") return true
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    suspend fun checkForUpdates(context: Context): UpdateCheckResult = withContext(Dispatchers.IO) {
        val isTv = isTvDevice(context)
        val expectedToken = if (isTv) "-android-tv-" else "-android-phone-"
        val includeMinor = isMinorUpdatesEnabled(context)
        val includeBeta = isBetaUpdatesEnabled(context)
        val localVersion = normalizeVersion(BuildConfig.VERSION_NAME)
        val apiUrl = if (includeBeta) RELEASES_LIST_URL else RELEASES_LATEST_URL

        runCatching {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "TGPowerSuite-Android/${BuildConfig.VERSION_NAME}")
            }

            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    val errText = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    return@withContext UpdateCheckResult.Error(
                        "GitHub API HTTP $code${if (errText.isNotBlank()) ": ${errText.take(120)}" else ""}",
                    )
                }

                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val candidates = mutableListOf<JSONObject>()
                if (includeBeta) {
                    val arr = org.json.JSONArray(body)
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        if (!obj.optBoolean("draft", false)) candidates.add(obj)
                    }
                } else {
                    val obj = JSONObject(body)
                    if (!obj.optBoolean("draft", false)) candidates.add(obj)
                }

                if (candidates.isEmpty()) {
                    return@withContext UpdateCheckResult.Error("No published GitHub release found")
                }

                var bestObservedTag: String? = null
                var bestObservedVer: String? = null
                var bestEligibleRelease: ReleaseInfo? = null
                var bestEligibleMissingAssetTag: String? = null

                for (json in candidates) {
                    val tagName = json.optString("tag_name", "").trim()
                    if (tagName.isEmpty()) continue
                    val remoteVersion = normalizeVersion(tagName)
                    val isPrerelease = json.optBoolean("prerelease", false)

                    if (bestObservedVer == null || compareSemver(remoteVersion, bestObservedVer) > 0) {
                        bestObservedVer = remoteVersion
                        bestObservedTag = tagName
                    }

                    if (!isReleaseEligible(remoteVersion, localVersion, isPrerelease, includeMinor, includeBeta)) {
                        continue
                    }

                    if (bestEligibleRelease != null && compareSemver(remoteVersion, bestEligibleRelease.versionName) <= 0) {
                        continue
                    }

                    val assets = json.optJSONArray("assets")
                    var matchedAsset: JSONObject? = null
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true) &&
                                name.contains(expectedToken, ignoreCase = true)
                            ) {
                                matchedAsset = asset
                                break
                            }
                        }
                    }

                    if (matchedAsset == null) {
                        if (bestEligibleMissingAssetTag == null) bestEligibleMissingAssetTag = tagName
                        continue
                    }

                    val downloadUrl = matchedAsset.optString("browser_download_url", "").trim()
                    val assetName = matchedAsset.optString("name", "").trim()
                    if (downloadUrl.isEmpty() || assetName.isEmpty()) continue

                    bestEligibleRelease = ReleaseInfo(
                        tagName = tagName,
                        versionName = remoteVersion,
                        assetName = assetName,
                        downloadUrl = downloadUrl,
                        assetSizeBytes = matchedAsset.optLong("size", 0L),
                        releaseNotes = json.optString("body", ""),
                    )
                }

                if (bestEligibleRelease != null) {
                    return@withContext UpdateCheckResult.UpdateAvailable(bestEligibleRelease)
                }
                if (bestEligibleMissingAssetTag != null) {
                    return@withContext UpdateCheckResult.Error(
                        "Update $bestEligibleMissingAssetTag available, but no ${if (isTv) "TV" else "Phone"} APK asset found.",
                    )
                }
                UpdateCheckResult.UpToDate(
                    currentVersion = BuildConfig.VERSION_NAME,
                    latestTag = bestObservedTag,
                )
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            UpdateCheckResult.Error(err.message ?: "Failed to check for updates")
        }
    }

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: ((Int) -> Unit)? = null,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
            val safeFileName = File(release.assetName).name.ifBlank { "update-${release.versionName}.apk" }
            val targetFile = File(updatesDir, safeFileName)
            val tempFile = File(updatesDir, "$safeFileName.part")

            // Clean up stale APKs in cache/updates
            updatesDir.listFiles()?.forEach { file ->
                if (file.name != safeFileName && file.name != tempFile.name) {
                    file.delete()
                }
            }

            if (targetFile.exists() && release.assetSizeBytes > 0L && targetFile.length() == release.assetSizeBytes) {
                onProgress?.invoke(100)
                return@runCatching targetFile
            }

            val conn = openFollowingRedirects(release.downloadUrl)
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $code)")
                }

                val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: release.assetSizeBytes
                var downloaded = 0L
                var lastPct = -1

                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L && onProgress != null) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    withContext(Dispatchers.Main) { onProgress(pct) }
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (targetFile.exists()) {
                    targetFile.delete()
                }
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                targetFile
            } finally {
                conn.disconnect()
            }
        }
    }

    fun installApk(context: Context, apkFile: File): InstallLaunchResult {
        if (!apkFile.exists()) {
            return InstallLaunchResult.Error("Downloaded APK file not found")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                context.startActivity(settingsIntent)
                InstallLaunchResult.NeedsUnknownSourcesPermission
            }.getOrElse { err ->
                InstallLaunchResult.Error(
                    err.message ?: "Enable 'Install unknown apps' permission in Android Settings",
                )
            }
        }

        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            InstallLaunchResult.Launched
        }.getOrElse { err ->
            InstallLaunchResult.Error(err.message ?: "Unable to launch package installer")
        }
    }

    private fun openFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "TGPowerSuite-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirect without Location header (HTTP $code)")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects while downloading APK")
    }

    internal fun normalizeVersion(raw: String): String {
        return raw.trim().removePrefix("v").removePrefix("V")
    }

    internal fun compareSemver(remote: String, local: String): Int {
        val (rCore, rPre) = splitVersion(remote)
        val (lCore, lPre) = splitVersion(local)
        val maxLen = maxOf(rCore.size, lCore.size)
        for (i in 0 until maxLen) {
            val rPart = rCore.getOrElse(i) { 0 }
            val lPart = lCore.getOrElse(i) { 0 }
            if (rPart != lPart) return rPart.compareTo(lPart)
        }
        if (rPre == lPre) return 0
        if (rPre.isEmpty()) return 1
        if (lPre.isEmpty()) return -1
        return rPre.compareTo(lPre)
    }

    private fun splitVersion(version: String): Pair<List<Int>, String> {
        val withoutBuild = version.substringBefore('+')
        val dashIdx = withoutBuild.indexOf('-')
        val coreStr = if (dashIdx >= 0) withoutBuild.substring(0, dashIdx) else withoutBuild
        val preStr = if (dashIdx >= 0) withoutBuild.substring(dashIdx + 1) else ""
        val coreParts = coreStr.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return coreParts to preStr
    }

    internal fun isReleaseEligible(
        remoteVersion: String,
        localVersion: String,
        isPrerelease: Boolean,
        includeMinor: Boolean,
        includeBeta: Boolean,
    ): Boolean {
        val (rCore, rPre) = splitVersion(remoteVersion)
        val (lCore, _) = splitVersion(localVersion)
        val effectivePrerelease = isPrerelease || rPre.isNotEmpty()
        if (effectivePrerelease && !includeBeta) return false
        if (compareSemver(remoteVersion, localVersion) <= 0) return false
        if (!effectivePrerelease && !includeMinor) {
            val rMajor = rCore.getOrElse(0) { 0 }
            val lMajor = lCore.getOrElse(0) { 0 }
            if (rMajor <= lMajor) return false
        }
        return true
    }
}
