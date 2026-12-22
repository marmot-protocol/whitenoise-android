package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.media.verifiedMime
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import dev.ipf.whitenoise.android.state.resolveAttachmentPlaintext
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.settings.privacyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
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

    private val settings = privacyAppState(UsageDiagnosticsDecisionFfi.DECLINED).settings

    /** The file confirmation preference cannot bypass the separate installation warning. */
    @Test fun cancellingTheWarningNeverReachesTheInstallerChecks() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        settings.updateAskBeforeOpeningFiles(false)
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

    /** The prompt uses the verified type even when the sender supplied a different type. */
    @Test fun ordinaryFilesConfirmWithVerifiedTypeInsteadOfApkWarning() {
        val verifiedPdf = pdf("report.pdf")
        val result = open("spoof.html", "application/octet-stream", source = verifiedPdf)
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("report.pdf").assertExists()
        composeRule.onNodeWithText("PDF document (application/pdf)", substring = true).assertExists()
        assertFalse(result.isCompleted)
        assertNull(shadowApplication().peekNextStartedActivity())

        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).answer()
        assertEquals(OpenAttachmentResult.Opened, await(result))
        assertTrue(settings.askBeforeOpeningFiles)
        val launched = shadowApplication().nextStartedActivity
        assertNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals("application/pdf", launched.type)
    }

    /** Exercise the setting twice in one session, including a pending local file between verified opens. */
    @Test fun checkingOpenSkipsOnlyVerifiedFilesUntilTheSwitchIsRestored() {
        val first = open("one.pdf", "application/pdf", source = pdf("one.pdf"))
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).assertIsOff().answer()
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).answer()
        assertEquals(OpenAttachmentResult.Opened, await(first))
        assertFalse(settings.askBeforeOpeningFiles)
        val next = start("two.pdf", "application/pdf", pdf("two.pdf"))
        assertEquals(OpenAttachmentResult.Opened, await(next))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).assertDoesNotExist()
        val pending = start("pending.txt", "text/plain")
        awaitTag(EXTERNAL_OPEN_CANCEL_TAG)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(pending))
        settings.updateAskBeforeOpeningFiles(true)
        val restored = start("three.pdf", "application/pdf", pdf("three.pdf"))
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).assertIsOff()
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(restored))
    }

    /** Final platform validation may refuse a file after the reader checks the box. */
    @Test fun missingFileAtHandoffLeavesConfirmationOn() {
        val source = pdf("removed.pdf")
        val result = open("removed.pdf", "application/pdf", source = source)
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).answer()
        assertTrue(source.delete())
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).answer()
        assertEquals(OpenAttachmentResult.MissingArtifact, await(result))
        assertTrue(settings.askBeforeOpeningFiles)
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    /** Checking the box is provisional until the reader accepts the handoff. */
    @Test fun cancellingExternalOpenConfirmationLeavesFileUnopened() {
        val verifiedText = verifiedSource("notes.txt", AttachmentKindFfi.PLAIN_TEXT)
        val result = open("notes.txt", "text/plain", source = verifiedText)
        awaitTag(EXTERNAL_OPEN_CANCEL_TAG)
        composeRule.onNodeWithText("Text (text/plain)", substring = true).assertExists()

        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).answer()
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
        assertTrue(settings.askBeforeOpeningFiles)
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    /** A save-only verdict must still block dispatch when ordinary confirmation is off. */
    @Test fun refusedSaveOnlyFileSkipsExternalOpenConfirmation() {
        val archive =
            verifiedSource(
                fileName = "bundle.zip",
                kind = AttachmentKindFfi.ZIP,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                openClass = AttachmentOpenClassFfi.ARCHIVE,
            )
        settings.updateAskBeforeOpeningFiles(false)
        val result = open("bundle.zip", "application/zip", source = archive)
        assertEquals(OpenAttachmentResult.SaveOnly, await(result))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).assertDoesNotExist()
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    /** A disguised APK cannot reach an external viewer through a remembered choice. */
    @Test fun hiddenApkRefusesAsSaveOnlyWithoutOrdinaryConfirmation() {
        val hiddenApk =
            verifiedSource(
                fileName = "invoice.pdf",
                kind = AttachmentKindFfi.APK,
                declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS,
                openClass = AttachmentOpenClassFfi.RUNS_CODE,
                declaredMediaType = "application/pdf",
            )
        settings.updateAskBeforeOpeningFiles(false)
        val result = open("invoice.pdf", "application/pdf", source = hiddenApk)
        assertEquals(OpenAttachmentResult.SaveOnly, await(result))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).assertDoesNotExist()
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    /** Replacing the prompt must discard the previous checkbox state. */
    @Test fun aSecondOrdinaryOpenDeclinesTheUnansweredFirst() {
        val first = open("same.pdf", "application/pdf", source = pdf("same.pdf"))
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).answer()
        val second = start("same.pdf", "application/pdf", pdf("same.pdf"))
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(first))
        awaitTag(EXTERNAL_OPEN_CANCEL_TAG)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).assertIsOff()
        assertFalse(second.isCompleted)

        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(second))
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CANCEL_TAG).assertDoesNotExist()
    }

    /** A checked prompt loses authority as soon as the originating surface disappears. */
    @Test fun losingTheSurfaceBeforeOpenDiscardsTheCheckedChoice() {
        var visible = true
        val guard = AttachmentDispatchGuard(canDispatch = { visible })
        val result = open("view.pdf", "application/pdf", source = pdf("view.pdf"), dispatchGuard = guard)
        awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
        composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).answer()
        visible = false
        composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).answer()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
        assertTrue(settings.askBeforeOpeningFiles)
        assertNull(shadowApplication().peekNextStartedActivity())
    }

    /** Skipping the dialog leaves both dispatch guards in force. */
    @Test fun hiddenOrExpiredDestinationRefusesEvenWithPromptsOff() {
        settings.updateAskBeforeOpeningFiles(false)
        val hidden = AttachmentDispatchGuard(canDispatch = { false })
        val result = open("notes.pdf", "application/pdf", source = pdf("notes.pdf"), dispatchGuard = hidden)
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
        val id = "13".repeat(32)
        val fence = captureAttachmentRemovalFence(id, null)
        AttachmentCachePublication.fenceMessagePublications(listOf(id))
        val stale = AttachmentDispatchGuard(canDispatch = { true }, removalFence = fence)
        val expired = start("old.pdf", "application/pdf", pdf("old.pdf"), stale)
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(expired))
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

    /** A warm PDF must use fresh metadata without requesting its bytes from the source. */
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
            val refreshed = pdfVerdict.copy(fileName = "current.pdf")
            var lookups = 0
            var sources = 0
            var invalidate = false

            /** Count source acquisitions separately from the descriptor query for this open. */
            suspend fun reopen(verdict: AttachmentVerificationFfi?) =
                materializeDocumentAttachmentSource(
                    context = context,
                    accountRef = "acct-verify-hit",
                    messageIdHex = "22".repeat(32),
                    attachmentIndex = 0,
                    reference = reference,
                    requireVerification = true,
                    resolveVerification = {
                        lookups++
                        if (invalidate) {
                            AttachmentCachePublication.fenceMessagePublications(listOf("22".repeat(32)))
                            assertTrue(first.delete())
                        }
                        AttachmentLocalAssetFfi("fresh", 4uL, verdict)
                    },
                ) {
                    sources++
                    AttachmentPlaintext.Bytes(byteArrayOf(5, 6, 7, 8), verdict)
                }

            val second = reopen(refreshed)
            assertEquals("application/pdf", first.documentVerification?.verifiedMime)
            assertEquals(refreshed, second.documentVerification)
            assertEquals(first.path, second.path)
            assertEquals(1, lookups)
            assertEquals("No body reads or source leases on a warm open", 0, sources)

            assertTrue(runCatching { reopen(null) }.exceptionOrNull() is java.io.IOException)
            assertEquals(1, sources)
            assertTrue(first.delete())
            assertEquals(first.path, reopen(refreshed).path)
            assertEquals(2, sources)
            assertTrue(first.isFile)
            val mismatch = pdfVerdict.copy(declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS)
            assertEquals(mismatch, reopen(mismatch).documentVerification)
            assertEquals(3, sources)
            invalidate = true
            assertTrue(runCatching { reopen(refreshed) }.exceptionOrNull() is java.io.IOException)
            assertEquals(3, sources)
        }

    /** A saved viewer file alone cannot make the library's download action complete. */
    @Test fun firstDownloadTapRequeuesAnEvictedSourceEvenWhenTheSavedViewerRemains() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        MediaDownloadIntegrationFixture().use { fixture ->
            val controller = fixture.groupController()
            val request = MediaDownloadIntegrationFixture.request(0)
            val ref = MediaDownloadIntegrationFixture.reference(0)
            val id = request.messageIdHex
            assertTrue(fixture.state.cacheMediaPlaintext(request.cacheKey(), byteArrayOf(1, 2, 3, 4)))

            /** Save and the library's download action both fetch without an external-open verdict. */
            fun download(): File {
                val file =
                    scope.async {
                        materializeDocumentFile(context, controller, id, 0, ref, null, requireVerification = false)
                    }
                return await(file)
            }

            val saved = download()
            assertTrue(saved.isFile)
            assertNull(saved.documentVerification)
            await(scope.async { controller.evictCachedAttachment(id, 0) })
            assertFalse(await(scope.async { controller.hasCachedAttachmentAfterHydration(id, 0) }))
            fixture.state.clearInteractiveAttachmentDownloadIntent(request)
            assertFalse(fixture.state.hasInteractive(request))

            assertEquals(saved.path, download().path)
            assertTrue(fixture.state.hasInteractive(request))
        }
    }

    /** Exercise both the controller and the native descriptor boundary on a real cache hit. */
    @Test fun warmViewerSkipsNativeBodyAndRejectsAnAccountSwitchDuringLookup() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        MediaDownloadIntegrationFixture().use { fixture ->
            fixture.retainNatively(0, byteArrayOf(1, 2, 3, 4))
            val controller = fixture.groupController()
            val request = MediaDownloadIntegrationFixture.request(0)
            val id = request.messageIdHex
            val reference = MediaDownloadIntegrationFixture.reference(0)

            /** Use the same controller path as the bubble and the attachment library. */
            fun view() = await(scope.async { materializeDocumentFile(context, controller, id, 0, reference, null) })

            val first = view()
            assertTrue(fixture.nativeAssetReads.get() > 0)
            fixture.state.clearInteractiveAttachmentDownloadIntent(request)
            fixture.nativeAssetReads.set(0)
            var probes = 0
            fixture.onLocalAssetProbe = { probes++ }
            assertEquals(first.path, view().path)
            assertTrue(probes > 0)
            assertFalse(fixture.state.hasInteractive(request))
            assertEquals(0, fixture.nativeAssetReads.get())
            fixture.onLocalAssetProbe = { fixture.activateAccount("replacement") }
            assertTrue(runCatching { view() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertEquals(0, fixture.nativeAssetReads.get())
        }
    }

    @Test fun hostCacheHitResolvesNativeVerdictForExternalOpenAndLetsSaveExportLocalCopy() =
        runBlocking {
            val payload = byteArrayOf(1, 2, 3, 4)
            val pdfVerdict =
                AttachmentVerificationFfi(
                    kind = AttachmentKindFfi.PDF,
                    declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                    openClass = AttachmentOpenClassFfi.DOCUMENT,
                    declaredMediaType = "application/pdf",
                    fileName = "sent.pdf",
                )
            // Save path (loadVerification = null) exports the host-cached bytes directly.
            val forSave =
                resolveAttachmentPlaintext(
                    loadMemory = { payload },
                    loadDisk = { _, _ -> error("memory hit must skip disk") },
                    cacheMemory = {},
                    clearInteractiveIntent = {},
                    loadMiss = { error("save must not download on host cache hit") },
                )
            assertNull(forSave.verification)
            assertTrue((forSave as AttachmentPlaintext.Bytes).bytes.contentEquals(payload))

            // External open path attaches MDK's retained verdict on a host cache hit without downloading.
            val forOpen =
                resolveAttachmentPlaintext(
                    loadMemory = { payload },
                    loadDisk = { _, _ -> error("memory hit must skip disk") },
                    cacheMemory = {},
                    clearInteractiveIntent = {},
                    loadVerification = { pdfVerdict },
                    loadMiss = { error("retained verdict must not trigger download") },
                )
            assertEquals("application/pdf", forOpen.verification?.verifiedMime)

            // If MDK has no retained verdict for a host-only cache hit, fall through to MDK acquisition.
            var missCalls = 0
            val fallback =
                resolveAttachmentPlaintext(
                    loadMemory = { payload },
                    loadDisk = { _, _ -> null },
                    cacheMemory = {},
                    clearInteractiveIntent = {},
                    loadVerification = { null },
                    loadMiss = {
                        missCalls++
                        AttachmentPlaintext.Bytes(payload, pdfVerdict)
                    },
                )
            assertEquals(1, missCalls)
            assertEquals("application/pdf", fallback.verification?.verifiedMime)
        }

    /** Expiry must release the cached file and discard the provisional choice together. */
    @Test fun expiringSourceMessageDismissesConfirmationReleasesFileAndBlocksDispatch() {
        val messageId = "ab".repeat(32)
        val ciphertextHash = "cd".repeat(32)
        val verifiedPdf = pdf("disappearing.pdf")
        val previousExecutor = AttachmentPlaintextCache.purgeOnReleaseExecutor
        AttachmentPlaintextCache.purgeOnReleaseExecutor = java.util.concurrent.Executor { it.run() }
        try {
            val fence = captureAttachmentRemovalFence(messageId, ciphertextHash)
            val result =
                open(
                    fileName = "disappearing.pdf",
                    mediaType = "application/pdf",
                    source = verifiedPdf,
                    dispatchGuard = AttachmentDispatchGuard(canDispatch = { true }, removalFence = fence),
                )
            awaitTag(EXTERNAL_OPEN_CONFIRM_TAG)
            composeRule.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG).answer()
            // Simulates purge during open prompt: deferred deletion keeps the file until the hold is released.
            AttachmentPlaintextCache.deleteNowOrOnRelease(verifiedPdf)
            assertTrue("dialog hold must defer deletion until expiry releases it", verifiedPdf.exists())

            // Disappearing message expires while the library stays open.
            AttachmentCachePublication.fenceMessagePublications(listOf(messageId), listOf(ciphertextHash))
            assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
            composeRule.onNodeWithTag(EXTERNAL_OPEN_CONFIRM_TAG).assertDoesNotExist()
            assertTrue(settings.askBeforeOpeningFiles)
            assertFalse("releasing the prompt on expiry must delete the deferred file", verifiedPdf.exists())
            assertNull(shadowApplication().peekNextStartedActivity())
        } finally {
            AttachmentPlaintextCache.purgeOnReleaseExecutor = previousExecutor
        }
    }

    /** Recheck message lifetime before handing the file to Android. */
    @Test fun expiredFenceBeforeDispatchBlocksExternalOpen() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Application>()
            val messageId = "ef".repeat(32)
            val verifiedPdf = pdf("expired.pdf")
            val fence = captureAttachmentRemovalFence(messageId, null)
            AttachmentCachePublication.fenceMessagePublications(listOf(messageId))
            val result =
                openAttachmentExternally(
                    context = context,
                    source = verifiedPdf,
                    mediaType = "application/pdf",
                    fileName = "expired.pdf",
                    dispatchGuard = AttachmentDispatchGuard(canDispatch = { true }, removalFence = fence),
                )
            assertEquals(OpenAttachmentResult.DestinationNotVisible, result)
            assertNull(shadowApplication().peekNextStartedActivity())
        }

    @Test fun openOverlappingPendingSaveReceivesNativeVerdictOrRefusesWithoutInheritingSaveFile() =
        runBlocking {
            val reference = testInvoiceReference()
            val payload = "PK\u0003\u0004zip-archive".toByteArray()
            val saveEntered = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val saveOnlyVerdict =
                AttachmentVerificationFfi(
                    kind = AttachmentKindFfi.APK,
                    declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS,
                    openClass = AttachmentOpenClassFfi.RUNS_CODE,
                    declaredMediaType = reference.mediaType,
                    fileName = reference.fileName,
                )

            val saveJob =
                async {
                    materializeInvoice(reference, requireVerification = false) {
                        saveEntered.complete(Unit)
                        releaseSave.await()
                        AttachmentPlaintext.Bytes(payload, verification = null)
                    }
                }
            saveEntered.await()

            // Verified Open overlapping Save must run its own verified flight and preserve the refusal verdict.
            val verifiedOpenFile =
                materializeInvoice(reference, requireVerification = true) {
                    AttachmentPlaintext.Bytes(payload, verification = saveOnlyVerdict)
                }
            assertEquals(saveOnlyVerdict, verifiedOpenFile.documentVerification)
            val openResult = open(reference.fileName, reference.mediaType, source = verifiedOpenFile)
            assertEquals(OpenAttachmentResult.SaveOnly, await(openResult))
            assertNull(shadowApplication().peekNextStartedActivity())

            // Unverified Open overlapping the same pending Save must fail closed instead of inheriting Save's file.
            val unverifiedOpenError =
                runCatching {
                    materializeInvoice(reference, requireVerification = true) {
                        AttachmentPlaintext.Bytes(payload, verification = null)
                    }
                }.exceptionOrNull()
            assertTrue(unverifiedOpenError is java.io.IOException)

            releaseSave.complete(Unit)
            val savedFile = saveJob.await()
            assertTrue(savedFile.exists())
            assertNull(savedFile.documentVerification)
        }

    private suspend fun materializeInvoice(
        reference: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
        requireVerification: Boolean,
        resolveSource: suspend () -> AttachmentPlaintext,
    ): File =
        materializeDocumentAttachmentSource(
            context = ApplicationProvider.getApplicationContext<Application>(),
            accountRef = "alice",
            messageIdHex = "55".repeat(32),
            attachmentIndex = 0,
            reference = reference,
            requireVerification = requireVerification,
            resolveSource = resolveSource,
        )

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
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides false,
                    LocalExternalOpenSettings provides settings,
                ) {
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

    /** Create a verified PDF that qualifies for the remembered choice. */
    private fun pdf(name: String) =
        verifiedSource(
            fileName = name,
            kind = AttachmentKindFfi.PDF,
            declaredMediaType = "application/pdf",
        )

    /** Seed a native verdict for the test file so the opener follows the verified-file path. */
    private fun verifiedSource(
        fileName: String,
        kind: AttachmentKindFfi,
        declaredMatch: AttachmentDeclaredMatchFfi = AttachmentDeclaredMatchFfi.MATCHES,
        openClass: AttachmentOpenClassFfi = AttachmentOpenClassFfi.DOCUMENT,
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
    private fun <T> await(result: Deferred<T>): T {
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
