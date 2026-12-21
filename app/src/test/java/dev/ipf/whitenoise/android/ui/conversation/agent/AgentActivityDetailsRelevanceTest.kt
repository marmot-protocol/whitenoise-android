package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.AGENT_ID
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Chat details offers Agent activity only in a chat with agents: a current member this device knows as an agent, or
 * agent rows seen during the visit. A chat with only people has no agent row, in groups and direct chats alike.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
class AgentActivityDetailsRelevanceTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val harness = AgentTranscriptHarness()
    private val tracked = mutableListOf<ConversationController>()

    /** Clears every controller the test made. */
    @After
    fun tearDown() {
        tracked.forEach { runCatching { it.onCleared() } }
        tracked.clear()
    }

    /** A group whose members are all people offers no entry until one of them is known as an agent. */
    @Test
    fun groupOffersAgentActivityOnlyWithAKnownAgentMember() {
        assertEntryFollowsKnownAgent(group = true, direct = false, snapshot = "group_details_agent_activity_row_light")
    }

    /** A direct chat with a person offers no entry until that person is known as an agent. */
    @Test
    fun directChatOffersAgentActivityOnlyWithAKnownAgentPeer() {
        assertEntryFollowsKnownAgent(group = false, direct = true, snapshot = "group_details_dm_people_only_light")
    }

    /** Agent rows in the loaded window offer the entry with no known agent, and it stays after the window moves. */
    @Test
    fun loadedAgentActivityOffersTheEntryAndKeepsItAfterTheWindowMoves() {
        val state = harness.appState("Claude")
        val controller = harness.controller(state, group = true).also { tracked += it }
        val entries = mutableListOf<Boolean>()
        composeRule.setContent {
            CompositionLocalProvider(LocalKnownAgentAccounts provides KnownAgentAccounts.None) {
                entries += rememberConversationAgentActivity(state, controller).detailsEntry {} != null
            }
        }
        composeRule.waitForIdle()
        assertFalse(entries.last())

        composeRule.runOnUiThread { controller.timeline = AgentRecordingFixtures.load("claude_approval_denied") }
        composeRule.waitForIdle()
        assertTrue(entries.last())

        composeRule.runOnUiThread { controller.timeline = emptyList() }
        composeRule.waitForIdle()
        assertTrue(entries.last())
    }

    /** The entry runs the caller's step before opening the sheet, as Chat details closes itself first. */
    @Test
    fun entryClosesDetailsThenOpensTheSheet() {
        val state = harness.appState("Claude")
        val controller = harness.controller(state, group = true).also { tracked += it }
        val open = mutableStateOf(false)
        val activity =
            ConversationAgentActivity(
                controller = controller,
                showShortcut = false,
                agents = mutableStateOf(emptyList()),
                rosterAgents = mutableStateOf(listOf(AGENT_ID)),
                open = open,
                logOpen = mutableStateOf(false),
                threadPath = mutableStateOf(emptyList()),
                requestProgress = AgentRequestProgress(),
            )
        var closed = 0
        val entry = activity.detailsEntry { closed++ }
        assertNotNull(entry)
        entry!!.invoke()
        assertEquals(1, closed)
        assertTrue(open.value)

        val peopleOnly =
            ConversationAgentActivity(
                controller = controller,
                showShortcut = false,
                agents = mutableStateOf(emptyList()),
                rosterAgents = mutableStateOf(emptyList()),
                open = mutableStateOf(false),
                logOpen = mutableStateOf(false),
                threadPath = mutableStateOf(emptyList()),
                requestProgress = AgentRequestProgress(),
            )
        assertFalse(peopleOnly.isRelevant)
        assertNull(peopleOnly.detailsEntry { closed++ })
    }

    /** Renders Chat details wired like the conversation and checks the row follows whether the peer is an agent. */
    private fun assertEntryFollowsKnownAgent(
        group: Boolean,
        direct: Boolean,
        snapshot: String,
    ) {
        val state = harness.appState("Claude")
        val controller = harness.controller(state, group = group, direct = direct).also { tracked += it }
        assertEquals(direct, controller.isDm)
        val known = mutableStateOf(KnownAgentAccounts.None)
        renderDetails(state, controller, known)
        composeRule.onNodeWithTag(AGENT_ACTIVITY_DETAILS_ROW_TAG).assertDoesNotExist()
        if (direct) composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot.png")

        composeRule.runOnIdle { known.value = KnownAgentAccounts.of(listOf(AGENT_ID)) }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(AGENT_ACTIVITY_DETAILS_ROW_TAG)
            .performScrollTo()
            .assert(hasText("Claude agent"))
        if (!direct) composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshot.png")
    }

    private fun renderDetails(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        known: State<KnownAgentAccounts>,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalKnownAgentAccounts provides known.value) {
                    val activity = rememberConversationAgentActivity(state, controller)
                    GroupDetailsScreen(
                        appState = state,
                        controller = controller,
                        onBack = {},
                        onLeft = {},
                        onOpenActivity = activity.detailsEntry {},
                        activityTitle = activity.entryLabel(),
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }
}
