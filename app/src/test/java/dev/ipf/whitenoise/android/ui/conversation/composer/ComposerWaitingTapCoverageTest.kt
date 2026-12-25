package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.InMemoryDraftPersistence
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentMessageTargetPreferences
import dev.ipf.whitenoise.android.state.currentControllerTargetHex
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.conversation.agent.captureTap
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A tap on an enabled Send counts even while the group's recipients are being read, and shows that it is working. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerWaitingTapCoverageTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val textState = ComposerTextState(TextFieldValue(CAPTION, TextRange(CAPTION.length)))
    private var settled by mutableStateOf(false)
    private var sameFiles by mutableStateOf(true)
    private var preparing by mutableStateOf(false)
    private var answerNow = true
    private var answer: ((Boolean) -> Unit)? = null
    private var refreshes = 0
    private var unresolved = 0
    private val sent = mutableListOf<String>()

    /** A tap on files made while the recipients are read goes out once, without a notice. */
    @Test
    fun attachmentTapIsSentOnceTheReadSettles() {
        show(attachments = true)
        tap()
        settle()
        assertEquals(listOf(CAPTION), sent)
        assertEquals("a delivered tap needs no notice", 0, unresolvedAfterTheLimit())
    }

    /** A tap on text alone waits for the recipients in the same way. */
    @Test
    fun textTapIsSentOnceTheReadSettles() {
        show(attachments = false)
        tap()
        settle()
        assertEquals(listOf(CAPTION), sent)
    }

    /** A person who sees nothing taps again. That must neither restart the read nor send twice. */
    @Test
    fun repeatedTapsShareOneReadAndOneSend() {
        show(attachments = true)
        repeat(3) { tap() }
        assertEquals(1, refreshes)
        settle()
        assertEquals(listOf(CAPTION), sent)
    }

    /** The wait has a limit: the person is told once, and a late answer sends nothing. */
    @Test
    fun aReadThatNeverSettlesIsReportedOnce() {
        show(attachments = true)
        tap()
        assertEquals(1, unresolvedAfterTheLimit())
        settle()
        assertEquals("a reported tap no longer sends", emptyList<String>(), sent)
        tap()
        assertEquals("the next tap works", listOf(CAPTION), sent)
    }

    /** The tap was for the text it saw, so other text is never sent by it. */
    @Test
    fun editingTheTextWithdrawsTheTap() {
        show(attachments = true)
        tap()
        composeRule.runOnIdle { textState.updateValue(TextFieldValue("Other")) }
        settle()
        assertEquals(emptyList<String>(), sent)
        assertEquals(0, unresolvedAfterTheLimit())
    }

    /** The tap was for the files it saw, so other files drop the tap and restore Send at once. */
    @Test
    fun changingTheFilesWithdrawsTheTap() {
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = true)
        composeRule.runOnIdle { sameFiles = false }
        composeRule.waitForIdle()
        assertProgress(shown = false)
        send().assertIsEnabled()
        settle()
        assertEquals(emptyList<String>(), sent)
    }

    /** Replacing a stale waiting tap starts a fresh wait that the old timeout cannot clear. */
    @Test
    fun replacingAStaleTapKeepsTheNewTapAlivePastTheOldTimeout() {
        show(attachments = true)
        tap()
        composeRule.mainClock.advanceTimeBy(COMPOSER_WAITING_TAP_MS - 500)
        composeRule.waitForIdle()
        composeRule.runOnIdle { sameFiles = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { sameFiles = true }
        composeRule.waitForIdle()
        tap()
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        settle()
        assertEquals(listOf(CAPTION), sent)
        assertEquals(0, unresolved)
    }

    /** Keyboard Send while attachments are still preparing never starts a waiting tap or shows the ring. */
    @Test
    fun keyboardSendWhileAttachmentsArePreparingDoesNotStartAWait() {
        preparing = true
        show(attachments = true)
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.waitForIdle()
        waitForProgress()
        assertEquals(0, refreshes)
        assertProgress(shown = false)
        assertEquals(0, unresolvedAfterTheLimit())
    }

    /** Editing the draft as recipients resolve drops the waiting tap instead of sending the edited text. */
    @Test
    fun editingTextAsRecipientsResolveDropsTheWaitingTap() {
        show(attachments = true)
        tap()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { settled = true }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnUiThread { textState.updateValue(TextFieldValue("Edited caption")) }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), sent)
        assertEquals(1, refreshes)
    }

    /** Changing the reply, edit or saved agent target invalidates the captured tap. */
    @Test
    fun captureTapDropsWhenReplyEditOrSavedTargetChanges() {
        val viewer = "01".repeat(32)
        val agentA = "aa".repeat(32)
        val agentB = "bb".repeat(32)
        val account = "alice"
        val group = "b2".repeat(32)
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(InMemoryDraftPersistence()),
                accountIdHexResolver = { viewer },
                accounts = listOf(StateRecords.accountSummary(label = account, accountIdHex = viewer)),
                activeAccountRef = account,
            )
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = account)
        val controller =
            ConversationController(
                appState = state,
                initialGroup = StateRecords.groupRecord(groupIdHex = group, nostrGroupIdHex = "04".repeat(32)),
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(
                            AppGroupMemberRecordFfi(viewer, account, true),
                            AppGroupMemberRecordFfi(agentA, null, false),
                            AppGroupMemberRecordFfi(agentB, null, false),
                        ),
                    ),
            )
        try {
            state.agentMessageTargetPreferences.updateTarget(account, group, agentA)
            assertEquals(agentA, state.currentControllerTargetHex(controller))

            val replyTap = controller.captureTap { true }
            assertTrue(replyTap())
            controller.replyingTo = null
            assertFalse(replyTap())

            val editTap = controller.captureTap { true }
            assertTrue(editTap())
            controller.editingMessageId = "edit-1"
            assertFalse(editTap())
            controller.editingMessageId = null

            val targetTap = controller.captureTap { true }
            assertTrue(targetTap())
            state.agentMessageTargetPreferences.updateTarget(account, group, agentB)
            assertFalse(targetTap())
        } finally {
            controller.onCleared()
        }
    }

    /** The ring appears after a short delay and leaves when the message goes out. */
    @Test
    fun aTapWaitingForItsRecipientsShowsProgress() {
        show(attachments = true)
        tap()
        assertProgress(shown = false)
        waitForProgress()
        assertProgress(shown = true)
        settle()
        assertProgress(shown = false)
        assertEquals(listOf(CAPTION), sent)
    }

    /** The ring also covers a slow send, and a refusal gives Send back. */
    @Test
    fun aSlowAttachmentSendShowsProgressUntilItIsAnswered() {
        settled = true
        answerNow = false
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = true)
        composeRule.runOnIdle { requireNotNull(answer)(false) }
        assertProgress(shown = false)
        send().assertIsEnabled()
    }

    /** A send that is answered at once never flashes the ring. */
    @Test
    fun aQuickSendShowsNoProgress() {
        settled = true
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = false)
    }

    private fun send() = composeRule.onNodeWithContentDescription(context.getString(R.string.send))

    /** Moves time past the delay before the ring appears. */
    private fun waitForProgress() {
        composeRule.mainClock.advanceTimeBy(COMPOSER_SEND_PROGRESS_DELAY_MS + 100)
        composeRule.waitForIdle()
    }

    /** Checks whether the ring takes the place of Send. */
    private fun assertProgress(shown: Boolean) =
        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.sending))
            .assertCountEquals(if (shown) 1 else 0)

    /** Taps Send, which must look enabled. */
    private fun tap() {
        send().assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }

    /** Finishes the recipient read. */
    private fun settle() {
        composeRule.runOnIdle { settled = true }
        composeRule.waitForIdle()
    }

    /** Moves time past the limit of the wait and returns how often the person was told. */
    private fun unresolvedAfterTheLimit(): Int {
        composeRule.mainClock.advanceTimeBy(COMPOSER_WAITING_TAP_MS + 100)
        composeRule.waitForIdle()
        return unresolved
    }

    /** Shows the production composer with a recipient preview the test controls. */
    private fun show(attachments: Boolean) =
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { text, onAccepted ->
                            sent += text
                            onAccepted()
                        },
                        textState = textState,
                        hasPendingAttachments = attachments,
                        attachmentsPreparing = preparing,
                        onSendAttachments = { prompt, onResult ->
                            sent += prompt.text
                            answer = onResult
                            if (answerNow) onResult(true)
                        },
                        agentRecipientPreview = { draft -> preview(draft, settled) },
                    )
                }
            }
        }

    private fun preview(
        draft: String,
        known: Boolean,
    ) = ComposerAgentRecipientPreview(
        outgoing = draft,
        addressed = emptyList<String>().takeIf { known },
        refresh = { refreshes++ },
        captureTap = { { sameFiles } },
        onUnresolved = { unresolved++ },
        isCurrent = { known },
    )

    private companion object {
        const val CAPTION = "Caption"
    }
}
