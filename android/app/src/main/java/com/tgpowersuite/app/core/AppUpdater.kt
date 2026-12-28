package com.tgpowersuite.app.core

import android.app.UiModeManager
import android.content.ClipData
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.tgpowersuite.app.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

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
    internal const val CHECKSUM_ASSET_PRIMARY = "SHA256SUMS-android.txt"
    internal const val CHECKSUM_ASSET_LEGACY = "SHA256SUMS.txt"

    internal data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long = 0L,
    )

    data class ApkAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long = 0L,
    )

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val assetName: String,
        val downloadUrl: String,
        val assetSizeBytes: Long,
        val releaseNotes: String,
        val sha256SumsUrl: String? = null,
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

    fun isBetaUpdatesEnabled(context: Context): Boolean = false

    fun setBetaUpdatesEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_INCLUDE_BETA, false)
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
        val flavor = if (isTv) "tv" else "phone"
        val supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val includeMinor = isMinorUpdatesEnabled(context)
        val includeBeta = false
        val localVersion = normalizeVersion(BuildConfig.VERSION_NAME)

        runCatching {
            val (latestCode, latestBody) = fetchGitHubApi(RELEASES_LATEST_URL)
            if (latestCode !in 200..299) {
                return@withContext UpdateCheckResult.Error(formatHttpError(latestCode, latestBody))
            }

            val latestJson = JSONObject(latestBody)
            if (!shouldFallbackToReleaseList(latestJson, flavor, supportedAbis, includeBeta)) {
                return@withContext evaluateReleaseCandidates(
                    candidates = listOf(latestJson),
                    localVersion = localVersion,
                    flavor = flavor,
                    isTv = isTv,
                    supportedAbis = supportedAbis,
                    includeMinor = includeMinor,
                    includeBeta = includeBeta,
                    currentVersionName = BuildConfig.VERSION_NAME,
                )
            }

            val (listCode, listBody) = fetchGitHubApi(RELEASES_LIST_URL)
            if (listCode !in 200..299) {
                return@withContext UpdateCheckResult.Error(formatHttpError(listCode, listBody))
            }

            val arr = JSONArray(listBody)
            val candidates = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (!obj.optBoolean("draft", false)) candidates.add(obj)
            }
            if (candidates.isEmpty()) {
                return@withContext UpdateCheckResult.Error("No published GitHub release found")
            }

            evaluateReleaseCandidates(
                candidates = candidates,
                localVersion = localVersion,
                flavor = flavor,
                isTv = isTv,
                supportedAbis = supportedAbis,
                includeMinor = includeMinor,
                includeBeta = includeBeta,
                currentVersionName = BuildConfig.VERSION_NAME,
            )
        }.onFailure { err ->
            if (err is CancellationException) throw err
        }.getOrElse { err ->
            UpdateCheckResult.Error(err.message ?: "Failed to check for updates")
        }
    }

    private fun fetchGitHubApi(url: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "TGPowerSuite-Android/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val code = conn.responseCode
            val text = if (code in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            }
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun formatHttpError(code: Int, errText: String): String {
        return "GitHub API HTTP $code${if (errText.isNotBlank()) ": ${errText.take(120)}" else ""}"
    }

    private fun parseReleaseAssets(json: JSONObject): List<ReleaseAsset> {
        val assets = json.optJSONArray("assets") ?: return emptyList()
        val parsed = mutableListOf<ReleaseAsset>()
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "").trim()
            val url = asset.optString("browser_download_url", "").trim()
            if (name.isEmpty() || url.isEmpty()) continue
            parsed.add(
                ReleaseAsset(
                    name = name,
                    downloadUrl = url,
                    sizeBytes = asset.optLong("size", 0L),
                ),
            )
        }
        return parsed
    }

    internal fun shouldFallbackToReleaseList(
        latest: JSONObject,
        flavor: String,
        supportedAbis: List<String>,
        includeBeta: Boolean,
    ): Boolean {
        if (latest.optBoolean("draft", false)) return true
        if (latest.optBoolean("prerelease", false) && !includeBeta) return true
        val apkCandidates = parseReleaseAssets(latest)
            .filter { it.name.endsWith(".apk", ignoreCase = true) }
            .map { ApkAsset(name = it.name, downloadUrl = it.downloadUrl, sizeBytes = it.sizeBytes) }
        return selectBestApkAsset(apkCandidates, flavor, supportedAbis) == null
    }

    internal fun evaluateReleaseCandidates(
        candidates: List<JSONObject>,
        localVersion: String,
        flavor: String,
        isTv: Boolean,
        supportedAbis: List<String>,
        includeMinor: Boolean,
        includeBeta: Boolean,
        currentVersionName: String,
    ): UpdateCheckResult {
        var bestObservedTag: String? = null
        var bestObservedVer: String? = null
        var bestAndroidObservedTag: String? = null
        var bestAndroidObservedVer: String? = null
        var bestEligibleRelease: ReleaseInfo? = null
        var bestEligibleMissingAssetTag: String? = null
        var bestEligibleMissingAssetVer: String? = null
        var hasPublishedCandidate = false

        for (json in candidates) {
            if (json.optBoolean("draft", false)) continue
            val tagName = json.optString("tag_name", "").trim()
            if (tagName.isEmpty()) continue
            val isPrerelease = json.optBoolean("prerelease", false)
            if (isPrerelease && !includeBeta) continue
            hasPublishedCandidate = true

            val remoteVersion = normalizeVersion(tagName)
            if (bestObservedVer == null || compareSemver(remoteVersion, bestObservedVer) > 0) {
                bestObservedVer = remoteVersion
                bestObservedTag = tagName
            }

            val releaseAssets = parseReleaseAssets(json)
            val apkCandidates = releaseAssets
                .filter { it.name.endsWith(".apk", ignoreCase = true) }
                .map { ApkAsset(name = it.name, downloadUrl = it.downloadUrl, sizeBytes = it.sizeBytes) }
            val matchedAsset = selectBestApkAsset(
                assets = apkCandidates,
                flavor = flavor,
                supportedAbis = supportedAbis,
            )
            if (matchedAsset != null &&
                (bestAndroidObservedVer == null || compareSemver(remoteVersion, bestAndroidObservedVer) > 0)
            ) {
                bestAndroidObservedVer = remoteVersion
                bestAndroidObservedTag = tagName
            }

            if (!isReleaseEligible(remoteVersion, localVersion, isPrerelease, includeMinor, includeBeta)) {
                continue
            }

            if (bestEligibleRelease != null && compareSemver(remoteVersion, bestEligibleRelease.versionName) <= 0) {
                continue
            }

            if (matchedAsset == null) {
                // Only surface missing-asset errors for releases that actually ship Android APKs;
                // desktop-only releases are silently skipped during fallback scanning.
                if (apkCandidates.isNotEmpty() &&
                    (bestEligibleMissingAssetVer == null || compareSemver(remoteVersion, bestEligibleMissingAssetVer) > 0)
                ) {
                    bestEligibleMissingAssetVer = remoteVersion
                    bestEligibleMissingAssetTag = tagName
                }
                continue
            }

            bestEligibleRelease = ReleaseInfo(
                tagName = tagName,
                versionName = remoteVersion,
                assetName = matchedAsset.name,
                downloadUrl = matchedAsset.downloadUrl,
                assetSizeBytes = matchedAsset.sizeBytes,
                releaseNotes = json.optString("body", ""),
                sha256SumsUrl = selectChecksumAsset(releaseAssets)?.downloadUrl,
            )
        }

        if (!hasPublishedCandidate) {
            return UpdateCheckResult.Error("No published GitHub release found")
        }
        if (bestEligibleRelease != null) {
            return UpdateCheckResult.UpdateAvailable(bestEligibleRelease)
        }
        if (bestEligibleMissingAssetTag != null) {
            return UpdateCheckResult.Error(
                "Update $bestEligibleMissingAssetTag available, but no ${if (isTv) "TV" else "Phone"} APK asset found.",
            )
        }
        return UpdateCheckResult.UpToDate(
            currentVersion = currentVersionName,
            latestTag = bestAndroidObservedTag ?: bestObservedTag,
        )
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
            val sidecarFile = sha256SidecarFile(targetFile)

            // drop leftover apks so cache doesn't grow forever
            updatesDir.listFiles()?.forEach { file ->
                if (file.name != safeFileName && file.name != tempFile.name && file.name != sidecarFile.name) {
                    file.delete()
                }
            }

            if (!release.downloadUrl.startsWith("https://", ignoreCase = true)) {
                throw SecurityException("Refusing non-HTTPS APK download URL")
            }

            val sumsUrl = release.sha256SumsUrl
            if (sumsUrl.isNullOrBlank()) {
                throw SecurityException(
                    "Missing checksum file ($CHECKSUM_ASSET_PRIMARY / $CHECKSUM_ASSET_LEGACY) in release; refusing unverified APK update",
                )
            }
            if (!sumsUrl.startsWith("https://", ignoreCase = true)) {
                throw SecurityException("Refusing non-HTTPS checksum file URL")
            }

            val expectedSha256 = fetchExpectedSha256(sumsUrl, safeFileName)
                ?: throw SecurityException("SHA-256 entry for $safeFileName not found in release checksum file")

            if (targetFile.exists() && release.assetSizeBytes > 0L && targetFile.length() == release.assetSizeBytes) {
                val cachedHash = computeFileSha256(targetFile)
                if (cachedHash.equals(expectedSha256, ignoreCase = true) &&
                    verifyApkSignatureMatchesInstalled(context, targetFile)
                ) {
                    writeSha256Sidecar(targetFile, cachedHash)
                    if (onProgress != null) {
                        withContext(Dispatchers.Main) { onProgress(100) }
                    }
                    return@runCatching targetFile
                }
                deleteCachedApkAndSidecar(targetFile)
            }

            val conn = openFollowingRedirects(release.downloadUrl)
            var promoted = false
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $code)")
                }

                val expectedContentLength = conn.contentLengthLong
                val totalBytes = expectedContentLength.takeIf { it > 0L } ?: release.assetSizeBytes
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

                if (expectedContentLength > 0L && downloaded != expectedContentLength) {
                    throw IOException("Incomplete APK download ($downloaded of $expectedContentLength bytes)")
                }

                val actualSha256 = computeFileSha256(tempFile)
                if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                    throw SecurityException("APK SHA-256 verification failed for $safeFileName")
                }

                if (!verifyApkSignatureMatchesInstalled(context, tempFile)) {
                    throw SecurityException("APK signing certificate does not match the installed app")
                }

                deleteCachedApkAndSidecar(targetFile)
                if (!tempFile.renameTo(targetFile)) {
                    try {
                        tempFile.copyTo(targetFile, overwrite = true)
                    } catch (copyErr: Throwable) {
                        deleteCachedApkAndSidecar(targetFile)
                        throw copyErr
                    } finally {
                        tempFile.delete()
                    }
                }
                promoted = true
                writeSha256Sidecar(targetFile, actualSha256)
                targetFile
            } finally {
                conn.disconnect()
                if (!promoted) {
                    tempFile.delete()
                }
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
        }
    }

    internal suspend fun verifyCachedApk(
        context: Context,
        release: ReleaseInfo,
        apkFile: File,
    ): Boolean = withContext(Dispatchers.IO) {
        val sumsUrl = release.sha256SumsUrl
        if (sumsUrl.isNullOrBlank() || !sumsUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext false
        }
        val safeFileName = File(release.assetName).name.ifBlank { "update-${release.versionName}.apk" }
        val expectedSha256 = runCatching { fetchExpectedSha256(sumsUrl, safeFileName) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
            ?: return@withContext false
        val actualSha256 = runCatching { computeFileSha256(apkFile) }.getOrNull()
            ?: return@withContext false
        if (!actualSha256.equals(expectedSha256, ignoreCase = true) ||
            !verifyApkSignatureMatchesInstalled(context, apkFile)
        ) {
            deleteCachedApkAndSidecar(apkFile)
            return@withContext false
        }
        writeSha256Sidecar(apkFile, actualSha256)
        true
    }

    fun installApk(context: Context, apkFile: File): InstallLaunchResult {
        if (!apkFile.exists()) {
            return InstallLaunchResult.Error("Downloaded APK file not found")
        }

        val pm = context.packageManager
        val archiveInfo = runCatching {
            pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }.getOrNull() ?: return InstallLaunchResult.Error(
            "Downloaded APK is corrupted or unreadable",
        )
        if (archiveInfo.packageName != context.packageName) {
            return InstallLaunchResult.Error(
                "Downloaded APK package (${archiveInfo.packageName}) does not match installed app (${context.packageName})",
            )
        }
        val installedInfo = runCatching {
            pm.getPackageInfo(context.packageName, 0)
        }.getOrNull() ?: return InstallLaunchResult.Error(
            "Unable to read installed app version info",
        )
        val archiveVersionCode = getLongVersionCodeCompat(archiveInfo)
        val installedVersionCode = getLongVersionCodeCompat(installedInfo)
        if (archiveVersionCode <= installedVersionCode) {
            return InstallLaunchResult.Error(
                "Downloaded APK version code ($archiveVersionCode) is not newer than installed version ($installedVersionCode)",
            )
        }

        if (!verifyApkSignatureMatchesInstalled(context, apkFile)) {
            return InstallLaunchResult.Error(
                "APK signing certificate does not match the installed app",
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !pm.canRequestPackageInstalls()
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
                clipData = ClipData.newRawUri("APK update", uri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            InstallLaunchResult.Launched
        }.getOrElse { err ->
            val msg = if (err is ActivityNotFoundException) {
                "No package installer available on this device"
            } else {
                err.message ?: "Unable to launch package installer"
            }
            InstallLaunchResult.Error(msg)
        }
    }

    @Suppress("DEPRECATION")
    private fun getLongVersionCodeCompat(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }

    private fun fetchExpectedSha256(sumsUrl: String, assetName: String): String? {
        val conn = openFollowingRedirects(sumsUrl)
        return try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("Failed to fetch release checksum file (HTTP ${conn.responseCode})")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            parseSha256Sums(text, assetName)
        } finally {
            conn.disconnect()
        }
    }

    internal fun selectChecksumAsset(assets: List<ReleaseAsset>): ReleaseAsset? {
        val valid = assets.filter { it.downloadUrl.isNotBlank() }
        return valid.firstOrNull { it.name.trim().equals(CHECKSUM_ASSET_PRIMARY, ignoreCase = true) }
            ?: valid.firstOrNull { it.name.trim().equals(CHECKSUM_ASSET_LEGACY, ignoreCase = true) }
    }

    internal fun selectBestApkAsset(
        assets: List<ApkAsset>,
        flavor: String,
        supportedAbis: List<String> = emptyList(),
    ): ApkAsset? {
        val normalizedFlavor = flavor.trim().lowercase()
        val candidateTokens = if (normalizedFlavor == "tv") {
            listOf("-android-tv-", "-android-tv-player-engine-")
        } else {
            listOf("-android-$normalizedFlavor-")
        }
        val validApks = assets.filter { asset ->
            val name = asset.name.trim()
            name.endsWith(".apk", ignoreCase = true) && asset.downloadUrl.isNotBlank()
        }
        if (validApks.isEmpty()) return null

        for (expectedToken in candidateTokens) {
            val apkAssets = validApks.filter { it.name.trim().contains(expectedToken, ignoreCase = true) }
            if (apkAssets.isEmpty()) continue

            // match device abi priority before falling back to universal
            for (abi in supportedAbis) {
                val normalizedAbi = abi.trim().lowercase()
                if (normalizedAbi.isEmpty()) continue
                val abiSuffix = "$expectedToken$normalizedAbi.apk"
                val exact = apkAssets.firstOrNull { it.name.trim().lowercase().endsWith(abiSuffix) }
                if (exact != null) return exact
            }

            val universalSuffix = "${expectedToken}universal.apk"
            val universal = apkAssets.firstOrNull { it.name.trim().lowercase().endsWith(universalSuffix) }
            if (universal != null) return universal
        }
        return null
    }

    internal fun parseSha256Sums(content: String, assetName: String): String? {
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val digest = parts[0].trim().lowercase()
            val name = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (name == assetName && isValidSha256Hex(digest)) {
                return digest
            }
        }
        return null
    }

    internal fun isValidSha256Hex(value: String): Boolean {
        return value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
    }

    internal fun sha256SidecarFile(apkFile: File): File {
        return File(apkFile.parentFile, "${apkFile.name}.sha256")
    }

    internal fun readSha256Sidecar(apkFile: File): String? {
        val sidecar = sha256SidecarFile(apkFile)
        if (!sidecar.exists() || !sidecar.isFile) return null
        val digest = runCatching { sidecar.readText(Charsets.UTF_8).trim().lowercase() }.getOrNull()
            ?: return null
        return digest.takeIf { isValidSha256Hex(it) }
    }

    internal fun writeSha256Sidecar(apkFile: File, sha256Hex: String) {
        val normalized = sha256Hex.trim().lowercase()
        if (!isValidSha256Hex(normalized)) return
        runCatching {
            sha256SidecarFile(apkFile).writeText(normalized, Charsets.UTF_8)
        }
    }

    internal fun deleteCachedApkAndSidecar(apkFile: File) {
        sha256SidecarFile(apkFile).delete()
        apkFile.delete()
    }

    internal fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkSignatureMatchesInstalled(context: Context, apkFile: File): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val installedInfo = pm.getPackageInfo(context.packageName, flags)
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false

        fun certDigests(info: android.content.pm.PackageInfo): Set<String> {
            val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.let { si ->
                    if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
                }
            } else {
                info.signatures
            } ?: return emptySet()
            return sigs.map { sig ->
                MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }.toSet()
        }

        val installedDigests = certDigests(installedInfo)
        val archiveDigests = certDigests(archiveInfo)
        return installedDigests.isNotEmpty() && installedDigests.intersect(archiveDigests).isNotEmpty()
    }

    private fun openFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(5) {
            val parsed = URL(currentUrl)
            if (!parsed.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Refusing non-HTTPS update URL: ${parsed.protocol}")
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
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
                val nextUrl = URL(parsed, location)
                if (!nextUrl.protocol.equals("https", ignoreCase = true)) {
                    throw SecurityException("Refusing downgrade redirect to ${nextUrl.protocol}")
                }
                currentUrl = nextUrl.toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects while downloading APK")
    }

    internal fun normalizeVersion(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("tv-player-v", ignoreCase = true) -> trimmed.substring("tv-player-v".length)
            trimmed.startsWith("android-v", ignoreCase = true) -> trimmed.substring("android-v".length)
            trimmed.startsWith("v", ignoreCase = true) -> trimmed.substring(1)
            else -> trimmed
        }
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
        return comparePrerelease(rPre, lPre)
    }

    private fun comparePrerelease(remotePre: String, localPre: String): Int {
        val rIds = remotePre.split('.')
        val lIds = localPre.split('.')
        val minLen = minOf(rIds.size, lIds.size)
        for (i in 0 until minLen) {
            val rId = rIds[i]
            val lId = lIds[i]
            if (rId == lId) continue
            val rIsNum = rId.isNotEmpty() && rId.all { it in '0'..'9' }
            val lIsNum = lId.isNotEmpty() && lId.all { it in '0'..'9' }
            if (rIsNum && lIsNum) {
                val rNorm = rId.trimStart('0').ifEmpty { "0" }
                val lNorm = lId.trimStart('0').ifEmpty { "0" }
                val cmp = if (rNorm.length != lNorm.length) {
                    rNorm.length.compareTo(lNorm.length)
                } else {
                    rNorm.compareTo(lNorm)
                }
                if (cmp != 0) return cmp
            } else if (rIsNum) {
                return -1
            } else if (lIsNum) {
                return 1
            } else {
                return rId.compareTo(lId)
            }
        }
        return rIds.size.compareTo(lIds.size)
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
