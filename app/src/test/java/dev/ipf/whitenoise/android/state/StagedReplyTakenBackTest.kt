package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.SHARED_DOC_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyAppState
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyController
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyRecord
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.stagedComposer
import dev.ipf.whitenoise.android.ui.conversation.ComposerImageDropImport
import dev.ipf.whitenoise.android.ui.conversation.ConversationStagedAttachments
import dev.ipf.whitenoise.android.ui.conversation.registeredSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A dictated reply with a staged document can be taken back until its pending message appears (#5926). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class StagedReplyTakenBackTest {
    /** A refused handover puts the stored draft back, keeps the reply choice and document, and uploads nothing. */
    @Test
    fun aRefusedHandoverRestoresTheStoredDraft() =
        stagedReply { boundary, controller, staged ->
            val events = mutableListOf<String>()
            staged.dictate(backgroundScope, events, claim = false)
            joinMutations(controller.appState)

            assertEquals(listOf("claimed", "accepted false"), events)
            assertEquals(0, boundary.uploadAttempts)
            assertNull(boundary.admittedCaption)
            assertEquals("the reply was staged before the handover", "spoken", boundary.stagedCaption)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
            assertNull("the draft names no reply again", boundary.currentDraft?.replyToMessageIdHex)
            assertEquals(TARGET, controller.replyingTo?.messageIdHex)
            assertEquals(1, staged.pendingDocumentUris.size)
            assertEquals(0, controller.timeline.size)
            assertNull("the dictation reports its own outcome", controller.appState.toast)
        }

    /** The dictation controls are released with the visible reply, before its document has uploaded. */
    @Test
    fun anAcceptedHandoverIsReportedBeforeTheUpload() =
        stagedReply { boundary, controller, staged ->
            val events = mutableListOf<String>()
            boundary.onUploadStarted = { events += "upload" }
            staged.dictate(backgroundScope, events, claim = true)
            joinMutations(controller.appState)

            assertEquals(listOf("claimed", "published", "upload", "accepted true"), events)
            assertEquals("spoken", boundary.admittedCaption)
        }

    /**
     * The reply was chosen on a message that was still being sent. It gets its event ID after Send began and is deleted
     * while the draft with the document is stored, so no loaded row leads from its send token to it anymore.
     */
    @Test
    fun aReplyConfirmedAfterSendBeganIsNotSentOnceItIsDeleted() =
        stagedReply { boundary, controller, staged ->
            val token = "send-token"
            val state = controller.appState
            controller.replyingTo = replyRecord(token)
            boundary.onReplyStaged = {
                // The fixture uses the test dispatcher. Remove the target before the fake save returns.
                val removed = TimelineMessageChangeFfi.Remove(TARGET, TimelineRemoveReasonFfi.PRUNED)
                controller.applyTimelineChanges(listOf(removed))
            }
            val drops = ComposerImageDropImport(backgroundScope, { "" }, { uri, _ -> uri }, {})
            val prepared = staged.registeredSender(drops)
            controller.stagedAttachmentSender =
                StagedAttachmentSender(hasStaged = { true }, isBusy = { false }) { caption, handover, onResult ->
                    controller.upsertProjectedRecord(hydratedRecord(TARGET, 10uL, "mine").copy(clientToken = token))
                    controller.publishTimelineFromIndexes()
                    backgroundScope.launch {
                        onResult(prepared.sendWithCaption(caption, handover::claim, handover::published))
                    }
                }
            state.attachConversationController(controller)
            val request =
                ConversationDictationSendRequest(
                    accountRef = ConversationMediaSendFixtures.ACCOUNT_REF,
                    groupIdHex = MediaReplyDraftAdmissionFixture.GROUP_ID,
                    expectedDraftRevision =
                        state.composerDraftGeneration(
                            ConversationMediaSendFixtures.ACCOUNT_REF,
                            MediaReplyDraftAdmissionFixture.GROUP_ID,
                        ),
                    expectedDraftText = "",
                    payload = "spoken",
                    replyToMessageIdHex = token,
                )

            val accepted = state.sendDictationTranscriptIfOriginUnchanged(request)
            joinMutations(state)

            assertEquals("the draft was stored before the claim", "spoken", boundary.stagedCaption)
            assertFalse("its row is gone", controller.timeline.any { it.record.messageIdHex == TARGET })
            assertFalse(accepted)
            assertEquals(0, boundary.uploadAttempts)
            assertNull(boundary.admittedCaption)
            assertEquals("spoken", boundary.currentDraft?.content)
            assertEquals(listOf(SHARED_DOC_ID), boundary.currentDraft?.mediaAttachments?.map { it.id })
            assertEquals(1, staged.pendingDocumentUris.size)
            assertNull("the deleted target cannot become the next reply", controller.replyingTo)
            assertNull("the restored PDF draft names no reply", boundary.currentDraft?.replyToMessageIdHex)
            assertEquals("no message is pending", emptySet<String>(), controller.optimisticMessages.keys)
        }

    /** Dictates over the staged document through the sender it registers, noting when its owner is asked and told. */
    private suspend fun ConversationStagedAttachments.dictate(
        scope: CoroutineScope,
        events: MutableList<String>,
        claim: Boolean,
    ) {
        val drops = ComposerImageDropImport(scope, { "" }, { uri, _ -> uri }, {})
        val claimHandover = {
            events += "claimed"
            claim
        }
        val accepted = registeredSender(drops).sendWithCaption("spoken", claimHandover) { events += "published" }
        events += "accepted $accepted"
    }

    /** Runs [block] on a mounted reply whose text and one prepared document are already the stored draft. */
    private fun stagedReply(
        block:
            suspend TestScope.(
                ReplyDraftAdmissionBoundary,
                ConversationController,
                ConversationStagedAttachments,
            ) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("reply", ".pdf").apply { writeBytes(pdfFixture("ghostscript")) }
        val uri = Uri.fromFile(file)
        val boundary = ReplyDraftAdmissionBoundary(expectedTarget = TARGET)
        val state = replyAppState(context, dispatcher, boundary, marmotIoDispatcher = dispatcher)
        val controller = replyController(state)
        try {
            controller.retryMembers()
            controller.replyingTo = replyRecord(TARGET)
            val ids = mapOf(uri.toString() to SHARED_DOC_ID)
            val staged = stagedComposer(context, state, controller, backgroundScope, listOf(uri), ids)
            val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[uri])
            boundary.installDraft("spoken", listOf(SHARED_DOC_ID to prepared))
            block(boundary, controller, staged)
        } finally {
            file.delete()
            finishMediaFixture(controller, state)
            Dispatchers.resetMain()
        }
    }

    private companion object {
        val TARGET = "e6".repeat(32)
    }
}
