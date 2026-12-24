package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.pdf.pdfFixture
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.SHARED_DOC_ID
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyAppState
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyController
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyRecord
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.stagedComposer
import dev.ipf.whitenoise.android.ui.conversation.ConversationStagedAttachments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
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
            staged.sendSpoken(events, claim = false)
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
        }

    /** The dictation controls are released with the visible reply, before its document has uploaded. */
    @Test
    fun anAcceptedHandoverIsReportedBeforeTheUpload() =
        stagedReply { boundary, controller, staged ->
            val events = mutableListOf<String>()
            boundary.onUploadStarted = { events += "upload" }
            staged.sendSpoken(events, claim = true)
            joinMutations(controller.appState)

            assertEquals(listOf("claimed", "published", "upload", "accepted true"), events)
            assertEquals("spoken", boundary.admittedCaption)
        }

    /** Sends the staged document the way a dictation does, noting when its owner is asked and told. */
    private fun ConversationStagedAttachments.sendSpoken(
        events: MutableList<String>,
        claim: Boolean,
    ) {
        val handover =
            StagedSendHandover(
                claimHandover = {
                    events += "claimed"
                    claim
                },
                onPublished = { events += "published" },
            )
        confirmAndSend(ComposerAgentPrompt("spoken"), { events += "accepted $it" }, handover = handover)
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
        val state = replyAppState(context, dispatcher, boundary)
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
