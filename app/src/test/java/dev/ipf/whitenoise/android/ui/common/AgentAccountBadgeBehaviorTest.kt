package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.ui.chats.shouldShowChatRowAgentBadge
import dev.ipf.whitenoise.android.ui.conversation.ConversationHeaderSubtitleRow
import dev.ipf.whitenoise.android.ui.conversation.ConversationHeaderTitleRow
import dev.ipf.whitenoise.android.ui.conversation.InvitePreviewPlaceholder
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemSenderHeader
import dev.ipf.whitenoise.android.ui.conversation.conversationHasKnownAgentMember
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertFalse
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

        assertFalse(conversationHasKnownAgentMember(true, listOf(agentMember, selfMember), OWN_ID, knownAgents))
        assertFalse(conversationHasKnownAgentMember(false, listOf(humanMember, selfMember), OWN_ID, knownAgents))
        assertTrue(
            conversationHasKnownAgentMember(false, listOf(humanMember, agentMember, selfMember), OWN_ID, knownAgents),
        )

        val membersState = mutableStateOf(listOf(humanMember, agentMember, selfMember))
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalKnownAgentAccounts provides knownAgents,
            ) {
                WhiteNoiseTheme {
                    val hasAgent =
                        conversationHasKnownAgentMember(
                            isDm = false,
                            members = membersState.value,
                            selfAccountIdHex = OWN_ID,
                            knownAgents = LocalKnownAgentAccounts.current,
                        )
                    ConversationHeaderSubtitleRow(
                        membersSubtitle = "3 members",
                        hasAgentMembers = hasAgent,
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

    private companion object {
        val AGENT_ID = "a".repeat(64)
        val HUMAN_ID = "b".repeat(64)
        val OWN_ID = "c".repeat(64)
    }
}
