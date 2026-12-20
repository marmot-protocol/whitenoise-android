package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.AGENT_B_HEX
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.AGENT_B_NPUB
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.AGENT_HEX
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.AGENT_NPUB
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.GROUP_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.SHARED_DOC_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyAppState
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyController
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyRecord
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.stagedComposer
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfState
import dev.ipf.whitenoise.android.ui.conversation.removeStagedDocumentAt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Stateful end-to-end tests for failed-upload rollback, Retry, translation, agent switch, and legacy filenames. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class MediaReplyDraftRollbackIntegrationTest {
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

    /**
     * After a failed upload of a scrubbed duplicate PDF addressed to Agent A, pre-acceptance rollback restores
     * original unscrubbed bytes, raw text, and the single native document row so removing one copy, switching to
     * Keep metadata, switching to Agent B, and resending all succeed cleanly.
     */
    @Test
    fun failedUploadRestoresOriginalDraftForKeepMetadataDuplicateRemovalAndAgentSwitch() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("rollback-pdf", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "e6".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target, failNextUploads = 1)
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
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))

                val firstAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), firstAttempt::complete)
                joinMutations(state)

                assertFalse("failed upload must release composer claim", firstAttempt.await())
                assertEquals(1, boundary.uploadAttempts)
                assertEquals("review this", boundary.currentDraft?.content)
                assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
                assertTrue(
                    "rollback must restore original pre-scrub PDF bytes",
                    rawPdf.contentEquals(boundary.draftBodies[SHARED_DOC_ID]),
                )

                // Remove one occurrence, switch to Keep metadata and Agent B, then send again.
                val release = staged.mediaDraftState::releasePreparedDocument
                staged.pendingDocumentUris = removeStagedDocumentAt(staged.pendingDocumentUris, 1, release)
                staged.owner.mediaSender.pdfChoices
                    .toggleKeepMetadata(pdfUri)
                state.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, AGENT_B_HEX)

                val secondAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), secondAttempt::complete)
                joinMutations(state)

                assertTrue("resend with Keep metadata, single copy, and Agent B must admit", secondAttempt.await())
                assertEquals("@$AGENT_B_NPUB review this", boundary.admittedCaption)
                assertEquals(1, boundary.uploadedPayloads.size)
                assertTrue(
                    "Keep metadata must send original bytes",
                    rawPdf.contentEquals(boundary.uploadedPayloads.single()),
                )
                assertNull("matching revision must be consumed on admission", boundary.currentDraft)
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** After failed-upload rollback, removing both duplicate picks deletes the native PDF with no orphan on reopen. */
    @Test
    fun failedUploadRollbackAllowsCleanDocumentRemovalWithoutOrphanedSyntheticRows() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("remove-after-fail", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "e7".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target, failNextUploads = 1)
            val state = replyAppState(context, dispatcher, boundary)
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
                boundary.installDraft("", listOf(SHARED_DOC_ID to prepared))

                val attempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt(""), attempt::complete)
                joinMutations(state)
                assertFalse(attempt.await())
                assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })

                // Remove both copies via the real composer removal path (verifies editorDigest still matches!).
                val release = staged.mediaDraftState::releasePreparedDocument
                staged.pendingDocumentUris = removeStagedDocumentAt(staged.pendingDocumentUris, 1, release)
                staged.pendingDocumentUris = removeStagedDocumentAt(staged.pendingDocumentUris, 0, release)
                joinMutations(state)

                assertNull(
                    "native draft must be cleared with no synthetic duplicate left behind",
                    boundary.currentDraft,
                )
                assertTrue(boundary.draftBodies.isEmpty())
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Failed bubble Retry stays bound to its captured scrubbed/addressed/duplicated payload after rollback. */
    @Test
    fun failedBubbleRetryKeepsCapturedScrubbedDuplicatePayloadAfterDraftRollback() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("retry-after-rollback", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "e8".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target, failNextUploads = 1)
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
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))

                val attempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), attempt::complete)
                joinMutations(state)
                assertFalse(attempt.await())
                assertEquals("review this", boundary.currentDraft?.content)
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)

                controller.retryFailedSend(failed)
                joinMutations(state)

                assertEquals(2, boundary.uploadAttempts)
                assertEquals("@$AGENT_NPUB review this", boundary.admittedCaption)
                assertEquals(target, boundary.admittedReplyTarget)
                assertEquals(2, boundary.uploadedPayloads.size)
                boundary.uploadedPayloads.forEach { uploaded ->
                    assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(uploaded))
                }
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A translated + agent-addressed attachment reply matches saved source text and sends the translation. */
    @Test
    fun translatedAndAgentAddressedAttachmentReplyMatchesSourceDraft() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val docFile = File.createTempFile("translated-reply", ".txt").apply { writeText("payload") }
            val docUri = Uri.fromFile(docFile)
            val target = "e9".repeat(32)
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
                boundary.installDraft("Hello", listOf(SHARED_DOC_ID to prepared))

                val outcome = CompletableDeferred<Boolean>()
                val translatedPrompt = ComposerAgentPrompt(text = "Bonjour", draftText = "Hello")
                staged.confirmAndSend(translatedPrompt, outcome::complete)
                joinMutations(state)

                assertTrue("translated + agent-addressed reply must admit", outcome.await())
                assertEquals("@$AGENT_NPUB Bonjour", boundary.stagedCaption)
                assertEquals("@$AGENT_NPUB Bonjour", boundary.admittedCaption)
            } finally {
                docFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Changing the selected agent while attachment preparation/staging suspends aborts queueing and rolls back. */
    @Test
    fun changingSelectedAgentDuringReplyPreparationAbortsQueueingAndRollsBack() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val docFile = File.createTempFile("agent-race", ".txt").apply { writeText("payload") }
            val docUri = Uri.fromFile(docFile)
            val target = "ea".repeat(32)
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
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))
                // Simulate the user switching Agent A -> Agent B while reply staging is suspended.
                boundary.onSelectedDraftRead = {
                    state.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, AGENT_B_HEX)
                }

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(state)

                assertFalse("stale Agent A send must not queue after switching to Agent B", outcome.await())
                assertEquals(0, boundary.uploadAttempts)
                assertEquals("review this", boundary.currentDraft?.content)
                assertNull(boundary.currentDraft?.replyToMessageIdHex)
            } finally {
                docFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A restored legacy draft with a >255 UTF-8 byte filename clamps both staged and uploaded names cleanly. */
    @Test
    fun restoredLegacyOverlongFilenameClampsForUploadAndDraftAdmission() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val overlong = "報".repeat(100) + ".pdf"
            val expectedClamped = "報".repeat(83) + ".pdf"
            val rawPdf = pdfFixture("ghostscript")
            val legacyUri = Uri.parse("content://legacy/overlong")
            val target = "eb".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
            val state = replyAppState(context, dispatcher, boundary)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                val legacyAttachment =
                    PendingAttachment(rawPdf, "application/pdf", overlong, nativeDraftAttachmentId = SHARED_DOC_ID)
                boundary.installDraft("legacy caption", listOf(SHARED_DOC_ID to legacyAttachment))

                val staged =
                    stagedComposer(
                        context,
                        state,
                        controller,
                        backgroundScope,
                        listOf(legacyUri),
                        mapOf(legacyUri.toString() to SHARED_DOC_ID),
                    )
                val restored = checkNotNull(staged.mediaDraftState.preparedDocuments[legacyUri])
                assertEquals(overlong, restored.attachment.fileName)
                staged.owner.mediaSender.pdfChoices.record(
                    legacyUri,
                    ComposerPdfState(overlong, PdfMetadataScrubber.inspect(rawPdf), restored),
                )

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("legacy caption"), outcome::complete)
                joinMutations(state)

                assertTrue("legacy overlong filename reply must clamp and admit", outcome.await())
                assertEquals(listOf(expectedClamped), boundary.uploadedFileNames)
                assertEquals(expectedClamped, boundary.stagedAttachments.single().fileName)
                assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(boundary.uploadedPayloads.single()))
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Removing one duplicate occurrence without editing the caption after rollback keeps the shared native draft
     * intact when the user retries the failed bubble, and rollback publishes a composer refresh revision.
     */
    @Test
    fun lateRetryAfterRemovingOneDuplicatePreservesRemainingNativeDraftAndNotifiesReopenedComposer() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("late-retry-dup", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "ec".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target, failNextUploads = 1)
            val state = replyAppState(context, dispatcher, boundary)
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
                boundary.installDraft("keep me", listOf(SHARED_DOC_ID to prepared))
                val revBefore = state.nativeComposerCleanupRevision(ACCOUNT_REF, GROUP_ID)

                val attempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("keep me"), attempt::complete)
                joinMutations(state)
                assertFalse(attempt.await())
                assertTrue(
                    "rollback must notify reopened composers to refresh authoritative draft",
                    state.nativeComposerCleanupRevision(ACCOUNT_REF, GROUP_ID) > revBefore,
                )

                // Remove one occurrence without editing text (native document stays shared), then Retry.
                val release = staged.mediaDraftState::releasePreparedDocument
                staged.pendingDocumentUris = removeStagedDocumentAt(staged.pendingDocumentUris, 1, release)
                controller.retryFailedSend(controller.timeline.single())
                joinMutations(state)

                assertEquals(listOf(pdfUri), staged.pendingDocumentUris)
                assertEquals("keep me", boundary.currentDraft?.content)
                assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
                assertTrue(rawPdf.contentEquals(boundary.draftBodies[SHARED_DOC_ID]))
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Switching only the reply target after rollback keeps the restored native draft intact on failed-bubble Retry. */
    @Test
    fun lateRetryAfterSwitchingReplyTargetOnlyPreservesRestoredNativeDraft() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("late-retry-target", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val targetA = "ed".repeat(32)
            val targetB = "ee".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = targetA, failNextUploads = 1)
            val state = replyAppState(context, dispatcher, boundary)
            val controller = replyController(state)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(targetA)
                val staged =
                    stagedComposer(
                        context,
                        state,
                        controller,
                        backgroundScope,
                        listOf(pdfUri),
                        mapOf(pdfUri.toString() to SHARED_DOC_ID),
                    )
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[pdfUri])
                boundary.installDraft("keep me", listOf(SHARED_DOC_ID to prepared))

                val attempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("keep me"), attempt::complete)
                joinMutations(state)
                assertFalse(attempt.await())

                // Select a different reply target without editing the caption, then retry the failed bubble.
                controller.replyingTo = replyRecord(targetB)
                controller.retryFailedSend(controller.timeline.single())
                joinMutations(state)

                assertEquals(targetB, controller.replyingTo?.messageIdHex)
                assertEquals("keep me", boundary.currentDraft?.content)
                assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
                assertTrue(rawPdf.contentEquals(boundary.draftBodies[SHARED_DOC_ID]))
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Cancelling the send coroutine while MDK admission is in flight must not roll back the staged draft. */
    @Test
    fun cancellationDuringDispatchedNativeAdmissionSkipsRollback() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("cancel-in-admit", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "ef".repeat(32)
            lateinit var stateRef: WhiteNoiseAppState
            val boundary =
                ReplyDraftAdmissionBoundary(
                    expectedTarget = target,
                    onAdmitReply = {
                        stateRef.mutationsScope.coroutineContext.job.children
                            .forEach { it.cancel("simulated account switch during admission") }
                        throw kotlinx.coroutines.CancellationException("cancelled during admission")
                    },
                )
            stateRef = replyAppState(context, dispatcher, boundary)
            val controller = replyController(stateRef)
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
                val staged =
                    stagedComposer(
                        context,
                        stateRef,
                        controller,
                        backgroundScope,
                        listOf(pdfUri, pdfUri),
                        mapOf(pdfUri.toString() to SHARED_DOC_ID),
                    )
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[pdfUri])
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(stateRef)

                assertFalse(outcome.await())
                assertEquals(
                    "cancelled in-flight MDK admission must not roll back staged draft rows",
                    2,
                    boundary.currentDraft?.mediaAttachments?.size,
                )
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, stateRef)
                Dispatchers.resetMain()
            }
        }

    /** An invalidated recipient-preview guard aborts reply queueing during preparation even without a default agent. */
    @Test
    fun invalidatedRecipientPreviewDuringPreparationAbortsQueueAdmission() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val docFile = File.createTempFile("preview-guard", ".txt").apply { writeText("payload") }
            val docUri = Uri.fromFile(docFile)
            val target = "f0".repeat(32)
            var previewCurrent = true
            val boundary =
                ReplyDraftAdmissionBoundary(
                    expectedTarget = target,
                    onSelectedDraftRead = { previewCurrent = false },
                )
            val state = replyAppState(context, dispatcher, boundary)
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
                boundary.installDraft("mention caption", listOf(SHARED_DOC_ID to prepared))

                val outcome = CompletableDeferred<Boolean>()
                val prompt = ComposerAgentPrompt("mention caption", recipientPreviewIsCurrent = { previewCurrent })
                staged.confirmAndSend(prompt, outcome::complete)
                joinMutations(state)

                assertFalse("invalidated recipient preview must abort queueing", outcome.await())
                assertEquals(0, boundary.uploadAttempts)
                assertNull(
                    "staged reply target must be rolled back on refusal",
                    boundary.currentDraft?.replyToMessageIdHex,
                )
            } finally {
                docFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }
}
