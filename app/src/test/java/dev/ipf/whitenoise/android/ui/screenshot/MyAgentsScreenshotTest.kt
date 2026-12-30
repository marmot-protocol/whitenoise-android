package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.AgentDirectoryEntry
import dev.ipf.whitenoise.android.state.AgentStanding
import dev.ipf.whitenoise.android.state.AgentSummary
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalMyAgentMarks
import dev.ipf.whitenoise.android.ui.common.LocalMyAgents
import dev.ipf.whitenoise.android.ui.common.MY_AGENT_SWITCH_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.MyAgentMarks
import dev.ipf.whitenoise.android.ui.common.ProvideLookalikeRows
import dev.ipf.whitenoise.android.ui.settings.AgentDetailsContent
import dev.ipf.whitenoise.android.ui.settings.AgentIdentityRow
import dev.ipf.whitenoise.android.ui.settings.AgentListRow
import dev.ipf.whitenoise.android.ui.settings.AiAgentsContent
import dev.ipf.whitenoise.android.ui.settings.agentRows
import dev.ipf.whitenoise.android.ui.settings.agentSecondLine
import dev.ipf.whitenoise.android.ui.settings.agentStandingLabel
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.awaitTextDisplayed
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Test
import org.robolectric.annotation.Config

/** The user's agents: the list in AI agents, one agent's page and the question before an agent is marked. */
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class MyAgentsScreenshotTest : ShotsComposeV2Test() {
    @Test fun agentListLight() = captureList(ShotsLook.Light, "my_agents_list_light")

    @Test fun agentListAmoled() = captureList(ShotsLook.Amoled, "my_agents_list_amoled")

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h1280dp-mdpi")
    fun agentListLargeRtl() = captureList(ShotsLook.LargeRtl, "my_agents_list_large_font_rtl")

    @Test fun agentPageLight() = capturePage(ShotsLook.Light, "my_agents_page_light")

    @Test fun agentPageAmoled() = capturePage(ShotsLook.Amoled, "my_agents_page_amoled")

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h1280dp-mdpi")
    fun agentPageLargeRtl() = capturePage(ShotsLook.LargeRtl, "my_agents_page_large_font_rtl")

    /** An agent that is not marked and reports that it stopped. */
    @Test
    fun offlineAgentPage() {
        capturePage(ShotsLook.Amoled, "my_agents_page_offline_amoled", mine = false, offline = true)
    }

    @Test fun confirmLight() = captureConfirm(ShotsLook.Light, "my_agents_confirm_light")

    @Test fun confirmAmoled() = captureConfirm(ShotsLook.Amoled, "my_agents_confirm_amoled")

    @Test fun confirmLargeRtl() = captureConfirm(ShotsLook.LargeRtl, "my_agents_confirm_large_font_rtl")

    /** Captures the AI agents screen with marked, other and lookalike agents. */
    private fun captureList(
        look: ShotsLook,
        name: String,
    ) {
        val state = emptyAppState()
        listOf(MINE, COPY).forEach { agent ->
            state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(agent, null, "Claude", null))
        }
        state.myAgentsStore.setMine(checkNotNull(state.settingOwner()), MINE, mine = true)
        composeRule.setScaledContent(look) {
            Agents(state) {
                AiAgentsContent(
                    npub = NPUB,
                    onBack = {},
                    onCopy = { _, _ -> true },
                    onOpenDocs = { true },
                    agents = agentRows(ROWS.map { it.agent }) { _, index -> Row(ROWS[index], index) },
                )
            }
        }
        // The other Claude is compared with the marked one, off the main thread.
        composeRule.awaitTextDisplayed("Similar name")
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Captures the page of one agent. */
    private fun capturePage(
        look: ShotsLook,
        name: String,
        mine: Boolean = true,
        offline: Boolean = false,
    ) {
        composeRule.setScaledContent(look) { Page(mine, offline) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Captures the question that shows the key. Its own window ignores a density set around the page. */
    private fun captureConfirm(
        look: ShotsLook,
        name: String,
    ) {
        composeRule.setThemedContent(look) { Page(mine = false, offline = false) }
        composeRule.onNodeWithTag(MY_AGENT_SWITCH_TEST_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
    }

    /** The page with one chat for each kind of right. */
    @Composable
    private fun Page(
        mine: Boolean,
        offline: Boolean,
    ) {
        val marked = if (mine) MyAgents(setOf(MINE)) else MyAgents.None
        val chats = AgentStanding.entries.mapIndexed { index, _ -> chat("$index", STANDING_CHATS[index]) }
        Agents(state = null, marked) {
            AgentDetailsContent(
                agentIdHex = MINE,
                chats = chats,
                onBack = {},
                identity = {
                    AgentIdentityRow(MINE, "Claude", "npub1claude…7kq2", offline, pictureUrl = null, onClick = {})
                },
            ) { chat, index ->
                PersonRow(
                    title = STANDING_CHATS[index],
                    subtitle = null,
                    avatarSeed = chat.avatarColorSeed,
                    avatarUrl = null,
                    index = index,
                    count = chats.size,
                    onClick = {},
                    secondaryContent = agentSecondLine(agentStandingLabel(AgentStanding.entries[index])),
                )
            }
        }
    }

    @Composable
    private fun Agents(
        state: WhiteNoiseAppState?,
        mine: MyAgents = MyAgents(setOf(MINE, OFFLINE)),
        content: @Composable () -> Unit,
    ) = CompositionLocalProvider(
        LocalMyAgents provides mine,
        LocalMyAgentMarks provides Marks,
        LocalKnownAgentAccounts provides KnownAgentAccounts.of(listOf(MINE, OFFLINE, OTHER, COPY)),
        LocalFollowedPeople provides FollowedPeople.of(emptyList(), ACCOUNT_HEX, ACCOUNT_REF),
    ) {
        if (state == null) content() else ProvideLookalikeRows(state, content = content)
    }

    @Composable
    private fun Row(
        row: ListedAgent,
        index: Int,
    ) = AgentListRow(row.agent, row.name, row.summary, index, ROWS.size, pictureUrl = null, onClick = {})

    private class ListedAgent(
        val agent: AgentDirectoryEntry,
        val name: String,
        val summary: AgentSummary,
    )

    private object Marks : MyAgentMarks {
        override suspend fun publicKey(accountIdHex: String): String = NPUB

        override fun set(
            accountIdHex: String,
            mine: Boolean,
        ) = Unit
    }

    private companion object {
        const val NPUB = "npub1qpzry9x8gf2tvdw0s3jn54khce6mua7lqpzry9x8gf2tvdw0s3jn54khce"
        val MINE = "b1".repeat(32)
        val OFFLINE = "c3".repeat(32)
        val OTHER = "d4".repeat(32)
        val COPY = "e5".repeat(32)
        val STANDING_CHATS = listOf("Claude", "Release checks", "Night shift", "Workshop", "Old project")

        val ROWS =
            listOf(
                ListedAgent(entry(MINE, mine = true, chats = 3), "Claude", AgentSummary.CanAsk),
                ListedAgent(entry(OFFLINE, mine = true, chats = 1), "Hermes", AgentSummary.Offline),
                ListedAgent(entry(OTHER, mine = false, chats = 2), "Codex", AgentSummary.ViewOnly),
                ListedAgent(entry(COPY, mine = false, chats = 1), "Claude", AgentSummary.Unknown),
            )

        /** A listed agent with the given number of groups. A direct chat would already make it trusted. */
        fun entry(
            id: String,
            mine: Boolean,
            chats: Int,
        ) = AgentDirectoryEntry(id, mine, List(chats) { chat("$id-$it", "Chat $it").asGroup() })

        fun ChatListItem.asGroup(): ChatListItem {
            val group = projection?.copy(conversationKind = ChatConversationKindFfi.GROUP)
            return copy(projection = group)
        }

        fun chat(
            id: String,
            title: String,
        ) = ChatListItem(
            group = UiOtherFixtures.groupRecord(id, "nostr-$id"),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot =
                GroupMemberSnapshot(
                    listOf(
                        AppGroupMemberRecordFfi(ACCOUNT_HEX, null, true),
                        AppGroupMemberRecordFfi(MINE, null, false),
                    ),
                ),
            projection = UiOtherFixtures.chatListRow(id, title),
        )
    }
}
