package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.OutgoingMediaNames
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SENDER_PICKS_AUTHORITY
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.composerSender
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.GENUINE_LARGE_FILE_BYTES
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.draftContent
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.fileUploadResult
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.realAdmissionController
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.sparseDocPick
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedDescriptor
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedPick
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.stripKotlinComments
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.AGENT_HEX
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.AGENT_NPUB
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.GROUP_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.SHARED_DOC_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyAppState
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyController
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyRecord
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.stagedComposer
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPickProvider
import dev.ipf.whitenoise.android.ui.conversation.media.safeDocumentDisplayName
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Invariant gate for #5640: staged attachment replies match their authoritative composer draft when send preparation
 * scrubs PDF metadata, translates or auto-addresses the caption to the chat's chosen agent, clamps legacy overlong
 * filenames, or expands repeated picks of one composer document URI; rollback and pre-acceptance failures restore
 * original bytes and text intact; genuine concurrent edits fail closed; and outgoing filenames obey MDK V2's
 * 255 UTF-8 byte ceiling under strict UTF-8 encoding.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class MediaReplyDraftAdmissionCoverageTest {
    @get:Rule val tempDir = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Clears shared agent preferences between tests. */
    @Before
    fun clearPreferences() {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Scrubbed PDF replies, agent-addressed captions, and duplicate document picks all admit cleanly end-to-end. */
    @Test
    fun scrubbedPdfAgentAddressedAndDuplicateDocumentRepliesAdmitWithoutFalseConflict() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            assertTrue(PdfMetadataScrubber.inspect(rawPdf) is PdfMetadataResult.Removable)
            val pdfFile = File.createTempFile("reply-scrubbed", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "e4".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
            val state = replyAppState(context, dispatcher, boundary)
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, AGENT_HEX)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                val staged =
                    stagedComposer(
                        context,
                        state,
                        controller,
                        backgroundScope,
                        listOf(pdfUri, pdfUri),
                        mapOf(pdfUri.toString() to SHARED_DOC_ID),
                    )
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[pdfUri])
                assertEquals(SHARED_DOC_ID, prepared.nativeDraftAttachmentId)
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(state)

                assertTrue("scrubbed duplicate PDF agent-addressed reply must admit", outcome.await())
                val expectedCaption = "@$AGENT_NPUB review this"
                assertEquals(expectedCaption, boundary.stagedCaption)
                assertEquals(expectedCaption, boundary.admittedCaption)
                assertEquals(target, boundary.admittedReplyTarget)
                assertEquals(2, boundary.uploadedPayloads.size)
                assertEquals(2, boundary.stagedAttachments.size)
                assertEquals(SHARED_DOC_ID, boundary.stagedAttachments[0].id)
                assertTrue(boundary.stagedAttachments[1].id.startsWith(DOCUMENT_ATTACHMENT_ID_PREFIX))
                assertFalse(boundary.stagedAttachments[0].id == boundary.stagedAttachments[1].id)
                boundary.uploadedPayloads.forEach { uploaded ->
                    assertFalse("uploaded PDF must be scrubbed", rawPdf.contentEquals(uploaded))
                    assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(uploaded))
                }
                boundary.stagedAttachments.zip(boundary.uploadedPayloads).forEach { (stagedItem, uploaded) ->
                    assertTrue(stagedItem.plaintext.contentEquals(uploaded))
                }
                assertNull("native draft must be consumed on matching revision", boundary.currentDraft)
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A genuine concurrent edit — even equal to the addressed caption — still fails closed with zero uploads. */
    @Test
    fun concurrentDraftEditStillRejectsAgentAddressedAttachmentReply() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val docFile = File.createTempFile("reply-conflict", ".txt").apply { writeText("payload") }
            val docUri = Uri.fromFile(docFile)
            val target = "e5".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
            val state = replyAppState(context, dispatcher, boundary)
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, AGENT_HEX)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                val staged =
                    stagedComposer(
                        context,
                        state,
                        controller,
                        backgroundScope,
                        listOf(docUri),
                        mapOf(docUri.toString() to SHARED_DOC_ID),
                    )
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[docUri])
                for (concurrentText in listOf("edited on another device", "@$AGENT_NPUB review this")) {
                    boundary.installDraft(concurrentText, listOf(SHARED_DOC_ID to prepared))
                    val outcome = CompletableDeferred<Boolean>()
                    staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                    joinMutations(state)

                    assertFalse("concurrent draft '$concurrentText' must be rejected", outcome.await())
                    assertTrue("no upload may start on draft conflict", boundary.uploadedPayloads.isEmpty())
                    assertEquals(AppText.Resource(R.string.media_reply_draft_conflict), state.toast?.title)
                }
            } finally {
                docFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Cancelling a pending scrubbed PDF reply during upload removes the pending upload before MDK admission, yet
     * retains the staging record long enough for rollback to restore the original PDF and prior reply target so
     * selecting a different message and sending succeeds without hitting a draft conflict.
     */
    @Test
    fun cancellingPendingScrubbedPdfReplyDuringUploadRestoresDraftAndAllowsNewTargetSend() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("reply-cancel-upload", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val targetA = "e6".repeat(32)
            val targetB = "e7".repeat(32)
            val uploadStarted = CountDownLatch(1)
            val releaseUpload = CountDownLatch(1)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = "")
            val state = replyAppState(context, dispatcher, boundary)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(targetA)
                val docIds = mapOf(pdfUri.toString() to SHARED_DOC_ID)
                val staged = stagedComposer(context, state, controller, backgroundScope, listOf(pdfUri), docIds)
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[pdfUri])
                boundary.installDraft("initial", listOf(SHARED_DOC_ID to prepared), replyTo = null)
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    uploadStarted.countDown()
                    check(releaseUpload.await(5, TimeUnit.SECONDS))
                }

                val firstAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("initial"), firstAttempt::complete)
                awaitLatchWithScheduler(uploadStarted, testScheduler)
                assertTrue(controller.deleteMessage(controller.timeline.single().record))
                releaseUpload.countDown()
                joinMutations(state)

                assertFalse("cancelled upload must release composer claim", firstAttempt.await())
                assertNull("cancel must restore prior null reply target", boundary.currentDraft?.replyToMessageIdHex)
                assertEquals("initial", boundary.currentDraft?.content)
                assertTrue("cancel must restore raw PDF", rawPdf.contentEquals(boundary.draftBodies[SHARED_DOC_ID]))

                controller.replyingTo = replyRecord(targetB)
                val secondAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("initial"), secondAttempt::complete)
                joinMutations(state)
                assertTrue("sending to targetB after cancel must succeed", secondAttempt.await())
                assertEquals(targetB, boundary.admittedReplyTarget)
            } finally {
                releaseUpload.countDown()
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Pumps [scheduler] until [latch] opens so an IO-dispatched upload reaches its in-flight hook. */
    private fun awaitLatchWithScheduler(
        latch: CountDownLatch,
        scheduler: kotlinx.coroutines.test.TestCoroutineScheduler,
    ) {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!latch.await(10, TimeUnit.MILLISECONDS) && System.nanoTime() < deadlineNanos) {
            scheduler.runCurrent()
        }
        assertEquals("upload must start before cancel", 0L, latch.count)
    }

    /** Declining rollback after uncertain admission must not clear the staged reply identity kept for acceptance. */
    @Test
    fun declinedRollbackPreservesStagedReplyForAcceptanceCleanup() {
        val staged = MediaReplyDraft(ConversationMediaSendFixtures.mediaReplyRevisionStub(), null, listOf("doc-1"))
        val retained =
            RetainedMediaUpload(
                attachments = listOf(PendingAttachment(byteArrayOf(1), "application/pdf", "a.pdf")),
                caption = null,
                replyTarget = "e8".repeat(32),
                stagedReplyDraft = staged,
            )
        retained.retainStagedReplyForAcceptanceOnly()
        assertNull(
            "rollback must be declined after retainStagedReplyForAcceptanceOnly",
            retained.takeStagedReplyForRollback(),
        )
        assertSame(
            "declined rollback must keep staged reply identity for acceptance cleanup",
            staged,
            retained.takeStagedReplyForAcceptance(),
        )
        assertNull("acceptance take must be one-shot", retained.takeStagedReplyForAcceptance())
    }

    /**
     * When an uncertain admission forgets uploaded references and a later Retry recovers the MDK-owned send inside
     * uploadComposerSend (bypassing publishQueuedMedia), owned-send recovery still consumes matching sent draft rows.
     */
    @Test
    fun ownedSendRecoveryOnRetryConsumesRetainedStagedReplyDraft() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("reply-owned-recover", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "e9".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
            val state = replyAppState(context, dispatcher, boundary)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                val docIds = mapOf(pdfUri.toString() to SHARED_DOC_ID)
                val staged = stagedComposer(context, state, controller, backgroundScope, listOf(pdfUri, pdfUri), docIds)
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[pdfUri])
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    state.messageDraftRepository.coordinated.acceptMutation(ACCOUNT_REF, GROUP_ID)
                    boundary.saveConcurrentEdit(content = "next message")
                }
                boundary.onAdmitReply = {
                    boundary.onAdmitReply = null
                    boundary.localSendStatusHandler = { error("transient status probe failure") }
                    throw MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL)
                }

                val firstAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), firstAttempt::complete)
                joinMutations(state)
                assertFalse(firstAttempt.await())
                assertEquals(2, boundary.currentDraft?.mediaAttachments?.size)

                // Retry recovers MDK ownership inside uploadComposerSend without re-entering publishQueuedMedia.
                boundary.localSendStatusHandler = {
                    LocalSendStatusFfi.Completed(pendingLocalSend(listOf("confirmed-reply")))
                }
                boundary.onAdmitReply = { error("owned-send recovery must not re-admit via publishQueuedMedia") }
                controller.retryFailedSend(controller.timeline.single())
                joinMutations(state)

                assertEquals("next message", boundary.currentDraft?.content)
                assertNull(boundary.currentDraft?.replyToMessageIdHex)
                assertEquals(0, boundary.currentDraft?.mediaAttachments?.size)
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Pins raw-caption and captured route-guard threading across the composer, sender, and collection paths. */
    @Test
    fun attachmentReplyCaptionAndRouteThreadingStayWired() {
        val composerBar = appModuleSource("$CONVERSATION/composer/ComposerBar.kt").functionBody("ComposerBar")
        assertTrue(
            "ComposerBar must pass pre-translation acceptanceToken.text into submissionFor",
            "modelCheck.submissionFor(outgoing, acceptanceToken" in composerBar,
        )
        val stagedSource = appModuleSource("$CONVERSATION/ConversationStagedAttachments.kt")
        val confirmBody = stagedSource.functionBody("confirmAndSend")
        assertTrue("confirmAndSend must thread pre-transform draftText", "caption.draftText" in confirmBody)
        assertTrue(
            "confirmAndSend must guard queue admission with sameRoute and caption.isCurrent",
            "sameRoute() && caption.isCurrent()" in confirmBody,
        )
        assertTrue(
            "sendWithCaption must forward admission to sendStagedAttachments",
            "admission=admission.copy(" in stagedSource.functionBody("sendWithCaption").filterNot(Char::isWhitespace),
        )
        val senderSource = appModuleSource("$CONVERSATION/ConversationMediaSender.kt")
        assertTrue(
            "sendStagedAttachments must forward admission",
            "admission = admission.copy(" in senderSource.functionBody("sendStagedAttachments"),
        )
        assertTrue(
            "restored attachments must clamp legacy overlong filenames during preparation",
            "withSafeUploadFileName()" in senderSource,
        )
        val collectionLaunch = appModuleSource("$CONVERSATION/AttachmentCollectionLaunch.kt")
        assertTrue(
            "startCollectionSend must route admission through admitCollectionOperation",
            "appState.admitCollectionOperation(" in collectionLaunch.functionBody("startCollectionSend"),
        )
        val collectionSources = appModuleSource("$CONVERSATION/AttachmentCollectionDraftSources.kt")
        val admitBody = collectionSources.functionBody("admitCollectionOperation")
        assertTrue(
            "admitCollectionOperation must check canQueue before IO",
            "if (!canQueue()) return CollectionAdmissionResult.ROUTE_CHANGED" in admitBody,
        )
        assertTrue(
            "admitCollectionOperation must discard unstarted operation if route changed during IO",
            "attachmentCollections.discard(operation.id, keepOriginals = true)" in admitBody,
        )
        assertTrue(
            "reconcileDraftSends must drain deferred accepted-reply cleanups",
            "reconcilePendingAcceptedReplyCleanups(" in collectionSources.functionBody("reconcileDraftSends"),
        )
        val seedingSource = appModuleSource("$CONVERSATION/ConversationAttachmentSeeding.kt")
        assertTrue(
            "seedPreparedAttachments must recheck admission.canQueue() on reply admission",
            "admission.canQueue()" in seedingSource.functionBody("seedPreparedAttachments"),
        )
    }

    /** Pins pre-acceptance rollback, late-draft cleanup gating, matching guards, and strict UTF-8 filename capping. */
    @Test
    fun rollbackMatchingAndUtf8FilenameCapStayWired() {
        val seedingSource = appModuleSource("$CONVERSATION/ConversationAttachmentSeeding.kt")
        val settleBody = seedingSource.functionBody("settleStagedUpload")
        assertTrue("settleStagedUpload must gate late draft cleanup", "acceptAndShouldClearDraft()" in settleBody)
        assertTrue("settleStagedUpload must roll back reply drafts", "rollbackPreAcceptanceReplies(" in settleBody)
        val publishBody = appModuleSource("$STATE/AgentModelMediaSend.kt").functionBody("publishQueuedMedia")
        assertTrue("publishQueuedMedia marks admissionDispatched", "retained.admissionDispatched = true" in publishBody)
        assertTrue("publishQueuedMedia consumes accepted reply rows", "consumeAcceptedReplyDraft(" in publishBody)
        val commitLockSource = stripKotlinComments(appModuleSource("$STATE/ComposerUploadCommitLock.kt"))
        val outsideBody = commitLockSource.functionBody("uploadOutsideCommitLock")
        val uploadBody = commitLockSource.functionBody("uploadComposerSend")
        assertTrue(
            "uploadOutsideCommitLock owned-send recovery must consume staged reply cleanup",
            "retainedReply?.takeStagedReplyForAcceptance()" in outsideBody &&
                "consumeAcceptedReplyDraft(" in outsideBody &&
                "retainedReply = retained" in uploadBody,
        )
        val replyDraft = appModuleSource("$STATE/MediaReplyDraft.kt")
        val replyMatching = appModuleSource("$STATE/MediaReplyDraftMatching.kt")
        val replyReconciliation = appModuleSource("$STATE/MediaReplyDraftReconciliation.kt")
        assertTrue("rollback notifies reopened composers", "recordNativeComposerCleanup(" in replyDraft)
        assertTrue("rollback restores rewritten bytes inline", "MessageDraftAttachmentInputFfi::Inline" in replyDraft)
        assertTrue("reconciliation restores staged caption", "restoredContent(" in replyReconciliation)
        assertTrue("reconciliation restores staged reply target", "restoredReplyTarget(" in replyReconciliation)
        assertTrue("removes accepted rows", "consumeAcceptedReplyDraftAttachments(" in replyReconciliation)
        assertTrue("uncertain admission keeps cleanup", "retainStagedReplyForAcceptanceOnly()" in seedingSource)
        assertTrue("matching checks remembered pre-scrub bytes", "attachment.nativeDraftBody" in replyMatching)
        assertTrue("matching checks legacy draft filenames", "attachment.nativeDraftFileName" in replyMatching)
        assertTrue("matching checks document prefix", "isComposerDocumentAttachmentId()" in replyMatching)
        val safeNameBody = appModuleSource("$MEDIA/MediaPipeline.kt").functionBody("safeDisplayName")
        assertTrue("safeDisplayName clamps through clampSafeDisplayName", "clampSafeDisplayName(" in safeNameBody)

        assertStrictUtf8ClampingAcrossEntryPoints()
    }

    /**
     * Behavioral invariant gate for #5848: genuine >32 MiB fresh replies, stored-draft replies (0 inline reads),
     * duplicate stored picks (against MDK's strict `InvalidMessageDraft` contract), and the >10 reply count cap.
     */
    @Test
    fun fileBackedAndStoredRepliesEndToEndInvariants() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val target = "f1".repeat(32)
            val body = ByteArray(1024) { 6 }
            val docId = "${DOCUMENT_ATTACHMENT_ID_PREFIX}gate-1"
            val desc = storedDescriptor(docId, "archive.bin", "application/octet-stream", body.size.toULong())
            val storedEngine = FileBackedReplyEngine(draftContent("caption", null, desc), mapOf(docId to body))
            val state = FileBackedReplyFixtures.replyAppState(dispatcher, storedEngine.marmot)
            val controller = realAdmissionController(state) { request -> fileUploadResult(request) }
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            try {
                controller.retryMembers()
                val pick = storedPick(docId, "archive.bin", "application/octet-stream", body.size.toLong())
                val overflow = List(ATTACHMENT_CHUNK_MAX_ITEMS + 1) { pick }
                assertNull("reply >10 refuses", controller.queueAttachments(overflow, null, replyTarget = target))
                assertEquals(AppText.Resource(R.string.media_album_too_large), state.toast?.title)

                val dupSeed =
                    requireNotNull(controller.queueAttachments(listOf(pick, pick), "caption", replyTarget = target))
                requireNotNull(controller.retainedMediaUploads.get(dupSeed.key)).newTransferControl =
                    ::fakeFileTransferControl
                controller.uploadQueued(dupSeed)
                joinMutations(state)
                assertFalse("stored reply must never read inline", "readInline" in storedEngine.calls)
                assertFalse("duplicate stored picks must not call uploadDraft", "uploadDraft" in storedEngine.calls)
                assertEquals(target, storedEngine.admittedReplyTarget)
                assertNull("duplicate stored picks pass consumingDraft = null", storedEngine.admittedConsuming)
                assertNull("post-acceptance cleanup must clear unchanged draft", storedEngine.currentDraft)

                controller.replyingTo = FileBackedReplyFixtures.replyRecord(target)
                val accepted = CompletableDeferred<Unit>()
                val uri = sparseDocPick(tempDir, "gate-33m.bin", GENUINE_LARGE_FILE_BYTES)
                composerSender(state, controller).sendStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(uri),
                    caption = "fresh 33m",
                    onAccepted = { accepted.complete(Unit) },
                )
                accepted.await()
                assertEquals(target, storedEngine.admittedReplyTarget)
                assertFalse("replies skip standalone send", "sendPreparedMedia" in storedEngine.calls)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Comment-stripped structural gate for #5848: shared single-message budget threading, prepared-reply admission
     * ordering, consuming-revision gating, non-direct copy fail-closed routing, and reply-safe ownership recovery.
     */
    @Test
    fun fileBackedReplyWiringAndGuardsCannotBeBypassed() {
        val sender = stripKotlinComments(appModuleSource("$CONVERSATION/ConversationMediaSender.kt"))
        assertTrue("allowFileBacked", "allowFileBacked = true" in sender.functionBody("sendStagedAttachments"))
        val prep = sender.functionBody("prepareStagedAttachments")
        assertTrue("prepareStagedAttachments threads albumFileBudget", "albumFileBudget," in prep)
        val readDocs = sender.functionBody("readStagedDocuments")
        assertTrue("readStagedDocuments threads fileBacked to PDF", "{ fileBacked }" in readDocs)
        assertTrue("readStagedDocuments threads fileBacked", "stageDraftDocumentToFile(staged, fileBacked)" in readDocs)
        assertTrue("readStagedDocuments finalizes budget", "finalizeStagedDocument(" in readDocs)
        val budgets = stripKotlinComments(appModuleSource("$CONVERSATION/StagedAttachmentBudgets.kt"))
        assertTrue(
            "admitAttachment reserves stored draft disk",
            "storedDraftId = item.draftFile?.attachmentId" in budgets,
        )
        assertTrue("pre-read helper checks canAdmit", "canAdmit(declaredSize, inMemory = true)" in budgets)
        val reader = stripKotlinComments(appModuleSource("$CONVERSATION/ConversationAttachmentReader.kt"))
        assertTrue("readRawDocument pre-checks budget", "preReadSmallDocRefusal(" in reader)
        assertTrue(
            "readFileBackedDocument uses shared budget first",
            "state.fileBacked ?: fileBackedBudget(state.staging)" in reader.functionBody("readFileBackedDocument"),
        )
        val canQueue =
            stripKotlinComments(appModuleSource("$STATE/ConversationControllerMedia.kt"))
                .functionBody("canQueueAttachmentBytes")
        assertFalse("queueAttachments must not refuse file-backed replies", "isFileBacked" in canQueue)
        assertTrue("replies keep single-message count cap", "ATTACHMENT_CHUNK_MAX_ITEMS" in canQueue)
        val publish =
            stripKotlinComments(appModuleSource("$STATE/DraftFilesUpload.kt")).functionBody("publishRetainedMedia")
        assertTrue(
            "admitsPreparedReply must precede isDraftStored",
            publish.indexOf("retained.admitsPreparedReply ->") in 0 until publish.indexOf("retained.isDraftStored"),
        )
        assertFileBackedReplyDraftRoutingAndCleanup()
    }

    /** Pins comment-stripped file-backed reply staging, consuming-revision gating, copy routing, and recovery. */
    private fun assertFileBackedReplyDraftRoutingAndCleanup() {
        val replyDraft = stripKotlinComments(appModuleSource("$STATE/MediaReplyDraft.kt"))
        val stageReply = replyDraft.functionBody("stageMediaReply")
        assertTrue("any file-backed item routes", "attachments.any { it.isFileBacked }" in stageReply)
        assertTrue("stageMediaReply calls stageFileBackedMediaReply", "stageFileBackedMediaReply(" in stageReply)
        val stageFileBacked = replyDraft.functionBody("stageFileBackedMediaReply")
        val consumeExpr = "consumingRevision = revision.takeIf { canConsumeOnAdmission }"
        assertTrue("file-backed staging gates native consumption", consumeExpr in stageFileBacked)
        assertTrue("file-backed staging uses inputs save", "saveMessageDraftInputsIfRevision(" in stageFileBacked)
        assertFalse("file-backed staging avoids inline save", "saveMessageDraftIfRevision(" in stageFileBacked)
        val send = stripKotlinComments(appModuleSource("$STATE/ConversationControllerSend.kt"))
        val storedUpload = send.functionBody("uploadDraftStoredRetained")
        assertTrue("non-direct stored routes to copies", "!retained.uploadsDirectlyFromDraft" in storedUpload)
        assertTrue("direct failure copy respects cancel", "untilSendCancelled(key) { keepDraftFiles(" in storedUpload)
        assertTrue("stored upload uses storedDraftRecovery", "storedDraftRecovery(" in storedUpload)
        val retainedSrc = stripKotlinComments(appModuleSource("$STATE/RetainedMediaUpload.kt"))
        assertTrue("uncopied stored files protect draft on exit", "needsStoredDraftFiles" in retainedSrc)
        val stagedUpload = stripKotlinComments(appModuleSource("$STATE/FileBackedComposerUpload.kt"))
        assertTrue("withStagedFileUpload checks fileUploadFits", "fileUploadFits(" in stagedUpload)
        val ownedCopies = send.functionBody("uploadOwnedDraftCopies")
        val outerLock = ownedCopies.indexOf("uploadOutsideCommitLock(")
        val cancelCopy = ownedCopies.indexOf("untilSendCancelled(key) { keepDraftFiles(")
        assertTrue("owned copy checks cancel/recovery before copying", outerLock in 0 until cancelCopy)
        assertTrue("owned copy fails closed when copy fails", "check(retained.ownsDraftCopies)" in ownedCopies)
        assertTrue("owned copy uses storedDraftRecovery", "storedDraftRecovery(" in ownedCopies)
        val fingerprint =
            stripKotlinComments(appModuleSource("$STATE/MediaReplyDraftReconciliation.kt"))
                .functionBody("matchesFingerprint")
        assertTrue(
            "file-backed cleanup skips inline byte read",
            fingerprint.indexOf("if (expected.fileBacked) return true") in
                0 until fingerprint.indexOf("messageDraftAttachmentIfRevision("),
        )
        val tracks = stripKotlinComments(appModuleSource("$STATE/SentCaptionCapture.kt"))
        val tracksDecl = tracks.indexOf("RetainedMediaUpload.tracksDraftAcceptance")
        val tracksSnippet = tracks.substring(tracksDecl, tracks.indexOf("draftAttachmentIds", tracksDecl))
        assertTrue("replies skip standalone stored-draft journal", "replyTarget == null" in tracksSnippet)
    }

    /** Verifies every filename sanitization entry point produces strictly valid UTF-8 within 120 chars / 255 bytes. */
    private fun assertStrictUtf8ClampingAcrossEntryPoints() {
        val inputs =
            listOf(
                "報".repeat(100) + ".pdf",
                "😀".repeat(90) + ".png",
                "a" + "😀".repeat(70),
                "a".repeat(100) + "." + "報".repeat(30),
                "a\uD800.pdf",
                "a\uDC00.pdf",
                "\uD800".repeat(100),
            )
        inputs.forEach { raw ->
            for (result in listOf(
                MediaPipeline.safeDisplayName(raw, "file"),
                safeDocumentDisplayName(raw),
                OutgoingMediaNames.safeRecompressedJpegFileName(raw),
            )) {
                assertTrue("empty name for $raw", result.isNotEmpty())
                assertFalse("NUL in $result", '\u0000' in result)
                assertTrue("UTF-16 cap exceeded: ${result.length}", result.length <= 120)
                val utf8Bytes = result.encodeToByteArray(throwOnInvalidSequence = true).size
                assertTrue("MDK V2 255 UTF-8 byte cap exceeded: $utf8Bytes", utf8Bytes <= 255)
            }
        }
    }

    private companion object {
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val CONVERSATION = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        const val MEDIA = "src/main/java/dev/ipf/whitenoise/android/media"
    }
}
