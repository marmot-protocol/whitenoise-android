package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupRecords
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.ui.common.MY_AGENT_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.MY_AGENT_CONFIRM_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.MY_AGENT_KEY_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.MY_AGENT_SWITCH_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.peopleRelationshipsFor
import dev.ipf.whitenoise.android.ui.navigation.settingsChain
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real Settings screen over one synthetic chat with an agent. No runtime, relay or stored account takes part. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class MyAgentMarkDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var state: WhiteNoiseAppState
    private lateinit var chats: ChatsController
    private var stack by mutableStateOf(settingsChain(null))

    /** Lists one chat with the agent and gives the agent a name and a public key. */
    @Before
    fun listOneChatWithAnAgent() {
        rule.runOnUiThread {
            state =
                WhiteNoiseAppState(
                    context = rule.activity.applicationContext,
                    draftStore = DraftStore(NoOpDraftPersistence),
                    accountIdHexResolver = { null },
                    accounts = listOf(AccountSummaryFfi(ACCOUNT, OWN, true, false, false, true, false)),
                    activeAccountRef = ACCOUNT,
                    profileReader = { null },
                    profileDisplayNameReader = { null },
                    profileRefreshRequest = {},
                    schedulePushWakeRecovery = { false },
                    marmotRuntimeFactory = { error("Offline agents") },
                )
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(AGENT, null, AGENT_NAME, null))
            state.profiles.npubs.put(AGENT, AGENT_NPUB)
            state.knownAgentAccountsStore.remember(ACCOUNT, AGENT)
            chats =
                ChatsController(state, ACCOUNT) { _, _ ->
                    listOf(AppGroupMemberRecordFfi(OWN, ACCOUNT, true), AppGroupMemberRecordFfi(AGENT, null, false))
                }
            state.attachChatsController(chats)
            chats.applyChatListRow(
                GroupRecords.chatListRow(
                    groupIdHex = CHAT,
                    title = "Release checks",
                    groupName = "Release checks",
                    conversationCreatedAt = 1uL,
                    activitySortAt = 1uL,
                    updatedAt = 1uL,
                    conversationKind = ChatConversationKindFfi.GROUP,
                ),
            )
            chats.requestMemberSnapshots(listOf(CHAT))
        }
    }

    /** Forgets the agent and the mark, which the app keeps on the device. */
    @After
    fun forgetTheAgent() {
        rule.runOnUiThread {
            state.myAgentsStore.setMine(SettingOwner(ACCOUNT, OWN), AGENT, mine = false)
            state.knownAgentAccountsStore.clearAccount(ACCOUNT)
            state.attachChatsController(null)
            chats.onCleared()
        }
    }

    /**
     * From Settings to the agent and back, twice: marking needs the compared key and shows the badge in the list, and
     * unmarking takes one tap and shows the ordinary agent badge again.
     */
    @Test
    fun markingAndUnmarkingAnAgentChangesItsBadgeInTheList() {
        openAiAgents()
        rule.onNodeWithText(text(R.string.agent_list_title)).assertIsDisplayed()
        rule.onNodeWithTag(MY_AGENT_BADGE_TEST_TAG, useUnmergedTree = true).assertDoesNotExist()

        openAgent()
        rule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertIsOff().performClick()
        rule.waitUntil(WAIT_MILLIS) {
            rule.onAllNodes(hasTestTag(MY_AGENT_CONFIRM_TEST_TAG) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        rule
            .onNodeWithTag(MY_AGENT_KEY_TEST_TAG, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals(AGENT_NPUB)
        assertEquals(emptySet<String>(), state.myAgentsStore.marked(SettingOwner(ACCOUNT, OWN)))
        rule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).performClick()
        awaitMarks(setOf(AGENT))
        rule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertIsOn()
        backToTheList()
        rule.onNodeWithTag(MY_AGENT_BADGE_TEST_TAG, useUnmergedTree = true).assertIsDisplayed()

        openAgent()
        rule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertIsOn().performClick()
        awaitMarks(emptySet())
        rule.onNodeWithTag(MY_AGENT_CONFIRM_TEST_TAG).assertDoesNotExist()
        rule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).assertIsOff()
        backToTheList()
        rule.onNodeWithTag(MY_AGENT_BADGE_TEST_TAG, useUnmergedTree = true).assertDoesNotExist()
        val badge = hasContentDescription(text(R.string.agent_account_badge_description))
        rule.onNode(badge and hasAnyAncestor(hasTestTag(AGENT_ROW)), useUnmergedTree = true).assertIsDisplayed()
    }

    /** Shows Settings and opens AI agents from its home list. */
    private fun openAiAgents() {
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(*peopleRelationshipsFor(state)) {
                    SettingsScreen(
                        appState = state,
                        onBackToChats = {},
                        onOpenDiagnostics = {},
                        onOpenSupportChat = {},
                        stack = stack,
                        onStackChange = { stack = it },
                        homeViewport = SettingsHomeViewport.Top,
                        onHomeViewportChange = {},
                    )
                }
            }
        }
        rule.onNodeWithTag("settings.list").performScrollToNode(hasText(text(R.string.ai_agents)))
        rule.onNodeWithText(text(R.string.ai_agents)).performScrollTo().performClick()
        awaitTag(AGENT_ROW)
    }

    /** Opens the agent's page from the list. */
    private fun openAgent() {
        rule.onNodeWithTag(AGENT_ROW).assertIsDisplayed().performClick()
        awaitTag(MY_AGENT_SWITCH_TEST_TAG)
    }

    /** Leaves the agent's page with the arrow in its bar. */
    private fun backToTheList() {
        rule.onNodeWithContentDescription(text(R.string.back)).performClick()
        awaitTag(AGENT_ROW)
        rule.onNodeWithTag(AGENT_ROW).assertIsDisplayed()
    }

    /** Marks are written off the main thread, so the stored ones follow the tap. */
    private fun awaitMarks(expected: Set<String>) {
        rule.waitUntil(WAIT_MILLIS) { state.myAgentsStore.marked(SettingOwner(ACCOUNT, OWN)) == expected }
        rule.waitForIdle()
    }

    /** Agents are worked out off the main thread, so their rows arrive after the screen does. */
    private fun awaitTag(tag: String) {
        rule.waitUntil(WAIT_MILLIS) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().size == 1 }
    }

    private fun text(
        @StringRes id: Int,
    ) = rule.activity.getString(id)

    private companion object {
        const val WAIT_MILLIS = 10_000L
        const val ACCOUNT = "my-agent-device-test"
        const val AGENT_NAME = "Claude"
        const val AGENT_NPUB = "npub1qpzry9x8gf2tvdw0s3jn54khce6mua7lqpzry9x8gf2tvdw0s3jn54khce"
        val OWN = "a0".repeat(32)
        val AGENT = "b1".repeat(32)
        val CHAT = "c1".repeat(32)
        val AGENT_ROW = "ai_agents.agent.$AGENT"
    }
}
