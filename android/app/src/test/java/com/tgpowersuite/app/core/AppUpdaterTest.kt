package com.tgpowersuite.app.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun normalizeVersionStripsWhitespaceAndLeadingV() {
        assertEquals("1.2.3", AppUpdater.normalizeVersion("1.2.3"))
        assertEquals("1.2.3", AppUpdater.normalizeVersion("v1.2.3"))
        assertEquals("1.2.3", AppUpdater.normalizeVersion("V1.2.3"))
        assertEquals("17.7.0", AppUpdater.normalizeVersion("android-v17.7.0"))
        assertEquals("17.7.0", AppUpdater.normalizeVersion("android-V17.7.0"))
        assertEquals("18.0.0", AppUpdater.normalizeVersion("tv-player-v18.0.0"))
        assertEquals("18.0.0", AppUpdater.normalizeVersion("TV-PLAYER-V18.0.0"))
        assertEquals("17.7.0-beta.1", AppUpdater.normalizeVersion("  android-v17.7.0-beta.1  "))
        assertEquals("2.0.0-beta.1", AppUpdater.normalizeVersion("  v2.0.0-beta.1  "))
        assertEquals("", AppUpdater.normalizeVersion("   "))
    }

    @Test
    fun compareSemverHandlesCorePreReleaseAndBuildMetadata() {
        assertTrue(AppUpdater.compareSemver("2.0.0", "1.9.9") > 0)
        assertTrue(AppUpdater.compareSemver("1.2.0", "1.1.9") > 0)
        assertTrue(AppUpdater.compareSemver("1.1.2", "1.1.1") > 0)
        assertEquals(0, AppUpdater.compareSemver("1.2", "1.2.0"))
        assertEquals(0, AppUpdater.compareSemver("1.2.0+build42", "1.2.0"))

        assertTrue(AppUpdater.compareSemver("1.2.0", "1.2.0-beta.1") > 0)
        assertTrue(AppUpdater.compareSemver("1.2.0-beta.1", "1.2.0") < 0)

        assertTrue(AppUpdater.compareSemver("1.2.0-beta.2", "1.2.0-beta.1") > 0)
        assertTrue(AppUpdater.compareSemver("1.2.0-beta.10", "1.2.0-beta.2") > 0)
        assertTrue(AppUpdater.compareSemver("1.2.0-beta.1", "1.2.0-beta.1.1") < 0)
        assertTrue(AppUpdater.compareSemver("1.2.0-1", "1.2.0-alpha") < 0)
        assertTrue(AppUpdater.compareSemver("1.2.0-alpha.1", "1.2.0-alpha.beta") < 0)
        assertTrue(AppUpdater.compareSemver("1.2.0-alpha.1", "1.2.0-beta.1") < 0)
        assertEquals(0, AppUpdater.compareSemver("1.2.0-rc.1", "1.2.0-rc.1"))
    }

    @Test
    fun isReleaseEligibleMajorOnlyModeRejectsMinorAndBeta() {
        assertTrue(
            AppUpdater.isReleaseEligible(
                remoteVersion = "2.0.0",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = false,
                includeBeta = false,
            ),
        )
        assertFalse(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.2.0",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = false,
                includeBeta = false,
            ),
        )
        assertFalse(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.1.1",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = false,
                includeBeta = false,
            ),
        )
        assertFalse(
            AppUpdater.isReleaseEligible(
                remoteVersion = "2.0.0-beta.1",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = false,
                includeBeta = false,
            ),
        )
        assertFalse(
            AppUpdater.isReleaseEligible(
                remoteVersion = "2.0.0",
                localVersion = "1.1.0",
                isPrerelease = true,
                includeMinor = false,
                includeBeta = false,
            ),
        )
    }

    @Test
    fun isReleaseEligibleWithMinorAndBetaEnabledAllowsMajorMinorAndPrereleaseUpdates() {
        assertTrue(
            AppUpdater.isReleaseEligible(
                remoteVersion = "2.0.0",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = true,
                includeBeta = true,
            ),
        )
        assertTrue(
            AppUpdater.isReleaseEligible(
                remoteVersion = "2.0.0-beta.1",
                localVersion = "1.1.0",
                isPrerelease = true,
                includeMinor = true,
                includeBeta = true,
            ),
        )
        assertTrue(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.2.0",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = true,
                includeBeta = true,
            ),
        )
        assertTrue(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.2.0-alpha.1",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = true,
                includeBeta = true,
            ),
        )
        assertFalse(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.1.0",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = true,
                includeBeta = true,
            ),
        )
        assertFalse(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.1.0-beta.1",
                localVersion = "1.1.0",
                isPrerelease = true,
                includeMinor = true,
                includeBeta = true,
            ),
        )
    }

    @Test
    fun isReleaseEligibleWithBetaOnlyRejectsStableMinorButAllowsPrerelease() {
        assertFalse(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.2.0",
                localVersion = "1.1.0",
                isPrerelease = false,
                includeMinor = false,
                includeBeta = true,
            ),
        )
        assertTrue(
            AppUpdater.isReleaseEligible(
                remoteVersion = "1.2.0-beta.1",
                localVersion = "1.1.0",
                isPrerelease = true,
                includeMinor = false,
                includeBeta = true,
            ),
        )
    }

    @Test
    fun selectBestApkAssetPrefersExactAbiOrderAndFallsBackToUniversal() {
        val assets = listOf(
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-universal.apk", "https://example.com/tv-universal.apk", 100L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-armeabi-v7a.apk", "https://example.com/tv-v7a.apk", 60L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-arm64-v8a.apk", "https://example.com/tv-arm64.apk", 65L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-phone-arm64-v8a.apk", "https://example.com/phone-arm64.apk", 64L),
        )

        val arm64First = AppUpdater.selectBestApkAsset(
            assets = assets,
            flavor = "tv",
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertEquals("TPot.G-1.2.0-android-tv-arm64-v8a.apk", arm64First?.name)

        val v7aOnly = AppUpdater.selectBestApkAsset(
            assets = assets,
            flavor = "tv",
            supportedAbis = listOf("armeabi-v7a"),
        )
        assertEquals("TPot.G-1.2.0-android-tv-armeabi-v7a.apk", v7aOnly?.name)

        val v7aBeforeArm64 = AppUpdater.selectBestApkAsset(
            assets = assets,
            flavor = "tv",
            supportedAbis = listOf("armeabi-v7a", "arm64-v8a"),
        )
        assertEquals("TPot.G-1.2.0-android-tv-armeabi-v7a.apk", v7aBeforeArm64?.name)

        val fallback = AppUpdater.selectBestApkAsset(
            assets = assets,
            flavor = "tv",
            supportedAbis = listOf("mips"),
        )
        assertEquals("TPot.G-1.2.0-android-tv-universal.apk", fallback?.name)
    }

    @Test
    fun selectBestApkAssetHandlesX8664EmulatorAndIgnoresWrongFlavor() {
        val assets = listOf(
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-phone-x86_64.apk", "https://example.com/phone-x86_64.apk", 70L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-x86.apk", "https://example.com/tv-x86.apk", 68L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-x86_64.apk", "https://example.com/tv-x86_64.apk", 72L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-universal.apk", "https://example.com/tv-universal.apk", 100L),
        )

        val emulator = AppUpdater.selectBestApkAsset(
            assets = assets,
            flavor = "tv",
            supportedAbis = listOf("x86_64", "x86"),
        )
        assertEquals("TPot.G-1.2.0-android-tv-x86_64.apk", emulator?.name)

        val phoneOnlyAssets = listOf(
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-phone-arm64-v8a.apk", "https://example.com/phone-arm64.apk", 64L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-phone-universal.apk", "https://example.com/phone-universal.apk", 99L),
        )
        assertNull(
            AppUpdater.selectBestApkAsset(
                assets = phoneOnlyAssets,
                flavor = "tv",
                supportedAbis = listOf("arm64-v8a"),
            ),
        )
    }

    @Test
    fun selectBestApkAssetFallsBackToUniversalReleaseWithoutAbiSplits() {
        val legacyReleaseAssets = listOf(
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-universal.apk", "https://example.com/tv-universal.apk", 100L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-phone-universal.apk", "https://example.com/phone-universal.apk", 95L),
        )
        val selected = AppUpdater.selectBestApkAsset(
            assets = legacyReleaseAssets,
            flavor = "tv",
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertEquals("TPot.G-1.2.0-android-tv-universal.apk", selected?.name)
    }

    @Test
    fun selectBestApkAssetReturnsNullForIncompatibleAbiOnlySplits() {
        val abiSplitOnly = listOf(
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-arm64-v8a.apk", "https://example.com/tv-arm64.apk", 65L),
            AppUpdater.ApkAsset("TPot.G-1.2.0-android-tv-x86_64.apk", "https://example.com/tv-x86_64.apk", 72L),
        )
        assertNull(
            AppUpdater.selectBestApkAsset(
                assets = abiSplitOnly,
                flavor = "tv",
                supportedAbis = listOf("armeabi-v7a"),
            ),
        )
        assertNull(
            AppUpdater.selectBestApkAsset(
                assets = abiSplitOnly,
                flavor = "tv",
                supportedAbis = emptyList(),
            ),
        )
    }

    @Test
    fun selectChecksumAssetPrefersAndroidFileAndFallsBackToLegacy() {
        val legacy = AppUpdater.ReleaseAsset("SHA256SUMS.txt", "https://example.com/SHA256SUMS.txt")
        val primary = AppUpdater.ReleaseAsset("SHA256SUMS-android.txt", "https://example.com/SHA256SUMS-android.txt")
        val desktop = AppUpdater.ReleaseAsset("SHA256SUMS-desktop.txt", "https://example.com/SHA256SUMS-desktop.txt")
        val apk = AppUpdater.ReleaseAsset("TPot.G-17.7.0-android-tv-universal.apk", "https://example.com/app.apk")

        assertEquals(primary, AppUpdater.selectChecksumAsset(listOf(legacy, desktop, primary, apk)))
        assertEquals(legacy, AppUpdater.selectChecksumAsset(listOf(desktop, legacy, apk)))
        assertEquals(
            legacy,
            AppUpdater.selectChecksumAsset(
                listOf(AppUpdater.ReleaseAsset("SHA256SUMS-android.txt", ""), legacy),
            ),
        )
        assertNull(AppUpdater.selectChecksumAsset(listOf(desktop, apk)))
        assertNull(AppUpdater.selectChecksumAsset(emptyList()))
    }

    @Test
    fun parseSha256SumsHandlesMissingAndMatchingEntries() {
        val validDigest = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val sums = """
            # Release checksums
            $validDigest  dist/TPot.G-1.2.0-android-tv-arm64-v8a.apk
            $validDigest  TPot.G-17.7.0-android-tv-universal.apk
            $validDigest  ./TPot.G-17.7.0-android-phone-universal.apk
            not-a-digest  TPot.G-1.2.0-android-tv-universal.apk
        """.trimIndent()

        assertEquals(validDigest, AppUpdater.parseSha256Sums(sums, "TPot.G-1.2.0-android-tv-arm64-v8a.apk"))
        assertEquals(validDigest, AppUpdater.parseSha256Sums(sums, "TPot.G-17.7.0-android-tv-universal.apk"))
        assertEquals(validDigest, AppUpdater.parseSha256Sums(sums, "TPot.G-17.7.0-android-phone-universal.apk"))
        assertNull(AppUpdater.parseSha256Sums(sums, "TPot.G-1.2.0-android-tv-universal.apk"))
        assertNull(AppUpdater.parseSha256Sums(sums, "TPot.G-1.2.0-android-tv-x86_64.apk"))
        assertNull(AppUpdater.parseSha256Sums("", "TPot.G-1.2.0-android-tv-arm64-v8a.apk"))
    }

    @Test
    fun desktopOnlyLatestReleaseFallsBackToReleaseListAndSkipsDraftsAndPrereleases() {
        val desktopOnly = releaseJson(
            tag = "v17.8.0",
            assets = listOf(
                "TPot.G-17.8.0-linux-x86_64.AppImage" to "https://example.com/desktop.AppImage",
                "SHA256SUMS-desktop.txt" to "https://example.com/SHA256SUMS-desktop.txt",
            ),
        )
        val draftAndroid = releaseJson(
            tag = "android-v17.9.0",
            draft = true,
            assets = listOf(
                "TPot.G-17.9.0-android-tv-universal.apk" to "https://example.com/tv-draft.apk",
                "SHA256SUMS-android.txt" to "https://example.com/draft-sums.txt",
            ),
        )
        val betaAndroid = releaseJson(
            tag = "android-v17.8.0-beta.1",
            prerelease = true,
            assets = listOf(
                "TPot.G-17.8.0-beta.1-android-tv-universal.apk" to "https://example.com/tv-beta.apk",
                "SHA256SUMS-android.txt" to "https://example.com/beta-sums.txt",
            ),
        )
        val validAndroid = releaseJson(
            tag = "android-v17.7.0",
            assets = listOf(
                "TPot.G-17.7.0-android-tv-universal.apk" to "https://example.com/tv-17.7.0.apk",
                "SHA256SUMS.txt" to "https://example.com/legacy-sums.txt",
                "SHA256SUMS-android.txt" to "https://example.com/android-sums.txt",
            ),
        )

        assertTrue(
            AppUpdater.shouldFallbackToReleaseList(
                latest = desktopOnly,
                flavor = "tv",
                supportedAbis = listOf("arm64-v8a"),
                includeBeta = false,
            ),
        )
        assertFalse(
            AppUpdater.shouldFallbackToReleaseList(
                latest = validAndroid,
                flavor = "tv",
                supportedAbis = listOf("arm64-v8a"),
                includeBeta = false,
            ),
        )

        val result = AppUpdater.evaluateReleaseCandidates(
            candidates = listOf(desktopOnly, draftAndroid, betaAndroid, validAndroid),
            localVersion = "17.6.0",
            flavor = "tv",
            isTv = true,
            supportedAbis = listOf("arm64-v8a"),
            includeMinor = true,
            includeBeta = false,
            currentVersionName = "17.6.0",
        )
        assertTrue(result is AppUpdater.UpdateCheckResult.UpdateAvailable)
        val available = result as AppUpdater.UpdateCheckResult.UpdateAvailable
        assertEquals("android-v17.7.0", available.release.tagName)
        assertEquals("17.7.0", available.release.versionName)
        assertEquals("https://example.com/android-sums.txt", available.release.sha256SumsUrl)
    }

    @Test
    fun desktopOnlyNewerReleaseReportsUpToDateWhenAlreadyOnLatestAndroid() {
        val desktopOnly = releaseJson(
            tag = "v17.8.0",
            assets = listOf(
                "TPot.G-17.8.0-windows-x64.exe" to "https://example.com/desktop.exe",
            ),
        )
        val currentAndroid = releaseJson(
            tag = "android-v17.6.0",
            assets = listOf(
                "TPot.G-17.6.0-android-tv-universal.apk" to "https://example.com/tv-17.6.0.apk",
                "SHA256SUMS.txt" to "https://example.com/SHA256SUMS.txt",
            ),
        )

        val result = AppUpdater.evaluateReleaseCandidates(
            candidates = listOf(desktopOnly, currentAndroid),
            localVersion = "17.6.0",
            flavor = "tv",
            isTv = true,
            supportedAbis = listOf("arm64-v8a"),
            includeMinor = true,
            includeBeta = false,
            currentVersionName = "17.6.0",
        )
        assertEquals(
            AppUpdater.UpdateCheckResult.UpToDate(currentVersion = "17.6.0", latestTag = "android-v17.6.0"),
            result,
        )
    }

    @Test
    fun androidReleaseMissingMatchingFlavorReportsErrorWhenNoEligibleApkExists() {
        val phoneOnly = releaseJson(
            tag = "android-v17.7.0",
            assets = listOf(
                "TPot.G-17.7.0-android-phone-universal.apk" to "https://example.com/phone-17.7.0.apk",
            ),
        )

        val result = AppUpdater.evaluateReleaseCandidates(
            candidates = listOf(phoneOnly),
            localVersion = "17.6.0",
            flavor = "tv",
            isTv = true,
            supportedAbis = listOf("arm64-v8a"),
            includeMinor = true,
            includeBeta = false,
            currentVersionName = "17.6.0",
        )
        assertTrue(result is AppUpdater.UpdateCheckResult.Error)
        assertTrue((result as AppUpdater.UpdateCheckResult.Error).message.contains("android-v17.7.0"))
        assertTrue(result.message.contains("TV"))
    }

    @Test
    fun tvPlayerEngineTagAndAssetSupport() {
        assertEquals("18.0.0", AppUpdater.normalizeVersion("tv-player-v18.0.0"))
        assertTrue(
            AppUpdater.isReleaseEligible(
                remoteVersion = "18.0.0",
                localVersion = "17.16.0",
                isPrerelease = false,
                includeMinor = false,
                includeBeta = false,
            ),
        )

        val playerEngineOnly = listOf(
            AppUpdater.ApkAsset("TPot.G-18.0.0-android-tv-player-engine-universal.apk", "https://example.com/pe-univ.apk", 100L),
            AppUpdater.ApkAsset("TPot.G-18.0.0-android-phone-universal.apk", "https://example.com/phone.apk", 95L),
        )
        assertEquals(
            "TPot.G-18.0.0-android-tv-player-engine-universal.apk",
            AppUpdater.selectBestApkAsset(
                assets = playerEngineOnly,
                flavor = "tv",
                supportedAbis = listOf("arm64-v8a"),
            )?.name,
        )

        val bothPresent = listOf(
            AppUpdater.ApkAsset("TPot.G-18.0.0-android-tv-player-engine-universal.apk", "https://example.com/pe-univ.apk", 100L),
            AppUpdater.ApkAsset("TPot.G-18.0.0-android-tv-universal.apk", "https://example.com/tv-univ.apk", 100L),
        )
        assertEquals(
            "TPot.G-18.0.0-android-tv-universal.apk",
            AppUpdater.selectBestApkAsset(
                assets = bothPresent,
                flavor = "tv",
                supportedAbis = listOf("arm64-v8a"),
            )?.name,
        )
    }

    @Test
    fun matchesPlatformTagEnforcesStrictPlatformPrefixes() {
        // TV accepts tv-player-v* and android-v* only
        assertTrue(AppUpdater.matchesPlatformTag("tv-player-v18.1.0", "tv"))
        assertTrue(AppUpdater.matchesPlatformTag("android-v18.1.0", "tv"))
        assertFalse(AppUpdater.matchesPlatformTag("v18.1.0", "tv"))
        assertFalse(AppUpdater.matchesPlatformTag("desktop-v18.1.0", "tv"))
        assertFalse(AppUpdater.matchesPlatformTag("docker-v18.1.0", "tv"))

        // Phone accepts android-v* only
        assertTrue(AppUpdater.matchesPlatformTag("android-v18.1.0", "phone"))
        assertFalse(AppUpdater.matchesPlatformTag("tv-player-v18.1.0", "phone"))
        assertFalse(AppUpdater.matchesPlatformTag("v18.1.0", "phone"))
        assertFalse(AppUpdater.matchesPlatformTag("desktop-v18.1.0", "phone"))
        assertFalse(AppUpdater.matchesPlatformTag("docker-v18.1.0", "phone"))

        val unified = releaseJson(
            tag = "v19.0.0",
            assets = listOf(
                "TPot.G-19.0.0-android-tv-universal.apk" to "https://example.com/tv-19.apk",
                "TPot.G-19.0.0-android-phone-universal.apk" to "https://example.com/phone-19.apk",
            ),
        )
        val tvPlayer = releaseJson(
            tag = "tv-player-v18.2.0",
            assets = listOf(
                "TPot.G-18.2.0-android-tv-player-engine-universal.apk" to "https://example.com/tv-pe-18.2.apk",
            ),
        )
        val androidRelease = releaseJson(
            tag = "android-v18.1.0",
            assets = listOf(
                "TPot.G-18.1.0-android-tv-universal.apk" to "https://example.com/tv-18.1.apk",
                "TPot.G-18.1.0-android-phone-universal.apk" to "https://example.com/phone-18.1.apk",
            ),
        )
        val desktopRelease = releaseJson(
            tag = "desktop-v20.0.0",
            assets = listOf("TPot.G-20.0.0-linux-amd64.AppImage" to "https://example.com/desktop.AppImage"),
        )

        val tvResult = AppUpdater.evaluateReleaseCandidates(
            candidates = listOf(desktopRelease, unified, tvPlayer, androidRelease),
            localVersion = "18.0.0",
            flavor = "tv",
            isTv = true,
            supportedAbis = listOf("arm64-v8a"),
            includeMinor = true,
            includeBeta = false,
            currentVersionName = "18.0.0",
        )
        assertTrue(tvResult is AppUpdater.UpdateCheckResult.UpdateAvailable)
        assertEquals("tv-player-v18.2.0", (tvResult as AppUpdater.UpdateCheckResult.UpdateAvailable).release.tagName)

        val phoneResult = AppUpdater.evaluateReleaseCandidates(
            candidates = listOf(desktopRelease, unified, tvPlayer, androidRelease),
            localVersion = "18.0.0",
            flavor = "phone",
            isTv = false,
            supportedAbis = listOf("arm64-v8a"),
            includeMinor = true,
            includeBeta = false,
            currentVersionName = "18.0.0",
        )
        assertTrue(phoneResult is AppUpdater.UpdateCheckResult.UpdateAvailable)
        assertEquals("android-v18.1.0", (phoneResult as AppUpdater.UpdateCheckResult.UpdateAvailable).release.tagName)
    }

    private fun releaseJson(
        tag: String,
        assets: List<Pair<String, String>>,
        draft: Boolean = false,
        prerelease: Boolean = false,
    ): JSONObject {
        val assetArr = JSONArray()
        for ((name, url) in assets) {
            assetArr.put(
                JSONObject()
                    .put("name", name)
                    .put("browser_download_url", url)
                    .put("size", 1024L),
            )
        }
        return JSONObject()
            .put("tag_name", tag)
            .put("draft", draft)
            .put("prerelease", prerelease)
            .put("body", "")
            .put("assets", assetArr)
    }
}
