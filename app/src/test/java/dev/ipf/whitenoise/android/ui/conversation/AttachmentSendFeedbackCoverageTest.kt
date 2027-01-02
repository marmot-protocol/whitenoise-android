package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.composerSender
import dev.ipf.whitenoise.android.state.FileBackedReplyEngine
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.draftContent
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.realAdmissionController
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.replyAppState
import dev.ipf.whitenoise.android.state.FileBackedReplyFixtures.storedDescriptor
import dev.ipf.whitenoise.android.state.StagedAttachmentSendClaim
import dev.ipf.whitenoise.android.state.StagedSendHandover
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.fakeFileTransferControl
import dev.ipf.whitenoise.android.state.finishMediaFixture
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.refuseAgentModelPrompt
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerPdfState
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Every tap on Send with files staged ends in a message or a notice, never in silence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentSendFeedbackCoverageTest {
    /** The control: a small zip and a small PDF leave the shelf as one message without a notice. */
    @Test
    fun preparedZipAndPdfAreAcceptedWithoutANotice() =
        eachDocument { shelf ->
            shelf.tapSend()
            assertEquals(listOf(true), shelf.results)
            assertEquals(1, shelf.controller.timeline.size)
            assertTrue(shelf.documents.value.isEmpty())
            assertNull(shelf.state.toast)
        }

    /** The draft's stored file cannot be read while the send prepares it. */
    @Test
    fun aFailedDraftReadIsReported() =
        eachDocument { shelf ->
            shelf.engine.failDraftChunkRead = true
            shelf.tapSend()
            shelf.assertRefusedWithNotice()
        }

    /** The media session ends while the document is prepared, so the chat no longer admits it. */
    @Test
    fun aSendRefusedAfterPreparationIsReported() =
        eachDocument { shelf ->
            shelf.engine.onReadChunk = { shelf.awaitMediaSessionEnd() }
            shelf.tapSend()
            shelf.assertRefusedWithNotice()
        }

    /** Advancing a previously queued hidden failure notice during a pending send must not silence its refusal. */
    @Test
    fun advancingAQueuedHiddenNoticeDuringPendingSendDoesNotSilenceRefusal() =
        eachDocument { shelf ->
            shelf.state.queueHiddenMemberChangeFailure(
                ACCOUNT_REF,
                R.string.toast_couldnt_remove_member,
                listOf("Group A"),
            )
            shelf.state.queueHiddenMemberChangeFailure(
                ACCOUNT_REF,
                R.string.toast_couldnt_remove_member,
                listOf("Group B"),
            )
            val firstToast = requireNotNull(shelf.state.toast)
            shelf.engine.onReadChunk = {
                shelf.state.clearToast(firstToast)
                shelf.awaitMediaSessionEnd()
            }
            shelf.tapSend()
            assertEquals(listOf(false), shelf.results)
            assertEquals(AppText.Resource(R.string.toast_send_failed), shelf.state.toast?.title)
        }

    /** An earlier send, such as a reply that is still uploading, holds the shelf. */
    @Test
    fun aSendBehindAnUnfinishedOneIsReported() =
        eachDocument { shelf ->
            assertNotNull(shelf.claim.tryClaim())
            shelf.tapSend()
            shelf.assertRefusedWithNotice()
            assertEquals(AppText.Resource(R.string.message_discard_still_sending), shelf.state.toast?.title)
        }

    /** A refused dictation Send raises no second notice, and its caption is never handed over. */
    @Test
    fun aQuietRefusalForDictationLeavesNoDuplicateToast() =
        eachDocument { shelf ->
            assertNotNull(shelf.claim.tryClaim())
            var handedOver = false
            val claimHandover = {
                handedOver = true
                true
            }
            shelf.tapRegisteredSend(StagedSendHandover(claimHandover))
            assertEquals(listOf(false), shelf.results)
            assertFalse("a refused send leaves the caption with the dictation", handedOver)
            assertNull(shelf.state.toast)
        }

    /** A prepared dictation attachment remains on the shelf while the final admission waits. */
    @Test
    fun aPreparedDictationAttachmentWaitsBeforeShowingThePendingRow() =
        eachDocument { shelf ->
            val admission = CompletableDeferred<Boolean>()
            var claims = 0
            shelf.tapRegisteredSend(
                StagedSendHandover(
                    claimHandover = {
                        claims++
                        true
                    },
                    awaitHandoverAdmission = admission::await,
                ),
            )
            assertEquals(0, claims)
            assertTrue(shelf.controller.timeline.isEmpty())
            assertTrue(shelf.results.isEmpty())
            assertTrue(shelf.documents.value.isNotEmpty())

            admission.complete(true)
            shelf.settleSend()
            assertEquals(1, claims)
            assertEquals(1, shelf.controller.timeline.size)
            assertEquals(listOf(true), shelf.results)
        }

    /** The composer closes while the send still waits for the document to be inspected. */
    @Test
    fun aSendDroppedDuringTheInspectionIsReported() =
        eachDocument { shelf ->
            shelf.waitForInspection()
            shelf.tapSend()
            assertTrue("the send waits", shelf.results.isEmpty())
            shelf.sender.pdfChoices.cancel(asRefusal = true)
            shelf.assertRefusedWithNotice()
        }

    /** Re-reading a staged file while the PDF question is open reports a refusal instead of staying silent. */
    @Test
    fun reReadingDuringAnOpenPdfQuestionReportsARefusal() =
        eachDocument { shelf ->
            shelf.inspected(PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported))
            shelf.tapSend()
            assertNotNull("the question is open", shelf.sender.pdfChoices.decision)
            shelf.waitForInspection()
            shelf.assertRefusedWithNotice()
        }

    /** Dropping a staged file while the PDF question is open reports a refusal instead of staying silent. */
    @Test
    fun droppingAFileDuringAnOpenPdfQuestionReportsARefusal() =
        eachDocument { shelf ->
            shelf.inspected(PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported))
            shelf.tapSend()
            assertNotNull("the question is open", shelf.sender.pdfChoices.decision)
            shelf.sender.pdfChoices.retainOnly(emptyList())
            shelf.assertRefusedWithNotice()
        }

    /** Once the message row is on screen, a failed or cancelled upload shows there and not twice. */
    @Test
    fun aRefusalAfterTheRowAppearedStaysQuiet() =
        eachDocument { shelf ->
            val attempt =
                AttachmentSendAttempt(shelf.state, shelf.claim, ComposerAgentPrompt("")) { shelf.results += it }
            attempt.markShown()
            attempt.settle(false)
            assertEquals(listOf(false), shelf.results)
            assertNull(shelf.state.toast)
        }

    /** A second refusal for the same reason keeps its own notice, although the equal notice is still on screen. */
    @Test
    fun aReasonGivenTwiceIsNotReplacedByAGenericNotice() =
        eachDocument { shelf ->
            repeat(2) {
                val attempt =
                    AttachmentSendAttempt(shelf.state, shelf.claim, ComposerAgentPrompt("")) { shelf.results += it }
                shelf.state.present(R.string.media_reply_draft_conflict)
                attempt.settle(false)
                assertEquals(AppText.Resource(R.string.media_reply_draft_conflict), shelf.state.toast?.title)
            }
            assertEquals(listOf(false, false), shelf.results)
        }

    /** A send refused because the agent hasn't confirmed its model keeps that notice, not a generic failure. */
    @Test
    fun aModelRefusalKeepsItsOwnNotice() =
        eachDocument { shelf ->
            val attempt =
                AttachmentSendAttempt(shelf.state, shelf.claim, ComposerAgentPrompt("")) { shelf.results += it }
            shelf.state.refuseAgentModelPrompt()
            attempt.settle(false)
            assertEquals(AppText.Resource(R.string.agent_model_send_wait), shelf.state.toast?.title)
            assertEquals(listOf(false), shelf.results)
        }

    /** Choosing not to send a PDF that keeps its metadata is the person's own answer and needs no notice. */
    @Test
    fun cancellingThePdfQuestionStaysQuiet() =
        eachDocument { shelf ->
            shelf.inspected(PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported))
            shelf.tapSend()
            shelf.sender.pdfChoices.cancel()
            assertEquals(listOf(false), shelf.results)
            assertNull(shelf.state.toast)
        }

    /** Runs [block] once with a small zip staged and once with a small PDF. */
    private fun eachDocument(block: suspend TestScope.(StagedDocumentShelf) -> Unit) {
        val zip = byteArrayOf(0x50, 0x4b, 3, 4) + ByteArray(600) { it.toByte() }
        listOf(
            StagedDocumentCase("notes.zip", "application/zip", zip),
            StagedDocumentCase("report.pdf", "application/pdf", pdfFixture("ghostscript")),
        ).forEach { case -> withShelf(case, block) }
    }

    /** Stages [case] over a real controller and draft store, and ends its work afterwards. */
    private fun withShelf(
        case: StagedDocumentCase,
        block: suspend TestScope.(StagedDocumentShelf) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val size = case.bytes.size.toULong()
        val row = storedDescriptor("doc-1", case.name, case.mediaType, size)
        val engine = FileBackedReplyEngine(draftContent("", null, row), mapOf("doc-1" to case.bytes))
        val state = replyAppState(dispatcher, acceptingEveryMessage(engine))
        val controller = realAdmissionController(state)
        try {
            controller.retryMembers()
            block(StagedDocumentShelf(case, engine, state, controller, this))
        } finally {
            finishMediaFixture(controller, state)
            Dispatchers.resetMain()
        }
    }
}

/** The reply engine refuses any message that is not a reply; this boundary admits those as MDK does. */
private fun acceptingEveryMessage(engine: FileBackedReplyEngine): MarmotInterface =
    object : MarmotInterface by engine.marmot {
        /** Admits the message under its own token. */
        override suspend fun sendPreparedMediaWithClientToken(
            accountRef: String,
            groupIdHex: String,
            attachments: List<MediaAttachmentReferenceFfi>,
            caption: String?,
            clientToken: String,
            consumingDraft: MessageDraftRevisionFfi?,
        ) = LocalSendAcceptanceFfi(clientToken, CONFIRMED_MESSAGE_ID)

        /** Uploads a cleaned copy, such as a PDF without its metadata, and leaves admission to the send. */
        override suspend fun uploadMediaFilesWithClientToken(
            accountRef: String,
            groupIdHex: String,
            request: MediaFileUploadRequestFfi,
            control: MediaFileTransferControlFfi,
            clientToken: String,
        ) = MediaUploadSubmissionFfi(engine.marmot.uploadMediaFiles(accountRef, groupIdHex, request, control), null)
    }

private class StagedDocumentCase(
    val name: String,
    val mediaType: String,
    val bytes: ByteArray,
)

/** One stored document on the composer's shelf, driven through the production Send boundary. */
private class StagedDocumentShelf(
    case: StagedDocumentCase,
    val engine: FileBackedReplyEngine,
    val state: WhiteNoiseAppState,
    val controller: ConversationController,
    private val scope: TestScope,
) {
    private val uri = Uri.parse("content://documents/${case.name}")
    private val name = case.name
    private val prepared =
        DraftPreparedPhoto(
            attachment =
                MessageDraftAttachmentFfi(
                    id = "doc-1",
                    fileName = case.name,
                    mediaType = case.mediaType,
                    plaintext = ByteArray(0),
                    dim = null,
                    thumbhash = null,
                    durationSeconds = null,
                    waveformSamples = emptyList(),
                ),
            attachmentDigest = case.name,
            storedBytes = case.bytes.size.toLong(),
        )
    val sender = composerSender(state, controller)
    val claim = StagedAttachmentSendClaim()
    val documents = mutableStateOf(listOf(uri))
    val results = mutableListOf<Boolean>()

    private val readStarted = CountDownLatch(1)
    private val sessionEnded = CountDownLatch(1)
    private val attachments = staged()

    init {
        inspected(PdfMetadataResult.NotPdf)
    }

    /** Records [metadata] as the finished inspection of the document. */
    fun inspected(metadata: PdfMetadataResult) {
        sender.pdfChoices.record(uri, ComposerPdfState(name, metadata, prepared))
    }

    /** Puts the document back into an inspection that never finishes. */
    fun waitForInspection() = sender.pdfChoices.reading(uri)

    /** Holds the preparing read until Main has ended the media session it started in. */
    fun awaitMediaSessionEnd() {
        readStarted.countDown()
        check(sessionEnded.await(5, TimeUnit.SECONDS))
    }

    /** Taps Send and runs the work for a bounded time, because a send that waits never becomes idle. */
    fun tapSend() {
        attachments.confirmAndSend(ComposerAgentPrompt(""), onResult = { results += it })
        settleSend()
    }

    /** Sends through the registered non-composer sender path (dictation). */
    fun tapRegisteredSend(handover: StagedSendHandover) {
        attachments.dispatchRegisteredSend("", handover) { results += it }
        settleSend()
    }

    /** Drives preparation and acceptance without advancing indefinitely through a held step. */
    fun settleSend() {
        repeat(SETTLE_ROUNDS) {
            scope.testScheduler.advanceTimeBy(SETTLE_STEP_MS)
            scope.testScheduler.runCurrent()
            if (readStarted.count == 0L && sessionEnded.count == 1L) {
                state.switchMediaSessionForTest(null)
                sessionEnded.countDown()
            }
            Thread.sleep(1L)
        }
    }

    /** The send was refused once, kept the document and raised a notice. */
    fun assertRefusedWithNotice() {
        assertEquals(name, listOf(false), results)
        assertEquals("$name stays on the shelf", listOf(uri), documents.value)
        assertNotNull("$name was refused without a word", state.toast)
    }

    /** The row is on screen and its upload starts next, whose cancel handle would load the native library. */
    private fun standInForNativeUploads() {
        val uploads = controller.retainedMediaUploads
        uploads.keysSnapshot().mapNotNull(uploads::get).forEach { it.newTransferControl = ::fakeFileTransferControl }
    }

    /** The composer's staged attachments, holding the prepared document. */
    private fun staged(): ConversationStagedAttachments {
        val context = state.appContext
        val messages = PhotoEditorMessages("", "", "", "")
        val draftState = ConversationMediaDraftState(state, controller, context, state.mutationsScope, messages)
        draftState.updateInputs(emptyList(), documents.value, ACCOUNT_REF)
        @Suppress("UNCHECKED_CAST")
        val preparedDocuments =
            ConversationMediaDraftState::class.java
                .getDeclaredField("preparedDocuments\$delegate")
                .apply { isAccessible = true }
                .get(draftState) as MutableState<Map<Uri, DraftPreparedPhoto>>
        preparedDocuments.value = mapOf(uri to prepared)
        val media = mutableStateOf(emptyList<PendingMediaSlot>())
        val documentIds = mutableStateOf(mapOf(uri.toString() to "doc-1"))
        val group = controller.group.groupIdHex
        val states =
            StagedAttachmentStates(
                mediaSlots = media,
                documentUris = documents,
                documentDraftIds = documentIds,
                mediaPreviewIndex = mutableStateOf(null),
                stagedDocument = mutableStateOf(null),
                importedShareFiles = PrivateShareFiles(context),
                sendClaim = claim,
                importedShareShelf = ImportedShareComposerShelf(media, documents, documentIds, ACCOUNT_REF, group),
                importedShareAccount = ACCOUNT_REF,
                activeMediaDraft = AtomicReference(draftState),
            )
        val chat = chatListItemFromProjection(notificationChatListRow())
        val owner = StagedAttachmentOwner(state, controller, chat, sender, context)
        return ConversationStagedAttachments(owner, states, draftState, ::standInForNativeUploads)
    }

    private companion object {
        const val SETTLE_ROUNDS = 300
        const val SETTLE_STEP_MS = 10L
    }
}
