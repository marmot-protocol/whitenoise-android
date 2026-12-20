package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.AGENT_HEX
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.GROUP_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.SHARED_DOC_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyAppState
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyController
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyRecord
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.stagedComposer
import dev.ipf.whitenoise.android.ui.conversation.CollectionAdmissionResult
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaDraftState
import dev.ipf.whitenoise.android.ui.conversation.PhotoEditorMessages
import dev.ipf.whitenoise.android.ui.conversation.admitCollectionOperation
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * End-to-end integration tests for concurrent caption edits during scrubbed and duplicate PDF reply uploads,
 * covering both failed-upload rollback (reply target restoration) and post-acceptance sent-row cleanup (#5640).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class MediaReplyDraftConcurrentEditIntegrationTest {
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
     * When a caption edit lands during a failing scrubbed PDF reply upload, rollback restores both the original
     * PDF bytes and the previous reply target while preserving the newer caption so selecting another message and
     * sending succeeds without hitting a draft conflict.
     */
    @Test
    fun failedScrubbedPdfReplyAfterConcurrentCaptionEditRestoresTargetAndAllowsNewTargetSend() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("concurrent-fail", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val targetA = "f1".repeat(32)
            val targetB = "f2".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = "", failNextUploads = 1)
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
                boundary.installDraft("initial", listOf(SHARED_DOC_ID to prepared), replyTo = null)
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    // Caption writer advances local generation and carries targetA forward from the staged revision.
                    state.messageDraftRepository.coordinated.acceptMutation(ACCOUNT_REF, GROUP_ID)
                    boundary.saveConcurrentEdit(content = "next note")
                }

                val firstAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("initial"), firstAttempt::complete)
                joinMutations(state)

                assertFalse("failed upload must release composer claim", firstAttempt.await())
                assertEquals("next note", boundary.currentDraft?.content)
                assertNull(
                    "rollback must restore prior null reply target when draft still carries attempt's targetA",
                    boundary.currentDraft?.replyToMessageIdHex,
                )
                assertTrue(
                    "rollback must restore original pre-scrub PDF bytes",
                    rawPdf.contentEquals(boundary.draftBodies[SHARED_DOC_ID]),
                )

                // Select a different message and resend the restored attachment with the newer caption.
                controller.replyingTo = replyRecord(targetB)
                val secondAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("next note"), secondAttempt::complete)
                joinMutations(state)

                assertTrue("resending to targetB with newer caption must succeed", secondAttempt.await())
                assertEquals(targetB, boundary.admittedReplyTarget)
                assertEquals("next note", boundary.admittedCaption)
                assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(boundary.uploadedPayloads.single()))
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** When an independent reply target was saved alongside a concurrent caption edit, rollback preserves it. */
    @Test
    fun failedScrubbedPdfReplyAfterConcurrentEditPreservesIndependentReplyTarget() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("concurrent-target", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val targetA = "f3".repeat(32)
            val targetC = "f4".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = "", failNextUploads = 1)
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
                boundary.installDraft("initial", listOf(SHARED_DOC_ID to prepared), replyTo = null)
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    state.messageDraftRepository.coordinated.acceptMutation(ACCOUNT_REF, GROUP_ID)
                    boundary.saveConcurrentEdit(content = "next note", replyTo = targetC)
                }

                val attempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("initial"), attempt::complete)
                joinMutations(state)

                assertFalse(attempt.await())
                assertEquals("next note", boundary.currentDraft?.content)
                assertEquals(targetC, boundary.currentDraft?.replyToMessageIdHex)
                assertTrue(rawPdf.contentEquals(boundary.draftBodies[SHARED_DOC_ID]))
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * When a caption edit lands while uploading two picks of the same PDF and MDK accepts the reply, the still-
     * matching sent rows are removed under a fresh CAS while preserving the newer caption so reopening the chat
     * does not restore the two already-sent picks.
     */
    @Test
    fun acceptedDuplicatePdfReplyAfterConcurrentCaptionEditRemovesSentRowsSoReopenDoesNotRestoreThem() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("accepted-dup-edit", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "f5".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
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
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    // User saves a newer caption in the composer; both local generation and native revision advance,
                    // so MDK accepts without consuming the draft and late generation-fenced clear is skipped.
                    state.messageDraftRepository.coordinated.acceptMutation(ACCOUNT_REF, GROUP_ID)
                    boundary.saveConcurrentEdit(content = "next message")
                }

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(state)

                assertTrue("reply must be accepted", outcome.await())
                assertTrue("composer visible shelf must be cleared", staged.pendingDocumentUris.isEmpty())
                assertEquals("next message", boundary.currentDraft?.content)
                assertTrue(
                    "both already-sent PDF rows must be removed from native draft",
                    boundary.currentDraft
                        ?.mediaAttachments
                        .orEmpty()
                        .isEmpty(),
                )
                assertTrue(boundary.draftBodies.isEmpty())
                assertNull(
                    "carried-over reply target from staged send must be cleared on acceptance",
                    boundary.currentDraft?.replyToMessageIdHex,
                )

                // Reopening the chat must not restore either already-sent pick.
                assertReopenedComposerRestoresNothing(state, controller, backgroundScope)
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Post-acceptance cleanup of a duplicate Keep-metadata PDF reply removes only still-matching sent rows while
     * preserving the newer caption, any replaced attachment body, and any independently added attachment.
     */
    @Test
    fun acceptedDuplicatePdfReplyCleanupPreservesNewerCaptionAndIndependentlyChangedAttachments() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("accepted-keep-edit", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "f6".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
            val state = replyAppState(context, dispatcher, boundary)
            val controller = replyController(state)
            val replacementBytes = "replacement-pdf-body".encodeToByteArray()
            val addedAttachment = inlineTextAttachment("document-added-during-upload", "extra.txt", "brand new")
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
                staged.owner.mediaSender.pdfChoices
                    .toggleKeepMetadata(pdfUri)
                val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[pdfUri])
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    state.messageDraftRepository.coordinated.acceptMutation(ACCOUNT_REF, GROUP_ID)
                    boundary.saveConcurrentEdit(
                        content = "next message",
                        replaceBodies = mapOf(SHARED_DOC_ID to replacementBytes),
                        appendAttachments = listOf(addedAttachment),
                    )
                }

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(state)

                assertTrue(outcome.await())
                assertEquals("next message", boundary.currentDraft?.content)
                assertEquals(
                    listOf(SHARED_DOC_ID, "document-added-during-upload"),
                    boundary.currentDraft?.mediaAttachments?.map { it.id },
                )
                assertTrue(replacementBytes.contentEquals(boundary.draftBodies[SHARED_DOC_ID]))
                assertTrue(
                    "brand new"
                        .encodeToByteArray()
                        .contentEquals(boundary.draftBodies["document-added-during-upload"]),
                )
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * When a concurrent attachment-only edit lands during a failing agent-addressed reply upload, rollback restores
     * the original source caption alongside the original PDF and reply target while keeping the newly added file.
     */
    @Test
    fun failedAgentAddressedReplyAfterConcurrentAttachmentEditRestoresSourceCaption() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("agent-attach-edit", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "f7".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target, failNextUploads = 1)
            val state = replyAppState(context, dispatcher, boundary)
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT_REF, GROUP_ID, AGENT_HEX)
            val controller = replyController(state)
            val added = inlineTextAttachment("document-concurrent-note", "note.txt", "kept")
            try {
                controller.retryMembers()
                controller.replyingTo = replyRecord(target)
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
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    // Attachment-only save carries the staged agent-addressed caption forward verbatim.
                    boundary.saveConcurrentEdit(
                        content = checkNotNull(boundary.currentDraft?.content),
                        appendAttachments = listOf(added),
                    )
                }

                val attempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), attempt::complete)
                joinMutations(state)

                assertFalse(attempt.await())
                assertEquals("review this", boundary.currentDraft?.content)
                assertNull(boundary.currentDraft?.replyToMessageIdHex)
                assertEquals(
                    listOf(SHARED_DOC_ID, "document-concurrent-note"),
                    boundary.currentDraft?.mediaAttachments?.map { it.id },
                )
                assertTrue(rawPdf.contentEquals(boundary.draftBodies[SHARED_DOC_ID]))
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * When persistent revision conflicts exhaust immediate cleanup rounds during acceptance, the staged identity is
     * retained and reconciled before chat reopen reads the draft so already-sent picks never reappear.
     */
    @Test
    fun acceptedReplyAfterPersistentRevisionConflictsCleansOnReopenAfterAccountSwitch() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("persistent-conflict", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "f8".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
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
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    state.messageDraftRepository.coordinated.acceptMutation(ACCOUNT_REF, GROUP_ID)
                    boundary.saveConcurrentEdit(content = "next message")
                    boundary.failNextInputsSavesWithConflict = 10
                }

                val outcome = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), outcome::complete)
                joinMutations(state)

                assertTrue(outcome.await())
                assertEquals(2, boundary.currentDraft?.mediaAttachments?.size)

                state.endMediaSessionSends(endedAccount = null)
                // Reopening reconciles the deferred cleanup before restoring the shelf.
                boundary.failNextInputsSavesWithConflict = 0
                assertReopenedComposerRestoresNothing(state, controller, backgroundScope)
                assertEquals("next message", boundary.currentDraft?.content)
                assertTrue(
                    boundary.currentDraft
                        ?.mediaAttachments
                        .orEmpty()
                        .isEmpty(),
                )
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * An uncertain post-dispatch failure disables rollback while keeping the cleanup identity so late recovery on
     * Retry removes still-matching sent rows and preserves the newer caption.
     */
    @Test
    fun uncertainAdmissionRetainsCleanupIdentitySoLateRecoveryRemovesSentRows() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val rawPdf = pdfFixture("ghostscript")
            val pdfFile = File.createTempFile("uncertain-admit", ".pdf").apply { writeBytes(rawPdf) }
            val pdfUri = Uri.fromFile(pdfFile)
            val target = "f9".repeat(32)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target, throwAfterAdmitReply = true)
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
                boundary.installDraft("review this", listOf(SHARED_DOC_ID to prepared))
                boundary.onUploadStarted = {
                    boundary.onUploadStarted = null
                    state.messageDraftRepository.coordinated.acceptMutation(ACCOUNT_REF, GROUP_ID)
                    boundary.saveConcurrentEdit(content = "next message")
                }
                // Post-dispatch status probe throws (UNCERTAIN); Retry later recovers Completed.
                boundary.onAdmitReply = {
                    boundary.onAdmitReply = null
                    boundary.localSendStatusHandler = { error("transient status probe failure") }
                }

                val firstAttempt = CompletableDeferred<Boolean>()
                staged.confirmAndSend(ComposerAgentPrompt("review this"), firstAttempt::complete)
                joinMutations(state)

                assertFalse(firstAttempt.await())
                assertEquals(2, boundary.currentDraft?.mediaAttachments?.size)

                boundary.localSendStatusHandler = {
                    LocalSendStatusFfi.Completed(pendingLocalSend(listOf("confirmed-reply")))
                }
                controller.retryFailedSend(controller.timeline.single())
                joinMutations(state)

                assertEquals("next message", boundary.currentDraft?.content)
                assertNull(boundary.currentDraft?.replyToMessageIdHex)
                assertTrue(
                    boundary.currentDraft
                        ?.mediaAttachments
                        .orEmpty()
                        .isEmpty(),
                )
            } finally {
                pdfFile.delete()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** If route or caption changes during the IO journal handoff, admitCollectionOperation discards the operation. */
    @Test
    fun admitCollectionOperationDiscardsUnstartedOperationWhenRouteChangesDuringIoHandoff() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val boundary = ReplyDraftAdmissionBoundary(expectedTarget = "")
            val state = replyAppState(context, dispatcher, boundary)
            val controller = replyController(state)
            val op =
                AttachmentCollectionOperation(
                    id = "col-route-drift",
                    accountRef = ACCOUNT_REF,
                    groupIdHex = GROUP_ID,
                    items = listOf(CollectionItem("item-1", "content://test/1", CollectionItemKind.DOCUMENT)),
                    chunks =
                        planAttachmentChunks(
                            "col-route-drift",
                            listOf(PlannedCollectionItem("item-1", CollectionItemKind.DOCUMENT, 16L)),
                        ),
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val admission = state.attachmentCollections.admissions.begin(ACCOUNT_REF, GROUP_ID)
            var checks = 0
            try {
                val outcome =
                    state.admitCollectionOperation(
                        account = ACCOUNT_REF,
                        sessionEpoch = state.mediaUploadSessionEpoch(),
                        operation = op,
                        admission = admission,
                        canQueue = { ++checks == 1 },
                    )
                assertEquals(CollectionAdmissionResult.ROUTE_CHANGED, outcome)
                assertEquals(2, checks)
                assertNull(state.attachmentCollections.operations.value[op.id])
                assertNull("route change refusal must not show storage error toast", state.toast)
            } finally {
                state.attachmentCollections.admissions.release(admission)
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Simulates reopening the chat and verifies no persisted attachments are restored onto the shelf. */
    private suspend fun kotlinx.coroutines.test.TestScope.assertReopenedComposerRestoresNothing(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        scope: kotlinx.coroutines.CoroutineScope,
    ) {
        val reopened =
            ConversationMediaDraftState(state, controller, context, scope, PhotoEditorMessages("", "", "", ""))
        reopened.updateInputs(emptyList(), emptyList(), ACCOUNT_REF)
        val restored = reopened.restorePersistedAttachments()
        joinMutations(state)
        assertTrue(reopened.preparedDocuments.isEmpty())
        assertTrue(restored?.documentUris.orEmpty().isEmpty())
        assertTrue(restored?.mediaSlots.orEmpty().isEmpty())
    }

    /** Creates an inline text draft attachment for simulating an independently added attachment during upload. */
    private fun inlineTextAttachment(
        id: String,
        fileName: String,
        body: String,
    ) = MessageDraftAttachmentFfi(
        id = id,
        fileName = fileName,
        mediaType = "text/plain",
        plaintext = body.encodeToByteArray(),
        dim = null,
        thumbhash = null,
        durationSeconds = null,
        waveformSamples = emptyList(),
    )
}
