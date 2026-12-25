package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.Context
import android.net.Uri
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.InMemoryDraftPersistence
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.retainedAgentRequestProgress
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaDraftState
import dev.ipf.whitenoise.android.ui.conversation.PhotoEditorMessages
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelSendCheck
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.SendReleasedDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A Send held with the owner the production model gate captures stops counting whenever its release could no longer
 * send the draft. The recovery label reads it in composition, as the model notice does, and turns to "Use" at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerModelSendOwnerTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val appState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { VIEWER },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = VIEWER)),
            activeAccountRef = ACCOUNT,
        )
    private val controller =
        ConversationController(
            appState = appState,
            initialGroup = StateRecords.groupRecord(groupIdHex = GROUP, nostrGroupIdHex = "04".repeat(32)),
            initialMemberSnapshot =
                GroupMemberSnapshot(
                    listOf(AppGroupMemberRecordFfi(VIEWER, ACCOUNT, true), AppGroupMemberRecordFfi(AGENT, null, false)),
                ),
        ).apply { membersVerified = true }

    // Written by the composition that reads the label, so it shows what that composition last saw.
    private var label: String? = null
    private val textState = ComposerTextState(TextFieldValue("hello"))
    private val change =
        AgentModelChange(AgentRequestTarget("row", AGENT, isSession = true), "session", "model", "token")
    private val choices = AgentModelPromptChoices(setOf(AGENT), listOf(change))

    private val shelfScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Clears the controller and the shelf's scope so their jobs end with the test. */
    @After
    fun tearDown() {
        shelfScope.cancel()
        controller.onCleared()
    }

    /**
     * Dictation in this chat's composer leaves the draft text alone until it finishes, but Send must wait for it. The
     * recovery says "Use" instead of promising a send that would not happen.
     */
    @Test
    fun dictationInTheComposerEndsTheHeldSendsOwnership() {
        showHeldSend()

        composeRule.runOnIdle {
            val mode = ConversationDictationMode.InApp
            val target = ConversationDictationTarget(ACCOUNT, GROUP, TextFieldValue(), 0L, mode)
            appState.conversationDictation.state = ConversationDictationState.Listening(1L, target, 0L)
        }
        composeRule.runOnIdle { assertEquals("use", label) }
    }

    /**
     * A tapped agent answer may still change the draft, so Send waits for it though the text is unchanged so far. The
     * recovery says "Use" while it is pending.
     */
    @Test
    fun aPendingAgentAnswerEndsTheHeldSendsOwnership() {
        showHeldSend()

        val answer = CompletableDeferred<Unit>()
        val scope = MainScope()
        composeRule.runOnIdle { scope.launch { textState.answerWrites.track { answer.await() } } }
        composeRule.runOnIdle { assertEquals("use", label) }
        answer.complete(Unit)
        scope.cancel()
    }

    /** Choosing a reply again, even the same one, ends the held Send's ownership, and the label turns to "Use". */
    @Test
    fun aReplyChangeEndsTheHeldSendsOwnership() {
        showHeldSend()

        composeRule.runOnIdle { controller.replyingTo = null }
        composeRule.runOnIdle { assertEquals("use", label) }
    }

    /**
     * Two edits in one frame that leave the text as it was still change the draft the Send was held for, so the
     * recovery says "Use" even though the text it would send reads the same.
     */
    @Test
    fun aDraftEditRevertedInOneFrameEndsTheHeldSendsOwnership() {
        showHeldSend()

        composeRule.runOnIdle {
            textState.updateValue(TextFieldValue("hello!"))
            textState.updateValue(TextFieldValue("hello"))
        }
        composeRule.runOnIdle { assertEquals("use", label) }
    }

    /**
     * A saved crop or quality change moves the shelf's edit fence and leaves its picks as they were, so the held Send
     * no longer owns the shelf and the recovery says "Use". Saving needs a decoded photo and the native committer, so
     * the test moves the same fence by removing a staged document, which also leaves the picks unchanged here.
     */
    @Test
    fun anAttachmentEditEndsTheHeldSendsOwnership() {
        val shelf =
            ConversationMediaDraftState(appState, controller, context, shelfScope, PhotoEditorMessages("", "", "", ""))
        val document = Uri.parse("content://media/document/1")
        shelf.updateInputs(emptyList(), listOf(document), ACCOUNT)
        showHeldSend { shelf.captureSendSettlement() }

        composeRule.runOnIdle { shelf.releasePreparedDocument(document) }
        composeRule.runOnIdle { assertEquals("use", label) }
    }

    /**
     * Holds a Send with the owner the production model gate captures, including [captureShelfOwner] for the staged
     * attachments, and reads the label through [dev.ipf.whitenoise.android.state.AgentModelHeldSend.sends], as
     * `recoverySends` does for the notice.
     */
    private fun showHeldSend(captureShelfOwner: () -> () -> Boolean = { { true } }) {
        val held = controller.retainedAgentRequestProgress().apply { beginModelChange(change) }.heldSend
        var gate: ComposerModelSendCheck? = null
        composeRule.setContent {
            val chrome = rememberComposerAgentChrome(controller, null, textState, false, captureShelfOwner) {}
            val check = requireNotNull(chrome.modelGate)("hello").also { gate = it }
            // This chat parses no mentions without the runtime, so the draft's choices are the ones held here.
            check.copy(readChoices = { choices }).SendReleasedDraft("hello", { true }) {}
            label = if (held.sends(change, textState)) "send" else "use"
        }
        composeRule.runOnIdle {
            val owner = requireNotNull(requireNotNull(gate).captureOwner())
            held.captureRefusal("hello", textState, owner)(choices)
        }
        composeRule.runOnIdle { assertEquals("send", label) }
    }

    private companion object {
        const val ACCOUNT = "alice"
        val VIEWER = "01".repeat(32)
        val GROUP = "b2".repeat(32)
        val AGENT = "aa".repeat(32)
    }
}
