package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.InMemoryDraftPersistence
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.retainedAgentRequestProgress
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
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
 * The owner a held Send captures through the production model gate ends whenever the release could no longer send the
 * draft, and a label that reads it in composition, as the model notice does, sees that at once.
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

    // Written by the composition that reads the owner, so it shows what that composition last saw.
    private var owns: Boolean? = null
    private val textState = ComposerTextState(TextFieldValue("hello"))

    /** Clears the controller so its jobs end with the test. */
    @After
    fun tearDown() {
        controller.onCleared()
    }

    /**
     * Dictation in this chat's composer leaves the draft text alone until it finishes, but Send must wait for it. The
     * held Send stops owning the draft, so the recovery says "Use" instead of promising a send that would not happen.
     */
    @Test
    fun dictationInTheComposerEndsTheHeldSendsOwnership() {
        showHeldSend()
        composeRule.runOnIdle { assertEquals(true, owns) }

        composeRule.runOnIdle {
            val mode = ConversationDictationMode.InApp
            val target = ConversationDictationTarget(ACCOUNT, GROUP, TextFieldValue(), 0L, mode)
            appState.conversationDictation.state = ConversationDictationState.Listening(1L, target, 0L)
        }
        composeRule.runOnIdle { assertEquals(false, owns) }
    }

    /**
     * A tapped agent answer may still change the draft, so Send waits for it though the text is unchanged so far. The
     * held Send stops owning the draft while it is pending.
     */
    @Test
    fun aPendingAgentAnswerEndsTheHeldSendsOwnership() {
        showHeldSend()
        composeRule.runOnIdle { assertEquals(true, owns) }

        val answer = CompletableDeferred<Unit>()
        val scope = MainScope()
        composeRule.runOnIdle { scope.launch { textState.answerWrites.track { answer.await() } } }
        composeRule.runOnIdle { assertEquals(false, owns) }
        answer.complete(Unit)
        scope.cancel()
    }

    /** Choosing a reply again, even the same one, ends the held Send's ownership, and the label sees it at once. */
    @Test
    fun aReplyChangeEndsTheHeldSendsOwnership() {
        showHeldSend()
        composeRule.runOnIdle { assertEquals(true, owns) }

        composeRule.runOnIdle { controller.replyingTo = null }
        composeRule.runOnIdle { assertEquals(false, owns) }
    }

    /** Captures the owner at Send through the production gate and reads it in composition, as the model notice does. */
    private fun showHeldSend() {
        val change = AgentModelChange(AgentRequestTarget("row", AGENT, isSession = true), "session", "model", "token")
        controller.retainedAgentRequestProgress().beginModelChange(change)
        var owner: (() -> Boolean)? = null
        composeRule.setContent {
            val chrome = rememberComposerAgentChrome(controller, null, textState, false, { { true } }) {}
            val check = requireNotNull(chrome.modelGate)("hello")
            if (owner == null) owner = requireNotNull(check.captureOwner())
            owns = owner?.invoke()
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val ACCOUNT = "alice"
        val VIEWER = "01".repeat(32)
        val GROUP = "b2".repeat(32)
        val AGENT = "aa".repeat(32)
    }
}
