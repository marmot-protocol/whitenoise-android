package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.ui.chats.CHAT_ROW_AVATAR_SIZE
import dev.ipf.whitenoise.android.ui.chats.ChatRowLayout
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.AGENT_ACCOUNT_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.AgentIdentityBadge
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalMyAgentMarks
import dev.ipf.whitenoise.android.ui.common.LocalMyAgents
import dev.ipf.whitenoise.android.ui.common.MY_AGENT_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.MyAgentMarks
import dev.ipf.whitenoise.android.ui.conversation.InvitationActions
import dev.ipf.whitenoise.android.ui.conversation.InviteKeyCheck
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderNameHeader
import dev.ipf.whitenoise.android.ui.profile.PersonProfileContent
import dev.ipf.whitenoise.android.ui.profile.PersonProfilePresentation
import dev.ipf.whitenoise.android.ui.profile.ProfileFollowRowState
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Dedicated AI agent account badge across chat rows, message sender headers, group member rosters,
 * invite banners, and profiles in Light, Dark, AMOLED, and RTL 200% font scale.
 */
@Config(qualifiers = "en-w360dp-h1000dp-mdpi")
class AgentAccountBadgeScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule()

    @Test fun agentAccountBadgesLight() {
        renderSurfaces(ShotsLook.Light)
        capture("agent_account_badges_light.png")
    }

    @Test fun agentAccountBadgesDark() {
        renderSurfaces(ShotsLook.Dark)
        capture("agent_account_badges_dark.png")
    }

    @Test fun agentAccountBadgesAmoled() {
        renderSurfaces(ShotsLook.Amoled)
        capture("agent_account_badges_amoled.png")
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
    fun agentAccountBadgesLargeFontRtl() {
        renderSurfaces(ShotsLook.LargeRtl)
        capture("agent_account_badges_large_font_rtl.png")
    }

    @Test
    @Config(qualifiers = "en-w360dp-h780dp-mdpi")
    fun agentProfileLight() {
        renderProfile(ShotsLook.Light)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/agent_account_badge_profile_light.png")
    }

    @Test
    @Config(qualifiers = "en-w360dp-h780dp-mdpi")
    fun agentProfileAmoled() {
        renderProfile(ShotsLook.Amoled)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/agent_account_badge_profile_amoled.png")
    }

    /** The user's own agent beside another one, in every place that shows the neutral badge. */
    @Test fun myAgentBadgesLight() {
        renderSurfaces(ShotsLook.Light, mine = MyAgents(setOf(AGENT_ID)))
        capture("my_agent_badges_light.png")
    }

    @Test fun myAgentBadgesAmoled() {
        renderSurfaces(ShotsLook.Amoled, mine = MyAgents(setOf(AGENT_ID)))
        capture("my_agent_badges_amoled.png")
    }

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
    fun myAgentBadgesLargeFontRtl() {
        renderSurfaces(ShotsLook.LargeRtl, mine = MyAgents(setOf(AGENT_ID)))
        capture("my_agent_badges_large_font_rtl.png")
    }

    @Test
    @Config(qualifiers = "en-w360dp-h900dp-mdpi")
    fun myAgentProfileAmoled() {
        renderProfile(ShotsLook.Amoled, mine = MyAgents(setOf(AGENT_ID)), marks = NoMarks)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/my_agent_profile_amoled.png")
    }

    private fun renderSurfaces(
        look: ShotsLook,
        mine: MyAgents = MyAgents.None,
    ) {
        val knownAgents = KnownAgentAccounts.of(listOf(AGENT_ID, SECOND_AGENT_ID, OWN_ID), ownAccountIdHex = OWN_ID)
        composeRule.setScaledContent(look) {
            CompositionLocalProvider(LocalKnownAgentAccounts provides knownAgents, LocalMyAgents provides mine) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.width(360.dp).testTag(ROOT_TAG)) { AgentBadgeSurfacesFixture() }
                }
            }
        }
        // Pill + compact (2), DM chat (1), msg header (1), 2 agent members (2), invite banner (1) = 7.
        // All but the second member are the same agent.
        assertBadges(neutral = if (mine == MyAgents.None) 7 else 1, own = if (mine == MyAgents.None) 0 else 6)
    }

    /** Captures a marked agent's profile. */
    private fun renderProfile(
        look: ShotsLook,
        mine: MyAgents = MyAgents.None,
        marks: MyAgentMarks? = null,
    ) {
        val knownAgents = KnownAgentAccounts.of(listOf(AGENT_ID))
        composeRule.setThemedContent(look) {
            CompositionLocalProvider(
                LocalKnownAgentAccounts provides knownAgents,
                LocalMyAgents provides mine,
                LocalMyAgentMarks provides marks,
            ) {
                PersonProfileContent(
                    person =
                        PersonProfilePresentation(
                            title = "Codex",
                            publishedName = "Codex",
                            seed = AGENT_ID,
                            pictureUrl = null,
                            bannerUrl = null,
                            avatarClickable = false,
                            about = "Automated coding assistant for Marmot workspaces.",
                            publicKey = "npub1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaasyujmmd",
                            nip05 = "codex@example.com",
                            nip05Verified = true,
                            lightningAddress = null,
                            hasTarget = true,
                            self = false,
                        ),
                    scroll = rememberScrollState(),
                    follow = ProfileFollowRowState(showsUnfollow = true, inProgress = false, enabled = true),
                    busy = false,
                    fromGroup = false,
                    canPromote = false,
                    showSharedGroups = false,
                    copied = false,
                    onBack = {},
                    onMessage = {},
                    onFollow = {},
                    onPrivateDetails = {},
                    onStartGroup = {},
                    onGroupEntry = {},
                    onPromote = {},
                    onCopy = {},
                    onAvatar = {},
                    onBanner = {},
                    onCopyLightning = {},
                )
            }
        }
        assertBadges(neutral = if (mine == MyAgents.None) 1 else 0, own = if (mine == MyAgents.None) 0 else 1)
    }

    /** Each badge has its own tag and its own words for a screen reader. */
    private fun assertBadges(
        neutral: Int,
        own: Int,
    ) {
        composeRule.onAllNodesWithTag(AGENT_ACCOUNT_BADGE_TEST_TAG, useUnmergedTree = true).assertCountEquals(neutral)
        composeRule.onAllNodesWithContentDescription("AI agent", useUnmergedTree = true).assertCountEquals(neutral)
        composeRule.onAllNodesWithTag(MY_AGENT_BADGE_TEST_TAG, useUnmergedTree = true).assertCountEquals(own)
        composeRule.onAllNodesWithContentDescription("Your AI agent", useUnmergedTree = true).assertCountEquals(own)
    }

    private object NoMarks : MyAgentMarks {
        override suspend fun publicKey(accountIdHex: String): String? = null

        override fun set(
            accountIdHex: String,
            mine: Boolean,
        ) = Unit
    }

    private fun capture(fileName: String) {
        composeRule
            .onNodeWithTag(ROOT_TAG)
            .captureRoboImage("src/test/snapshots/$fileName")
    }

    @Composable
    @Suppress("FunctionNaming", "LongMethod")
    private fun AgentBadgeSurfacesFixture() {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AgentIdentityBadge(AGENT_ID)
            AgentIdentityBadge(AGENT_ID, compact = true)
        }
        HorizontalDivider()
        ChatRowLayout(
            title = "Codex Assistant",
            timestampAt = FIXED_TIMESTAMP_SECS,
            rowHasUnread = false,
            selectionMode = false,
            selected = false,
            titleMetadata = { AgentIdentityBadge(AGENT_ID, compact = true) },
            leadingContent = { Avatar(title = "Codex Assistant", seed = AGENT_ID, size = CHAT_ROW_AVATAR_SIZE) },
            supportingContent = { Text("Finished running the preflight checks.", maxLines = 1) },
            supportingMetadata = null,
            modifier = Modifier.fillMaxWidth(),
        )
        ChatRowLayout(
            title = "Ada Lovelace",
            timestampAt = FIXED_TIMESTAMP_SECS,
            rowHasUnread = false,
            selectionMode = false,
            selected = false,
            leadingContent = { Avatar(title = "Ada Lovelace", seed = HUMAN_ID, size = CHAT_ROW_AVATAR_SIZE) },
            supportingContent = { Text("See you at the workshop tomorrow.", maxLines = 1) },
            supportingMetadata = null,
            modifier = Modifier.fillMaxWidth(),
        )
        HorizontalDivider()
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SenderHeaderCard("Codex Assistant", AGENT_ID, "Tests passed on the latest revision.")
            SenderHeaderCard("Ada Lovelace", HUMAN_ID, "Looks good, thanks!")
        }
        HorizontalDivider()
        Column(Modifier.padding(vertical = 8.dp)) {
            PersonRow(
                title = "Codex Assistant",
                subtitle = "Member",
                avatarSeed = AGENT_ID,
                avatarUrl = null,
                agentAccount = AGENT_ID,
                index = 0,
                count = 3,
            )
            PersonRow(
                title = "Codex Reviewer",
                subtitle = "Member",
                avatarSeed = SECOND_AGENT_ID,
                avatarUrl = null,
                agentAccount = SECOND_AGENT_ID,
                index = 1,
                count = 3,
            )
            PersonRow(
                title = "Ada Lovelace",
                subtitle = "Admin",
                avatarSeed = HUMAN_ID,
                avatarUrl = null,
                agentAccount = HUMAN_ID,
                index = 2,
                count = 3,
            )
        }
        HorizontalDivider()
        InvitationActions(
            inviterName = "Codex Assistant",
            inviterAccountId = AGENT_ID,
            mutationInFlight = false,
            onAccept = {},
            onDecline = {},
            keyCheck = InviteKeyCheck.CLEAR,
            retryKeys = {},
        )
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun SenderHeaderCard(
        displayName: String,
        senderId: String,
        body: String,
    ) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MessageSenderNameHeader(
                    displayName = displayName,
                    senderAccountIdHex = senderId,
                    insideBubble = true,
                    bubbleContentColor = MaterialTheme.colorScheme.onSurface,
                    rowMerged = false,
                    clickableEnabled = false,
                    onClick = {},
                    onLongClick = {},
                )
                Text(body)
            }
        }
    }

    private companion object {
        const val ROOT_TAG = "agent-account-badges"
        const val FIXED_TIMESTAMP_SECS = 1_760_000_000uL
        val AGENT_ID = "a".repeat(64)
        val SECOND_AGENT_ID = "d".repeat(64)
        val HUMAN_ID = "b".repeat(64)
        val OWN_ID = "c".repeat(64)
    }
}
