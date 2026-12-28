package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.deleteMessageResult
import dev.ipf.whitenoise.android.state.isEligibleForwardTarget
import dev.ipf.whitenoise.android.state.isForwardTargetDmPeerBlocked
import dev.ipf.whitenoise.android.state.restrictsLocalMessageActions
import dev.ipf.whitenoise.android.state.sendAgentRequest
import dev.ipf.whitenoise.android.state.textSendAccount
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.installBlockedSender
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.timelineMessage
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.MsgMediaBubble
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies blocked DMs and pending invites refuse outbound text, reaction, delete-for-everyone, agent-request,
 * forward-target, and open attachment-picker paths (#5131).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class BlockedDmOutboundGateTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val approval =
        AgentItem(
            rowId = "row-1",
            agentPubkeyHex = SENDER_HEX,
            version = 1,
            state = AgentItemState.Waiting,
            title = "Approval",
            text = "",
            itemId = "approval",
            session = "session",
            turn = "turn",
            body = AgentItemBody.Approval(emptyList(), answeredChoiceId = null),
        )

    /** Blocked DMs refuse send, delete-for-everyone, reactions, and agent requests until the peer is unblocked. */
    @Test
    fun blockedDmRefusesOutboundControllerMutationsUntilUnblocked() =
        runBlocking {
            val fixture = ZeroFetchGuardFixtures.newFixture()
            try {
                installBlockedSender(fixture.state, SENDER_HEX, revision = 1uL)
                val controller =
                    ConversationController(
                        appState = fixture.state,
                        initialGroup = group(pending = false, name = ""),
                        initialIsDm = true,
                        initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                        groupRosterReader = { _, groupId -> dmRoster(groupId, SENDER_HEX) },
                    )
                val ownMessage = timelineMessage(sender = ACCOUNT_ID).record
                try {
                    controller.retryMembers()
                    assertFalse(controller.canSendMessages)
                    assertNull(controller.textSendAccount("hello", "hello"))
                    assertFalse(controller.deleteCapabilityFor(ownMessage).canDeleteForEveryone)
                    assertTrue(controller.deleteCapabilityFor(ownMessage).canDeleteForMe)
                    assertTrue(controller.deleteMessageResult(ownMessage, presentFailure = false).isFailure)
                    var localReactionIntentCalled = false
                    controller.toggleReaction("👍", ownMessage, onLocalIntent = { localReactionIntentCalled = true })
                    assertFalse(localReactionIntentCalled)
                    assertNull(
                        controller.sendAgentRequest(
                            item = approval,
                            request = AgentRequest.Choice(choiceId = "allow", words = "Allow"),
                            token = "token-1",
                        ),
                    )

                    fixture.state.runtimeMirrors.blocks
                        .install(BlockListSnapshotFfi(2uL, emptyList()))
                    assertTrue(controller.canSendMessages)
                    assertNotNull(controller.textSendAccount("hello", "hello"))
                    assertTrue(controller.deleteCapabilityFor(ownMessage).canDeleteForEveryone)
                } finally {
                    controller.onCleared()
                }
            } finally {
                fixture.close()
            }
        }

    /** Pending invites refuse send, delete-for-everyone, reactions, and agent requests at the controller layer. */
    @Test
    fun pendingInviteRefusesOutboundControllerMutations() =
        runBlocking {
            val fixture = ZeroFetchGuardFixtures.newFixture()
            try {
                fixture.state.runtimeMirrors.blocks
                    .install(BlockListSnapshotFfi(1uL, emptyList()))
                val controller =
                    ConversationController(
                        appState = fixture.state,
                        initialGroup = group(pending = true, name = "Invite Group"),
                        initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                    )
                val ownMessage = timelineMessage(sender = ACCOUNT_ID).record
                try {
                    assertFalse(controller.canSendMessages)
                    assertNull(controller.textSendAccount("hello", "hello"))
                    assertFalse(controller.deleteCapabilityFor(ownMessage).canDeleteForEveryone)
                    assertTrue(controller.deleteMessageResult(ownMessage, presentFailure = false).isFailure)
                    var localReactionIntentCalled = false
                    controller.toggleReaction("👍", ownMessage, onLocalIntent = { localReactionIntentCalled = true })
                    assertFalse(localReactionIntentCalled)
                    assertNull(
                        controller.sendAgentRequest(
                            item = approval,
                            request = AgentRequest.Choice(choiceId = "allow", words = "Allow"),
                            token = "token-1",
                        ),
                    )
                } finally {
                    controller.onCleared()
                }
            } finally {
                fixture.close()
            }
        }

    /** Forward-target filtering excludes blocked DMs while preserving unblocked DMs and groups. */
    @Test
    fun forwardTargetFilteringExcludesBlockedDmsAndPendingInvites() {
        val fixture = ZeroFetchGuardFixtures.newFixture()
        try {
            installBlockedSender(fixture.state, SENDER_HEX, revision = 1uL)
            val chats = ChatsController(fixture.state, MediaDownloadIntegrationFixture.ACCOUNT) { _, _ -> emptyList() }
            try {
                val blockedDm = forwardTargetItem(peer = SENDER_HEX, members = membersSnapshot(SENDER_HEX))
                val unblockedDm =
                    forwardTargetItem(peer = SECOND_MEMBER_HEX, members = membersSnapshot(SECOND_MEMBER_HEX))
                val sharedGroup =
                    forwardTargetItem(
                        name = "Team",
                        peer = SENDER_HEX,
                        memberCount = 3,
                        members = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                    )
                val unresolvedDm = forwardTargetItem(peer = null, members = null)
                val stalePresentationDm =
                    forwardTargetItem(peer = null, members = null)
                        .copy(presentationOtherMemberAccount = SECOND_MEMBER_HEX)
                assertTrue(chats.isForwardTargetDmPeerBlocked(blockedDm))
                assertFalse(isEligibleForwardTarget(blockedDm, ACCOUNT_ID, dmPeerBlocked = true))
                assertFalse(chats.isForwardTargetDmPeerBlocked(unblockedDm))
                assertTrue(isEligibleForwardTarget(unblockedDm, ACCOUNT_ID, dmPeerBlocked = false))
                assertFalse(chats.isForwardTargetDmPeerBlocked(sharedGroup))
                assertTrue(isEligibleForwardTarget(sharedGroup, ACCOUNT_ID, dmPeerBlocked = false))
                assertTrue(chats.isForwardTargetDmPeerBlocked(unresolvedDm))
                assertFalse(isEligibleForwardTarget(unresolvedDm, ACCOUNT_ID, dmPeerBlocked = true))
                assertTrue(chats.isForwardTargetDmPeerBlocked(stalePresentationDm))
            } finally {
                chats.onCleared()
            }
        } finally {
            fixture.close()
        }
    }

    private fun dmRoster(
        groupIdHex: String,
        peerIdHex: String,
    ): GroupRosterFfi =
        GroupRosterFfi(
            groupIdHex = groupIdHex,
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = ACCOUNT_ID,
                        account = MediaDownloadIntegrationFixture.ACCOUNT,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-$ACCOUNT_ID",
                        displayName = null,
                    ),
                    GroupMemberDetailsFfi(
                        memberIdHex = peerIdHex,
                        account = null,
                        local = false,
                        isAdmin = false,
                        isSelf = false,
                        npub = "npub-$peerIdHex",
                        displayName = null,
                    ),
                ),
            epoch = 1uL,
            rosterRevision = 2uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 2u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    private fun forwardTargetItem(
        name: String = "",
        peer: String?,
        memberCount: Int = 2,
        members: dev.ipf.whitenoise.android.state.GroupMemberSnapshot?,
    ): ChatListItem =
        ChatListItem(
            group = group(pending = false, name = name),
            latest = null,
            otherMemberAccount = peer,
            memberCount = memberCount,
            memberSnapshot = members,
            ownerAccountIdHex = ACCOUNT_ID,
        )

    /** Leaving ComposerGate.COMPOSER dismisses every open attachment picker and clears share selections. */
    @Test
    fun leavingComposerGateDismissesOpenAttachmentPickers() {
        val gate = mutableStateOf(ComposerGate.COMPOSER)
        val states =
            ConversationAttachmentRouteStates().apply {
                pollCreateOpen.value = true
                stickerSheetOpen.value = true
                shareUserPickerOpen.value = true
                locationPickerOpen.value = true
                shareUserSelection += RecipientSearch.Candidate(SENDER_HEX, "Mallory", "npub1mallory")
            }
        composeRule.setContent {
            DismissAttachmentPickersWhenComposerBlocked(gate.value, states)
        }
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(states.pollCreateOpen.value)
        assertTrue(states.stickerSheetOpen.value)
        assertTrue(states.shareUserPickerOpen.value)
        assertTrue(states.locationPickerOpen.value)
        assertEquals(1, states.shareUserSelection.size)

        gate.value = ComposerGate.BLOCKED
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(states.pollCreateOpen.value)
        assertFalse(states.stickerSheetOpen.value)
        assertFalse(states.shareUserPickerOpen.value)
        assertFalse(states.locationPickerOpen.value)
        assertTrue(states.shareUserSelection.isEmpty())
    }

    /**
     * In a blocked DM, the message menu still offers Delete for me for retained history while keeping
     * Delete for everyone gated; unblocking restores both scopes (#5131).
     */
    @Test
    fun blockedDmMessageMenuKeepsDeleteForMeWhileGatingDeleteForEveryone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = ZeroFetchGuardFixtures.newFixture()
        try {
            installBlockedSender(fixture.state, SENDER_HEX, revision = 1uL)
            val controller =
                ConversationController(
                    appState = fixture.state,
                    initialGroup = group(pending = false, name = ""),
                    initialIsDm = true,
                    initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                    groupRosterReader = { _, groupId -> dmRoster(groupId, SENDER_HEX) },
                )
            val ownMessage = timelineMessage(sender = ACCOUNT_ID)
            val menuOpen = mutableStateOf(true)
            val readOnly = mutableStateOf(true)
            try {
                runBlocking { controller.retryMembers() }
                composeRule.setThemed {
                    MsgMediaBubble(
                        item = ownMessage,
                        controller = controller,
                        appState = fixture.state,
                        isActionMenuOpen = menuOpen.value,
                        onActionMenuOpenChange = { menuOpen.value = it },
                        readOnly = readOnly.value,
                        restrictLocalActions = controller.restrictsLocalMessageActions,
                    ).Content()
                }
                composeRule.waitForIdle()
                composeRule.onNodeWithText(context.getString(R.string.forward)).assertDoesNotExist()
                composeRule.onNodeWithText(context.getString(R.string.select)).assertDoesNotExist()
                clickMessageMenuDelete(context)
                composeRule.onNodeWithText(context.getString(R.string.delete_for_me)).assertIsDisplayed()
                composeRule.onNodeWithText(context.getString(R.string.delete_for_everyone)).assertDoesNotExist()
                composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
                composeRule.waitForIdle()

                val blocks = fixture.state.runtimeMirrors.blocks
                blocks.install(BlockListSnapshotFfi(2uL, emptyList()))
                readOnly.value = false
                menuOpen.value = true
                composeRule.waitForIdle()
                clickMessageMenuDelete(context)
                composeRule.onNodeWithText(context.getString(R.string.delete_for_me)).assertIsDisplayed()
                composeRule.onNodeWithText(context.getString(R.string.delete_for_everyone)).assertIsDisplayed()
            } finally {
                controller.onCleared()
            }
        } finally {
            fixture.close()
        }
    }

    private fun clickMessageMenuDelete(context: Context) {
        val more = context.getString(R.string.more_message_actions)
        if (composeRule.onAllNodesWithText(more).fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithText(more).performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText(context.getString(R.string.delete)).performClick()
        composeRule.waitForIdle()
    }
}
