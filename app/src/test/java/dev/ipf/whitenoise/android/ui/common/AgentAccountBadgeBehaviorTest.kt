package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.chats.shouldShowChatRowAgentBadge
import dev.ipf.whitenoise.android.ui.conversation.ConversationHeaderSubtitleRow
import dev.ipf.whitenoise.android.ui.conversation.ConversationHeaderTitleRow
import dev.ipf.whitenoise.android.ui.conversation.InvitePreviewPlaceholder
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemSenderHeader
import dev.ipf.whitenoise.android.ui.conversation.headerAgentAccount
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderNameHeader
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AgentAccountBadgeBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun chatRowAgentGateBadgesOnlyDirectChatsWithKnownAgents() {
        val knownAgents = KnownAgentAccounts.of(listOf(AGENT_ID), ownAccountIdHex = OWN_ID)

        assertTrue(shouldShowChatRowAgentBadge(isDm = true, avatarAccount = AGENT_ID, knownAgents = knownAgents))
        assertFalse(shouldShowChatRowAgentBadge(isDm = false, avatarAccount = AGENT_ID, knownAgents = knownAgents))
        assertFalse(shouldShowChatRowAgentBadge(isDm = true, avatarAccount = HUMAN_ID, knownAgents = knownAgents))
        assertFalse(shouldShowChatRowAgentBadge(isDm = true, avatarAccount = OWN_ID, knownAgents = knownAgents))
        assertFalse(shouldShowChatRowAgentBadge(isDm = true, avatarAccount = null, knownAgents = knownAgents))
    }

    @Test
    fun groupHeaderRosterIndicatorTracksAgentPresenceAndRtl() {
        val knownAgents = KnownAgentAccounts.of(listOf(AGENT_ID), ownAccountIdHex = OWN_ID)
        val humanMember = AppGroupMemberRecordFfi(memberIdHex = HUMAN_ID, account = null, local = false)
        val agentMember = AppGroupMemberRecordFfi(memberIdHex = AGENT_ID, account = null, local = false)
        val selfMember = AppGroupMemberRecordFfi(memberIdHex = OWN_ID, account = "acct-1", local = true)

        assertNull(headerAgentAccount(listOf(humanMember, selfMember), OWN_ID, MyAgents.None, knownAgents))
        assertEquals(
            AGENT_ID,
            headerAgentAccount(listOf(humanMember, agentMember, selfMember), OWN_ID, MyAgents.None, knownAgents),
        )

        val membersState = mutableStateOf(listOf(humanMember, agentMember, selfMember))
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalKnownAgentAccounts provides knownAgents,
            ) {
                WhiteNoiseTheme {
                    val agent = headerAgentAccount(membersState.value, OWN_ID, MyAgents.None, knownAgents)
                    ConversationHeaderSubtitleRow(
                        membersSubtitle = "3 members",
                        hasAgentMembers = agent != null,
                        agentAccount = agent,
                        showTimer = false,
                        labelStyle = MaterialTheme.typography.labelSmall,
                        labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        timerBadge = {},
                    )
                }
            }
        }
        composeRule
            .onAllNodesWithTag(AGENT_ACCOUNT_BADGE_TEST_TAG, useUnmergedTree = true)
            .assertCountEquals(1)

        composeRule.runOnIdle { membersState.value = listOf(humanMember, selfMember) }
        composeRule
            .onAllNodesWithTag(AGENT_ACCOUNT_BADGE_TEST_TAG, useUnmergedTree = true)
            .assertCountEquals(0)
    }

    @Test
    fun headerTitleAgentItemAndInvitePlaceholderGateOnKnownAgents() {
        val knownAgents = KnownAgentAccounts.of(listOf(AGENT_ID), ownAccountIdHex = OWN_ID)
        composeRule.setContent {
            CompositionLocalProvider(LocalKnownAgentAccounts provides knownAgents) {
                WhiteNoiseTheme {
                    Column {
                        ConversationHeaderTitleRow(title = "Codex", dmPeerAccountIdHex = AGENT_ID)
                        ConversationHeaderTitleRow(title = "Ada", dmPeerAccountIdHex = HUMAN_ID)
                        ConversationHeaderTitleRow(title = "Team Group", dmPeerAccountIdHex = null)
                        AgentItemSenderHeader(agentName = "Codex", agentPubkeyHex = AGENT_ID)
                        AgentItemSenderHeader(agentName = "Ada", agentPubkeyHex = HUMAN_ID)
                        InvitePreviewPlaceholder(inviterName = "Codex", inviterAccountId = AGENT_ID)
                        InvitePreviewPlaceholder(inviterName = "Ada", inviterAccountId = HUMAN_ID)
                    }
                }
            }
        }
        // Exactly 3 badges: agent DM header, agent item header, and agent invite placeholder.
        composeRule
            .onAllNodesWithTag(AGENT_ACCOUNT_BADGE_TEST_TAG, useUnmergedTree = true)
            .assertCountEquals(3)
    }

    /** A marked agent carries its own badge, never both, in each place that shows the neutral one. */
    @Test
    fun aMarkedAgentReplacesTheNeutralBadgeEverywhere() {
        // Not a known agent: the user's own mark is enough.
        composeRule.setContent {
            CompositionLocalProvider(LocalMyAgents provides MyAgents(setOf(AGENT_ID))) {
                WhiteNoiseTheme {
                    Column {
                        ConversationHeaderTitleRow(title = "Codex", dmPeerAccountIdHex = AGENT_ID)
                        AgentItemSenderHeader(agentName = "Codex", agentPubkeyHex = AGENT_ID)
                        InvitePreviewPlaceholder(inviterName = "Codex", inviterAccountId = AGENT_ID)
                        PersonRow("Codex", null, avatarSeed = AGENT_ID, avatarUrl = null, agentAccount = AGENT_ID)
                        SenderHeader(AGENT_ID)
                        ConversationHeaderTitleRow(title = "Codex", dmPeerAccountIdHex = HUMAN_ID)
                    }
                }
            }
        }
        composeRule.onAllNodesWithTag(MY_AGENT_BADGE_TEST_TAG, useUnmergedTree = true).assertCountEquals(5)
        composeRule.onAllNodesWithTag(AGENT_ACCOUNT_BADGE_TEST_TAG, useUnmergedTree = true).assertCountEquals(0)
    }

    /** One marked member decides the header badge, and the user's own key never does. */
    @Test
    fun aGroupHeaderPrefersTheUsersOwnAgentAndIgnoresTheUser() {
        val known = KnownAgentAccounts.of(listOf(AGENT_ID, HUMAN_ID))
        val members =
            listOf(AGENT_ID, HUMAN_ID, OWN_ID).map { AppGroupMemberRecordFfi(it, account = null, local = it == OWN_ID) }

        assertEquals(HUMAN_ID, headerAgentAccount(members, OWN_ID, MyAgents(setOf(HUMAN_ID)), known))
        assertEquals(
            HUMAN_ID,
            headerAgentAccount(members, OWN_ID, MyAgents(setOf(HUMAN_ID)), KnownAgentAccounts.None),
        )
        assertEquals(AGENT_ID, headerAgentAccount(members, OWN_ID, MyAgents(setOf(OWN_ID)), known))
    }

    @Composable
    private fun SenderHeader(accountIdHex: String) =
        MessageSenderNameHeader(
            displayName = "Codex",
            senderAccountIdHex = accountIdHex,
            insideBubble = true,
            bubbleContentColor = MaterialTheme.colorScheme.onSurface,
            rowMerged = false,
            clickableEnabled = false,
            onClick = {},
            onLongClick = {},
        )

    private companion object {
        val AGENT_ID = "a".repeat(64)
        val HUMAN_ID = "b".repeat(64)
        val OWN_ID = "c".repeat(64)
    }
}
