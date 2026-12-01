package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_BOTTOM_BAR_TAG
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_PILL_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The needs-you row on the real conversation route sits above the composer, and the bottom chrome holds both. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AgentRunningBarLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val harness = AgentTranscriptHarness()
    private var controller: ConversationController? = null

    /** Releases the conversation after each test. */
    @After
    fun release() {
        controller?.onCleared()
    }

    /** On the real conversation route the Review row sits above the composer, inside the bottom chrome. */
    @Test
    fun needsYouRowSitsAboveTheComposer() {
        val appState = harness.appState("Codex")
        val conversation = harness.controller(appState, group = false).also { controller = it }
        val chat =
            ChatListItem(
                group = conversation.group,
                latest = null,
                otherMemberAccount = null,
                memberCount = 2,
                memberSnapshot = null,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationScreen(appState = appState, chat = chat, controller = conversation, onBack = {})
            }
        }
        composeRule.waitForIdle()
        // The recording stops at the approval, which still waits for the viewer.
        composeRule.runOnUiThread {
            conversation.timeline = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasTestTag(AGENT_NEEDS_YOU_TAG)).fetchSemanticsNodes().isNotEmpty()
        }

        val needsYou = composeRule.onNodeWithTag(AGENT_NEEDS_YOU_TAG).fetchSemanticsNode().boundsInRoot
        val composer = composeRule.onNodeWithTag(COMPOSER_PILL_SURFACE_TAG).fetchSemanticsNode().boundsInRoot
        val chrome = composeRule.onNodeWithTag(CONVERSATION_BOTTOM_BAR_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "the row ends at ${needsYou.bottom}, above the composer at ${composer.top}",
            needsYou.bottom <= composer.top,
        )
        assertTrue("the bottom chrome starts at the row, not the composer", chrome.top <= needsYou.top)
        assertTrue("the bottom chrome still holds the composer", chrome.bottom >= composer.bottom)
    }
}
