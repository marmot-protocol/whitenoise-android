package dev.ipf.whitenoise.android.updates

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Invariant gate for Zapstore self-update SSRF hardening and PackageInstaller session migration.
 *
 * Enforces:
 * 1. Strict HTTPS/443/no-userinfo/non-private host validation for both initial URLs and redirects.
 * 2. No proxy, disabled automatic redirects, strict client URL interceptor, and safe DNS in the downloader.
 * 3. Android `PackageInstaller` session commits off Main with an explicit non-exported receiver, immediate APK
 *    deletion, stale uncommitted session cleanup, and removal of `app_updates/` from `file_paths.xml`.
 * 4. A continued download hashes its kept bytes into the whole-file SHA-256, compares it before publishing, and
 *    keeps only parts bound to the signed asset's hash, size and address through every cleanup path.
 * 5. Every local write of a download reports a write failure, which the flow shows as missing storage.
 */
class AppSelfUpdateSecurityCoverageTest {
    /** Verifies URL policy rejects non-HTTPS, non-443, userinfo, private IP literals, and unsafe redirects. */
    @Test
    fun urlPolicyRejectsPrivateIpLiteralsNon443PortsUserInfoAndUnsafeRedirects() {
        assertTrue(AppSelfUpdateUrlPolicy.isTrustedDownloadUrl("https://cdn.example.com/app.apk"))
        assertTrue(AppSelfUpdateUrlPolicy.isTrustedDownloadUrl("https://cdn.example.com:443/app.apk"))

        val rejectedUrls =
            listOf(
                "http://cdn.example.com/app.apk",
                "https://cdn.example.com:8443/app.apk",
                "https://cdn.example.com:80/app.apk",
                "https://user:pass@cdn.example.com/app.apk",
                "https://user@cdn.example.com/app.apk",
                "https://@cdn.example.com/app.apk",
                "https://127.0.0.1/app.apk",
                "https://[::1]/app.apk",
                "https://169.254.169.254/latest/meta-data",
                "https://[::ffff:127.0.0.1]/app.apk",
                "https://10.0.0.1/app.apk",
                "https://172.16.0.1/app.apk",
                "https://192.168.1.1/app.apk",
                "https://0.0.0.0/app.apk",
                "https://[::]/app.apk",
                "https://[fe80::1]/app.apk",
                "https://[fc00::1]/app.apk",
                "https://localhost/app.apk",
                "https://sub.localhost/app.apk",
                "https://127.1/app.apk",
                "https://2130706433/app.apk",
            )
        for (url in rejectedUrls) {
            assertFalse("Expected URL to be rejected: $url", AppSelfUpdateUrlPolicy.isTrustedDownloadUrl(url))
        }

        val current = "https://cdn.example.com/releases/app.apk".toHttpUrl()
        assertNotNull(AppSelfUpdateUrlPolicy.resolveTrustedRedirectUrl(current, "/v2/app.apk"))
        assertNotNull(AppSelfUpdateUrlPolicy.resolveTrustedRedirectUrl(current, "https://mirror.example.com/app.apk"))

        val rejectedRedirects =
            listOf(
                "https://127.0.0.1/evil.apk",
                "https://[::1]/evil.apk",
                "https://169.254.169.254/latest/meta-data",
                "https://[::ffff:127.0.0.1]/evil.apk",
                "https://10.0.0.1/evil.apk",
                "https://cdn.example.com:8443/evil.apk",
                "http://cdn.example.com/downgrade.apk",
                "https://user:pass@cdn.example.com/evil.apk",
                "https://@cdn.example.com/evil.apk",
                "//127.0.0.1/evil.apk",
            )
        for (location in rejectedRedirects) {
            assertNull(
                "Expected redirect target to be rejected: $location",
                AppSelfUpdateUrlPolicy.resolveTrustedRedirectUrl(current, location),
            )
        }
    }

    /** Verifies `file_paths.xml` no longer exports the `app_updates/` cache directory via FileProvider. */
    @Test
    fun filePathsXmlDoesNotExposeAppUpdatesDirectory() {
        val doc =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(appModuleFile("src/main/res/xml/file_paths.xml"))
        val nodes = doc.documentElement.childNodes
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val name = element.getAttribute("name")
            val path = element.getAttribute("path")
            assertFalse("file_paths.xml must not declare name=app_updates", name == "app_updates")
            assertFalse("file_paths.xml must not expose path containing app_updates", "app_updates" in path)
        }
    }

    /** Verifies the Zapstore manifest declares `AppSelfUpdateInstallReceiver` non-exported without intent filters. */
    @Test
    fun zapstoreManifestRegistersNonExportedInstallReceiverWithoutIntentFilter() {
        val doc =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(appModuleFile("src/zapstore/AndroidManifest.xml"))
        val receivers = doc.getElementsByTagName("receiver")
        val matching =
            (0 until receivers.length)
                .mapNotNull { receivers.item(it) as? Element }
                .filter { it.getAttribute("android:name").endsWith("AppSelfUpdateInstallReceiver") }
        assertEquals("Expected one AppSelfUpdateInstallReceiver manifest declaration", 1, matching.size)
        val receiver = matching.single()
        assertEquals("false", receiver.getAttribute("android:exported"))
        assertEquals(0, receiver.getElementsByTagName("intent-filter").length)
    }

    /** Verifies PackageInstaller staging runs off Main, abandons stale sessions, and deletes APKs immediately. */
    @Test
    fun installerUsesPackageInstallerSessionApiAndDeletesCachedApkImmediately() {
        val installerSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateInstaller.kt")
        assertFalse("FileProvider" in installerSource)
        assertFalse("ACTION_VIEW" in installerSource)
        assertFalse("FLAG_GRANT_READ_URI_PERMISSION" in installerSource)

        val launchBody = installerSource.functionBody("launchInstall")
        assertTrue("packageInstaller" in launchBody)
        assertTrue("createSession" in launchBody)
        assertTrue("openSession" in launchBody)
        assertTrue("hooks.shouldCommit()" in launchBody)
        assertTrue("hooks.createStatusSender(" in launchBody)
        assertTrue("hooks.claimCommit()" in launchBody)
        assertTrue(launchBody.indexOf("hooks.createStatusSender(") < launchBody.indexOf("hooks.claimCommit()"))
        assertTrue("commit(" in launchBody)
        assertTrue("abandonSession" in launchBody)
        assertTrue("AppSelfUpdateStorage.deleteFile(apkFile)" in launchBody)

        assertTrue("MODE_FULL_INSTALL" in installerSource)
        assertTrue("setAppPackageName(context.packageName)" in installerSource)
        assertTrue("USER_ACTION_REQUIRED" in installerSource)
        assertTrue("setSize(" in installerSource)
        assertTrue("fsync(" in installerSource)
        assertTrue("AppSelfUpdateInstallReceiver::class.java" in installerSource)
        assertTrue("FLAG_MUTABLE" in installerSource)
        assertTrue("abandonStaleSessions" in installerSource)

        val storageSweepBody =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateStorage.kt")
                .functionBody("sweepStaleApks")
        assertTrue("AppSelfUpdateInstaller.abandonStaleSessions(context)" in storageSweepBody)

        val receiverSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateInstallReceiver.kt")
        assertTrue("readableInboundIntent" in receiverSource)
        assertTrue("IntentCompat.getParcelableExtra" in receiverSource)
        assertTrue("STATUS_PENDING_USER_ACTION" in receiverSource)
        assertTrue("FLAG_ACTIVITY_NEW_TASK" in receiverSource)
        assertTrue("abandonSession" in receiverSource)
        assertTrue("retainPendingConfirmation" in receiverSource)
        assertTrue("reportInstallFailure" in receiverSource)

        val flowSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/ZapstoreAppSelfUpdateFlow.kt")
        val flowLaunchBody = flowSource.functionBody("launchInstall")
        val flowStageBody = flowSource.functionBody("stageAndCommitInstall")
        assertTrue("launchOperation(" in flowLaunchBody)
        assertTrue("AppSelfUpdateStorage.deleteFile(apkFile)" in flowLaunchBody)
        assertTrue("Dispatchers.IO" in flowStageBody)
        assertTrue("verifyPackage(" in flowStageBody)
        assertTrue("installPackage(" in flowStageBody)
        assertTrue("shouldCommit" in flowStageBody)
        assertTrue("claimCommitOwnership" in flowStageBody)
        assertTrue("cancellable = false" in flowSource)
    }

    /** Verifies both asset event parsing and the HTTP downloader enforce strict URL and redirect hardening. */
    @Test
    fun downloaderAndAssetEventsEnforceStrictUrlAndRedirectHardening() {
        val assetEventsSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/ZapstoreAssetEvents.kt")
        assertTrue("AppSelfUpdateUrlPolicy.isTrustedDownloadUrl" in assetEventsSource)

        val downloaderSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateDownloader.kt")
        assertTrue("Proxy.NO_PROXY" in downloaderSource)
        assertTrue(".followRedirects(false)" in downloaderSource)
        assertTrue(".followSslRedirects(false)" in downloaderSource)
        assertTrue("strictDownloadUrlInterceptor" in downloaderSource)
        assertTrue("ssrfSafeDns" in downloaderSource)
        assertTrue("AppSelfUpdateUrlPolicy.parseTrustedDownloadUrl" in downloaderSource)
        assertTrue("AppSelfUpdateUrlPolicy.resolveTrustedRedirectUrl" in downloaderSource)
        assertTrue("AppSelfUpdateUrlPolicy.isTrustedDownloadUrl" in downloaderSource)
    }

    /** Verifies resume keeps the whole-file hash before publishing and binds kept parts to the signed asset. */
    @Test
    fun resumedDownloadsHashWholeFileAndKeepOnlyAssetBoundParts() {
        val downloaderSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateDownloader.kt")
        val streamBody = downloaderSource.functionBody("streamResponse")
        assertTrue(streamBody.indexOf("digestKeptBytes(") in 0 until streamBody.indexOf("streamAndDigestBody("))
        val publishBody = downloaderSource.functionBody("verifyAndPublish")
        assertTrue(publishBody.indexOf("constantTimeEqualsHex(") in 0 until publishBody.indexOf("renameTo("))

        val partialSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdatePartialDownload.kt")
        val recordBody = partialSource.functionBody("recordFor")
        assertTrue("asset.sha256Hex" in recordBody)
        assertTrue("asset.sizeBytes ?: return null" in recordBody)
        assertTrue("asset.downloadUrl" in recordBody)

        val sweepBody =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateStorage.kt")
                .functionBody("sweepStaleApks")
        assertTrue("AppSelfUpdatePartialDownload.sweep(" in sweepBody)
    }

    /** Verifies no local write in the downloader can pass for a lost connection that Retry would continue. */
    @Test
    fun localWriteFailuresAreReportedAsMissingStorage() {
        val writes = listOf("beginFresh(", "output.write(", ".copyTo(")
        val downloaderSource =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/AppSelfUpdateDownloader.kt")
        for (write in writes) {
            val lines = downloaderSource.lines().filter { write in it }
            assertTrue("Expected $write in the downloader", lines.isNotEmpty())
            assertTrue("$write must run inside writingPart", lines.all { "writingPart {" in it })
        }
        val opening = downloaderSource.substringAfter("private fun openPart(").substringBefore("/**")
        assertEquals("The part is opened in one place", 2, downloaderSource.split("FileOutputStream(").size)
        assertTrue("FileOutputStream(partial, append)" in opening)
        assertTrue("throw PartWriteException(error)" in opening)
        val messageBody =
            appModuleSource("src/zapstore/java/dev/ipf/whitenoise/android/updates/ZapstoreAppSelfUpdateFlow.kt")
                .functionBody("downloadFailureMessage")
        assertTrue("PartWriteException -> R.string.error_storage_full" in messageBody)
    }
}
