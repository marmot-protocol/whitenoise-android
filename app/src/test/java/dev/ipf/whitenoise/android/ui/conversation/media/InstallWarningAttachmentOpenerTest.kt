package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.media.verifiedMime
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Shared Media and the attachment library open files through [rememberInstallWarningAttachmentOpener]: an Android
 * package reaches the installer checks only after the reader confirms the install warning, and ordinary files confirm
 * with their verified type before dispatching `ACTION_VIEW`. Refused `SaveOnly` files skip confirmation altogether.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class InstallWarningAttachmentOpenerTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val folder = TemporaryFolder()

    @Test fun cancellingTheWarningNeverReachesTheInstallerChecks() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        val result = open("wallet.apk", "application/octet-stream")
        composeRule.onNodeWithText("This file is an Android app.", substring = true).assertExists()
        assertFalse(result.isCompleted)

        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
    }

    @Test fun continuingHandsThePackageToTheInstallerChecks() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        val result = open("photo.png", "application/vnd.android.package-archive")
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).answer()
        assertEquals(OpenAttachmentResult.InvalidPackage, await(result))
    }

    @Test fun theWarningNamesTheSenderWhenTheCallerKnowsIt() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        open("wallet.apk", "application/vnd.android.package-archive", sender = "Alice")
        composeRule.onNodeWithText("Alice sent this Android app.", substring = true).assertExists()
    }

    @Test fun aSecondPackageOpenDeclinesTheUnansweredFirst() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        val first = open("first.apk", "application/vnd.android.package-archive")
        val second = start("second.apk", "application/vnd.android.package-archive")
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(first))
        assertFalse(second.isCompleted)

        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(second))
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CANCEL_TAG).assertDoesNotExist()
    }

    @Test fun ordinaryFilesConfirmWithVerifiedTypeInsteadOfApkWarning() {
        val verifiedPdf =
            verifiedSource(
                fileName = "report.pdf",
                kind = AttachmentKindFfi.PDF,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                openClass = AttachmentOpenClassFfi.DOCUMENT,
            )
        val result = open("spoof.html", "application/octet-stream", source = verifiedPdf)
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("report.pdf").assertExists()
        composeRule.onNodeWithText("PDF document (application/pdf)", substring = true).assertExists()
        assertFalse(result.isCompleted)
        assertNull(shadowApplication().peekNextStartedActivity())

        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).answer()
        assertEquals(OpenAttachmentResult.Opened, await(result))
        val launched = shadowApplication().nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals("application/pdf", launched.type)
    }

    @Test fun cancellingExternalOpenConfirmationLeavesFileUnopened() {
        val verifiedText =
            verifiedSource(
                fileName = "notes.txt",
                kind = AttachmentKindFfi.PLAIN_TEXT,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                openClass = AttachmentOpenClassFfi.DOCUMENT,
            )
        val result = open("notes.txt", "text/plain", source = verifiedText)
        awaitTag(EXTERNAL_OPEN_CANCEL_TAG)
        composeRule.onNodeWithText("Text (text/plain)", substring = true).assertExists()

        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    @Test fun refusedSaveOnlyFileSkipsExternalOpenConfirmation() {
        val archive =
            verifiedSource(
                fileName = "bundle.zip",
                kind = AttachmentKindFfi.ZIP,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                openClass = AttachmentOpenClassFfi.ARCHIVE,
            )
        val result = open("bundle.zip", "application/zip", source = archive)
        assertEquals(OpenAttachmentResult.SaveOnly, await(result))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).assertDoesNotExist()
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    @Test fun hiddenApkRefusesAsSaveOnlyWithoutOrdinaryConfirmation() {
        val hiddenApk =
            verifiedSource(
                fileName = "invoice.pdf",
                kind = AttachmentKindFfi.APK,
                declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS,
                openClass = AttachmentOpenClassFfi.RUNS_CODE,
                declaredMediaType = "application/pdf",
            )
        val result = open("invoice.pdf", "application/pdf", source = hiddenApk)
        assertEquals(OpenAttachmentResult.SaveOnly, await(result))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).assertDoesNotExist()
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    @Test fun aSecondOrdinaryOpenDeclinesTheUnansweredFirst() {
        val first = open("first.txt", "text/plain")
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        val second = start("second.txt", "text/plain")
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(first))
        awaitTag(EXTERNAL_OPEN_CANCEL_TAG)
        assertFalse(second.isCompleted)

        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(second))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).assertDoesNotExist()
    }

    @Test fun hiddenDestinationSuppressesExternalOpenConfirmation() {
        val result =
            open(
                fileName = "notes.txt",
                mediaType = "text/plain",
                dispatchGuard = AttachmentDispatchGuard(canDispatch = { false }),
            )
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).assertDoesNotExist()
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    @Test fun verifiedMaterializationRefusesMissingNativeVerdictEvenWhenUnverifiedCacheExists() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Application>()
            val reference = testInvoiceReference()
            // Pre-populate an unverified cache entry; requireVerification = true must never short-circuit to it.
            val unverified =
                materializeDocumentAttachmentSource(
                    context = context,
                    accountRef = "acct-verify",
                    messageIdHex = "11".repeat(32),
                    attachmentIndex = 0,
                    reference = reference,
                    requireVerification = false,
                ) { AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4)) }
            assertNull(unverified.documentVerification)

            val missingVerdict =
                runCatching {
                    materializeDocumentAttachmentSource(
                        context = context,
                        accountRef = "acct-verify",
                        messageIdHex = "11".repeat(32),
                        attachmentIndex = 0,
                        reference = reference,
                        requireVerification = true,
                    ) { AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4)) }
                }.exceptionOrNull()
            assertTrue("missing verification must refuse materialization", missingVerdict is java.io.IOException)
        }

    @Test fun reopeningVerifiedDocumentPreservesNativeVerdictAcrossCacheHits() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Application>()
            val reference = testInvoiceReference()
            val pdfVerdict =
                AttachmentVerificationFfi(
                    kind = AttachmentKindFfi.PDF,
                    declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                    openClass = AttachmentOpenClassFfi.DOCUMENT,
                    declaredMediaType = "application/pdf",
                    fileName = "invoice.pdf",
                )
            val first =
                materializeDocumentAttachmentSource(
                    context = context,
                    accountRef = "acct-verify-hit",
                    messageIdHex = "22".repeat(32),
                    attachmentIndex = 0,
                    reference = reference,
                    requireVerification = true,
                ) {
                    val leaseFile = folder.newFile("lease1.pdf").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
                    AttachmentPlaintext.Lease(DiskByteCacheLease(leaseFile), pdfVerdict)
                }
            val second =
                materializeDocumentAttachmentSource(
                    context = context,
                    accountRef = "acct-verify-hit",
                    messageIdHex = "22".repeat(32),
                    attachmentIndex = 0,
                    reference = reference,
                    requireVerification = true,
                ) {
                    val leaseFile = folder.newFile("lease2.pdf").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
                    AttachmentPlaintext.Lease(DiskByteCacheLease(leaseFile), pdfVerdict)
                }
            assertEquals("application/pdf", first.documentVerification?.verifiedMime)
            assertEquals("application/pdf", second.documentVerification?.verifiedMime)
            assertEquals(first.path, second.path)
        }

    private fun testInvoiceReference() =
        MediaDownloadIntegrationFixture.reference(0).copy(
            mediaType = "application/octet-stream",
            fileName = "invoice.bin",
            displayName = "invoice.bin",
        )

    private lateinit var opener: AttachmentOpener

    // Unconfined: the opener resumes right where the dialog answers it, with no dependence on which
    // dispatcher other tests in the same JVM left behind.
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    private fun open(
        fileName: String,
        mediaType: String,
        sender: String? = null,
        source: File? = null,
        dispatchGuard: AttachmentDispatchGuard? = null,
    ): Deferred<OpenAttachmentResult> {
        composeRule.setContent {
            WhiteNoiseTheme {
                // Without motion the dialog accepts a tap and answers at once, whatever animation state earlier tests
                // in this JVM left behind.
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                    opener = rememberInstallWarningAttachmentOpener(sender)
                }
            }
        }
        composeRule.waitForIdle()
        return start(fileName, mediaType, source, dispatchGuard)
    }

    private fun start(
        fileName: String,
        mediaType: String,
        source: File? = null,
        dispatchGuard: AttachmentDispatchGuard? = null,
    ): Deferred<OpenAttachmentResult> {
        val file = source ?: sharedCacheFile(fileName)
        val result = scope.async { opener(file, mediaType, fileName, null, dispatchGuard) }
        composeRule.waitForIdle()
        return result
    }

    private fun sharedCacheFile(fileName: String): File {
        val sharedDir = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "shared_media")
        sharedDir.mkdirs()
        return File(sharedDir, "test_${System.nanoTime()}_$fileName").apply { writeText("content") }
    }

    private fun verifiedSource(
        fileName: String,
        kind: AttachmentKindFfi,
        declaredMatch: AttachmentDeclaredMatchFfi,
        openClass: AttachmentOpenClassFfi,
        declaredMediaType: String = "application/octet-stream",
    ): File =
        VerifiedDocument(
            file = sharedCacheFile(fileName),
            verification =
                AttachmentVerificationFfi(
                    kind = kind,
                    declaredMatch = declaredMatch,
                    openClass = openClass,
                    declaredMediaType = declaredMediaType,
                    fileName = fileName,
                ),
        )

    private fun shadowApplication() = shadowOf(ApplicationProvider.getApplicationContext<Application>())

    /**
     * Runs the button's click action directly. A synthesized touch depends on where the dialog window lands, and on CI
     * that tap could miss the button.
     */
    private fun SemanticsNodeInteraction.answer() {
        performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun awaitTag(tag: String) {
        val deadline = System.nanoTime() + AWAIT_TIMEOUT_NANOS
        while (composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() && System.nanoTime() < deadline) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(AWAIT_POLL_MILLIS)
        }
        composeRule.onNodeWithTag(tag).assertExists()
    }

    /**
     * The dialog hands its answer over from an effect after it closes, so each pass advances a Compose frame as well as
     * the main looper. `waitUntil` alone idles only the looper, and the answer would then never arrive.
     */
    private fun await(result: Deferred<OpenAttachmentResult>): OpenAttachmentResult {
        val deadline = System.nanoTime() + AWAIT_TIMEOUT_NANOS
        while (!result.isCompleted && System.nanoTime() < deadline) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            if (!result.isCompleted) Thread.sleep(AWAIT_POLL_MILLIS)
        }
        assertTrue("the opener never answered", result.isCompleted)
        return runBlocking { result.await() }
    }

    private companion object {
        const val AWAIT_TIMEOUT_NANOS = 5_000_000_000L
        const val AWAIT_POLL_MILLIS = 10L
    }
}
