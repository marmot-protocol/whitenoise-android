package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.joinMutations
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyAppState
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyController
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.replyRecord
import dev.ipf.whitenoise.android.state.MediaReplyDraftAdmissionFixture.stagedComposer
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.appState
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.sentSummary
import dev.ipf.whitenoise.android.state.SendScenarioFixtures.textController
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import dev.ipf.whitenoise.android.ui.conversation.captureDraftAndReplySettlement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** What reaches MDK, and what stays in the draft, when a translation the person edited is sent. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EditedTranslationSendTest {
    /** An edited translation is published with the spaces and line breaks it was left with, other text without them. */
    @Test
    fun aMessagePublishesTheEditedTranslationExactly() =
        runTest {
            for (edited in listOf(true, false)) {
                val published = mutableListOf<String>()
                val state = appState()
                val controller =
                    textController(state) { _, _, _, text ->
                        published += text
                        sentSummary()
                    }
                try {
                    state.sendConversationText(
                        controller,
                        EDITED,
                        composerPrompt = ComposerAgentPrompt(EDITED, draftText = DRAFT, exactText = edited),
                    )
                    assertEquals(listOf(if (edited) EDITED else EDITED.trim()), published)
                } finally {
                    controller.onCleared()
                }
            }
        }

    /** The caption of an attachment reply is staged and admitted exactly as the person edited it. */
    @Test
    fun anAttachmentReplyAdmitsTheEditedTranslationExactly() =
        runTest {
            for (edited in listOf(true, false)) {
                val expected = if (edited) EDITED else EDITED.trim()
                val dispatcher = StandardTestDispatcher(testScheduler)
                Dispatchers.setMain(dispatcher)
                val context = ApplicationProvider.getApplicationContext<Context>()
                val document = File.createTempFile("edited-reply", ".txt").apply { writeText("payload") }
                val uri = Uri.fromFile(document)
                val target = "e9".repeat(32)
                val boundary = ReplyDraftAdmissionBoundary(expectedTarget = target)
                val state = replyAppState(context, dispatcher, boundary)
                val controller = replyController(state)
                try {
                    controller.retryMembers()
                    controller.replyingTo = replyRecord(target)
                    val ids = mapOf(uri.toString() to DOCUMENT_ID)
                    val staged = stagedComposer(context, state, controller, backgroundScope, listOf(uri), ids)
                    val prepared = checkNotNull(staged.mediaDraftState.preparedDocumentAttachments()[uri])
                    boundary.installDraft(DRAFT, listOf(DOCUMENT_ID to prepared))
                    val accepted = CompletableDeferred<Boolean>()
                    staged.confirmAndSend(
                        ComposerAgentPrompt(EDITED, draftText = DRAFT, exactText = edited),
                        accepted::complete,
                    )
                    joinMutations(state)

                    assertTrue(accepted.await())
                    assertEquals(expected, boundary.stagedCaption)
                    assertEquals(expected, boundary.admittedCaption)
                } finally {
                    document.delete()
                    finishMediaFixture(controller, state)
                    Dispatchers.resetMain()
                }
            }
        }

    /** An attachment send accepted after the translation was edited again leaves the stored original it belongs to. */
    @Test
    fun aTranslationEditedDuringAnAttachmentSendKeepsTheStoredOriginal() {
        for (editedSince in listOf(true, false)) {
            val state = appState()
            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(DRAFT))
            val controller = textController(state) { _, _, _, _ -> sentSummary() }
            try {
                val sendOwnsDraft = captureDraftAndReplySettlement(state, controller)
                if (editedSince) {
                    controller.unsavedEdits.changeTranslation(ComposerTranslationEdit(DRAFT, "de", "Moin moin"))
                }
                assertEquals(!editedSince, sendOwnsDraft())
                assertEquals(DRAFT, state.draftFor(ACCOUNT_REF, GROUP_ID))
            } finally {
                controller.onCleared()
            }
        }
    }

    /**
     * An attachment send waits for its checks after the tap. A translation edited in that time stays with its original
     * when the send succeeds, although only the translation changed.
     */
    @Test
    fun aTranslationEditedBeforeAnAttachmentSendIsAdmittedSurvivesIt() =
        runTest {
            for (editedSince in listOf(true, false)) {
                val dispatcher = StandardTestDispatcher(testScheduler)
                Dispatchers.setMain(dispatcher)
                val context = ApplicationProvider.getApplicationContext<Context>()
                val document = File.createTempFile("edited-caption", ".txt").apply { writeText("payload") }
                val uri = Uri.fromFile(document)
                val boundary = ReplyDraftAdmissionBoundary(expectedTarget = "")
                val state = replyAppState(context, dispatcher, boundary)
                val captions = mutableListOf<String?>()
                val controller = publishingController(state, captions)
                try {
                    controller.retryMembers()
                    val ids = mapOf(uri.toString() to DOCUMENT_ID)
                    val staged = stagedComposer(context, state, controller, backgroundScope, listOf(uri), ids)
                    state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(DRAFT))
                    val sentEdit = ComposerTranslationEdit(DRAFT, "de", EDITED)
                    controller.unsavedEdits.changeTranslation(sentEdit)
                    val accepted = CompletableDeferred<Boolean>()
                    staged.confirmAndSend(
                        ComposerAgentPrompt(EDITED, draftText = DRAFT, exactText = true),
                        accepted::complete,
                    )
                    val newer = sentEdit.copy(text = "Moin moin")
                    if (editedSince) controller.unsavedEdits.changeTranslation(newer)
                    joinMutations(state)

                    assertTrue(accepted.await())
                    assertEquals(listOf(EDITED), captions)
                    assertEquals(if (editedSince) DRAFT else null, state.draftFor(ACCOUNT_REF, GROUP_ID))
                    assertEquals(if (editedSince) newer else null, controller.unsavedEdits.translation)
                } finally {
                    document.delete()
                    finishMediaFixture(controller, state)
                    Dispatchers.resetMain()
                }
            }
        }

    /** A chat whose attachments upload and publish at once, collecting the published captions. */
    private fun publishingController(
        state: WhiteNoiseAppState,
        captions: MutableList<String?>,
    ) = ConversationController(
        appState = state,
        initialGroup = SendScenarioFixtures.group(),
        initialMemberSnapshot = SendScenarioFixtures.memberSnapshot(),
        groupRosterReader = { _, _ -> ConversationMediaSendFixtures.authoritativeRoster() },
        mediaUploader = { _, _, request -> acceptedUploadResult(request.attachments.size) },
        mediaImetaTagsBuilder = { _, _, _ -> listOf(ConversationMediaSendFixtures.mediaImetaTag()) },
        mediaPublisher = { _, _, _, caption ->
            captions += caption
            sentSummary()
        },
        markdownParser = { StateRecords.markdown() },
    ).apply { membersVerified = true }

    private companion object {
        const val DRAFT = "Hello"
        const val EDITED = "  Moin\n"
        const val DOCUMENT_ID = "document-1"
    }
}
