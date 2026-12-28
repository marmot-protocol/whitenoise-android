package dev.ipf.whitenoise.android.updates

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppSelfUpdateStorageTest {
    /** Old files and parts without a binding record are deleted, while fresh APKs stay. */
    @Test
    fun sweepStaleApksDeletesOldFilesAndPartials() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = AppSelfUpdateStorage.updatesDirectory(context)
        val stale = File(directory, "darkmatter-old.apk")
        val fresh = File(directory, "darkmatter-new.apk")
        val partial = File(directory, "darkmatter-new.apk.part")
        stale.writeText("stale")
        fresh.writeText("fresh")
        partial.writeText("partial")
        val now = System.currentTimeMillis()
        stale.setLastModified(now - AppSelfUpdateStorage.STALE_MAX_AGE_MS - 1_000L)
        fresh.setLastModified(now)
        partial.setLastModified(now)

        AppSelfUpdateStorage.sweepStaleApks(context, nowMillis = now)

        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertFalse(partial.exists())
    }

    /** Deleting the APK and its part on failure removes both files. */
    @Test
    fun deleteFileRemovesVerifiedAndPartialDownloadsOnFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = AppSelfUpdateStorage.apkFileForVersion(context, "2026.6.99")
        apk.writeText("apk")
        val partial = File(apk.parentFile, "${apk.name}.part")
        partial.writeText("partial")

        AppSelfUpdateStorage.deleteFile(apk)
        AppSelfUpdateStorage.deleteFile(partial)

        assertFalse(apk.exists())
        assertFalse(partial.exists())
    }

    /** App-start cleanup keeps a fresh part bound to a signed asset, so the next confirmed try can continue it. */
    @Test
    fun startupSweepKeepsBoundPartAndDropsOrphanRecords() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apk = AppSelfUpdateStorage.apkFileForVersion(context, "2026.6.98")
        val partial = AppSelfUpdatePartialDownload.partialFile(apk)
        AppSelfUpdatePartialDownload.beginFresh(partial, sizedAsset("2026.6.98"))
        partial.writeText("kept")
        val orphan = AppSelfUpdateStorage.apkFileForVersion(context, "2026.6.97")
        val orphanPartial = AppSelfUpdatePartialDownload.partialFile(orphan)
        AppSelfUpdatePartialDownload.beginFresh(orphanPartial, sizedAsset("2026.6.97"))

        AppSelfUpdateStorage.sweepStaleApks(context)

        assertTrue(partial.exists())
        assertFalse(File(orphan.parentFile, "${orphan.name}.part.asset").exists())
        AppSelfUpdatePartialDownload.discard(partial)
    }

    /** After a failed download only the confirmed asset's matching part survives, and other parts are deleted. */
    @Test
    fun failureSweepKeepsOnlyTheConfirmedAssetsPart() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val confirmed = sizedAsset("2026.6.96")
        val apk = AppSelfUpdateStorage.apkFileForVersion(context, confirmed.version)
        val partial = AppSelfUpdatePartialDownload.partialFile(apk)
        AppSelfUpdatePartialDownload.beginFresh(partial, confirmed)
        partial.writeText("kept")
        val other = sizedAsset("2026.6.95")
        val otherPartial =
            AppSelfUpdatePartialDownload.partialFile(AppSelfUpdateStorage.apkFileForVersion(context, other.version))
        AppSelfUpdatePartialDownload.beginFresh(otherPartial, other)
        otherPartial.writeText("other")

        AppSelfUpdateStorage.sweepStaleApks(context, keepPartFor = apk to confirmed)

        assertTrue(partial.exists())
        assertFalse(otherPartial.exists())
        val changed = confirmed.copy(sha256Hex = "e".repeat(SHA256_HEX_LENGTH))
        AppSelfUpdateStorage.sweepStaleApks(context, keepPartFor = apk to changed)
        assertFalse(partial.exists())
    }

    /** A signed asset with a size, so its part may be kept. */
    private fun sizedAsset(version: String) =
        ZapstoreApkAsset(
            eventId = "a".repeat(SHA256_HEX_LENGTH),
            appId = "org.parres.darkmatter",
            version = version,
            sha256Hex = "d".repeat(SHA256_HEX_LENGTH),
            downloadUrl = "https://cdn.example.invalid/$version.apk",
            sizeBytes = SIZED_ASSET_BYTES,
            platformIds = setOf("android-arm64-v8a"),
        )

    private companion object {
        private const val SHA256_HEX_LENGTH = 64
        private const val SIZED_ASSET_BYTES = 100L
    }
}
