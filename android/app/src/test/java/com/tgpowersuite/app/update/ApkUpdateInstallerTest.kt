package com.tgpowersuite.app.update

import com.tgpowersuite.app.core.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ApkUpdateInstallerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun findCachedApkInDirRejectsFileWithoutSha256Sidecar() {
        val updatesDir = tempFolder.newFolder("updates")
        val apkFile = File(updatesDir, "TPot.G-17.7.0-android-tv-universal.apk").apply {
            writeBytes("fake-apk-bytes".toByteArray(Charsets.UTF_8))
        }
        val release = releaseFor(apkFile)

        assertNull(ApkUpdateInstaller.findCachedApkInDir(updatesDir, release))
    }

    @Test
    fun findCachedApkInDirRejectsCorruptOrMismatchedSidecar() {
        val updatesDir = tempFolder.newFolder("updates")
        val apkFile = File(updatesDir, "TPot.G-17.7.0-android-tv-universal.apk").apply {
            writeBytes("fake-apk-bytes".toByteArray(Charsets.UTF_8))
        }
        val release = releaseFor(apkFile)

        AppUpdater.sha256SidecarFile(apkFile).writeText("not-a-valid-sha256", Charsets.UTF_8)
        assertNull(ApkUpdateInstaller.findCachedApkInDir(updatesDir, release))

        val wrongDigest = "0".repeat(64)
        AppUpdater.sha256SidecarFile(apkFile).writeText(wrongDigest, Charsets.UTF_8)
        assertNull(ApkUpdateInstaller.findCachedApkInDir(updatesDir, release))
    }

    @Test
    fun findCachedApkInDirRejectsTamperedApkAndExpectedHashMismatch() {
        val updatesDir = tempFolder.newFolder("updates")
        val apkFile = File(updatesDir, "TPot.G-17.7.0-android-tv-universal.apk").apply {
            writeBytes("original-apk".toByteArray(Charsets.UTF_8))
        }
        val originalDigest = AppUpdater.computeFileSha256(apkFile)
        AppUpdater.writeSha256Sidecar(apkFile, originalDigest)
        val release = releaseFor(apkFile)

        // Same byte length, modified content must be rejected.
        apkFile.writeBytes("tampered-apk".toByteArray(Charsets.UTF_8))
        assertEquals(release.assetSizeBytes, apkFile.length())
        assertNull(ApkUpdateInstaller.findCachedApkInDir(updatesDir, release))

        // Restore original bytes, but require a different expected digest.
        apkFile.writeBytes("original-apk".toByteArray(Charsets.UTF_8))
        val differentDigest = "f".repeat(64)
        assertNull(ApkUpdateInstaller.findCachedApkInDir(updatesDir, release, expectedSha256 = differentDigest))
    }

    @Test
    fun findCachedApkInDirRejectsWrongSizeEvenWithMatchingSidecar() {
        val updatesDir = tempFolder.newFolder("updates")
        val apkFile = File(updatesDir, "TPot.G-17.7.0-android-tv-universal.apk").apply {
            writeBytes("short-apk".toByteArray(Charsets.UTF_8))
        }
        AppUpdater.writeSha256Sidecar(apkFile, AppUpdater.computeFileSha256(apkFile))
        val release = releaseFor(apkFile).copy(assetSizeBytes = apkFile.length() + 10L)

        assertNull(ApkUpdateInstaller.findCachedApkInDir(updatesDir, release))
    }

    @Test
    fun findCachedApkInDirAcceptsApkWithMatchingSizeSidecarAndDigest() {
        val updatesDir = tempFolder.newFolder("updates")
        val apkFile = File(updatesDir, "TPot.G-17.7.0-android-tv-universal.apk").apply {
            writeBytes("verified-apk-content".toByteArray(Charsets.UTF_8))
        }
        val digest = AppUpdater.computeFileSha256(apkFile)
        AppUpdater.writeSha256Sidecar(apkFile, digest)
        val release = releaseFor(apkFile)

        assertEquals(apkFile, ApkUpdateInstaller.findCachedApkInDir(updatesDir, release))
        assertEquals(apkFile, ApkUpdateInstaller.findCachedApkInDir(updatesDir, release, expectedSha256 = digest))
    }

    private fun releaseFor(apkFile: File): AppUpdater.ReleaseInfo {
        return AppUpdater.ReleaseInfo(
            tagName = "android-v17.7.0",
            versionName = "17.7.0",
            assetName = apkFile.name,
            downloadUrl = "https://example.com/${apkFile.name}",
            assetSizeBytes = apkFile.length(),
            releaseNotes = "",
            sha256SumsUrl = "https://example.com/SHA256SUMS-android.txt",
        )
    }
}
