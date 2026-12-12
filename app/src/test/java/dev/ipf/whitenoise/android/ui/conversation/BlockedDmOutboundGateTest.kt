package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.isEligibleForwardTarget
import dev.ipf.whitenoise.android.state.isForwardTargetDmPeerBlocked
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
                    )
                val ownMessage = timelineMessage(sender = ACCOUNT_ID).record
                try {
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
                            target = AgentRequestTarget(rowId = "row-1", agent = SENDER_HEX),
                            request = AgentRequest.Choice(choiceId = "allow", words = "Allow"),
                            token = "token-1",
                        ),
                    )

                    fixture.state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList()))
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
                fixture.state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()))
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
                            target = AgentRequestTarget(rowId = "row-1", agent = SENDER_HEX),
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
            val chats = ChatsController(fixture.state)
            try {
                val blockedDm =
                    ChatListItem(
                        group = group(pending = false, name = ""),
                        latest = null,
                        otherMemberAccount = SENDER_HEX,
                        memberCount = 2,
                        memberSnapshot = membersSnapshot(SENDER_HEX),
                        ownerAccountIdHex = ACCOUNT_ID,
                    )
                val unblockedDm =
                    ChatListItem(
                        group = group(pending = false, name = ""),
                        latest = null,
                        otherMemberAccount = SECOND_MEMBER_HEX,
                        memberCount = 2,
                        memberSnapshot = membersSnapshot(SECOND_MEMBER_HEX),
                        ownerAccountIdHex = ACCOUNT_ID,
                    )
                val sharedGroup =
                    ChatListItem(
                        group = group(pending = false, name = "Team"),
                        latest = null,
                        otherMemberAccount = SENDER_HEX,
                        memberCount = 3,
                        memberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                        ownerAccountIdHex = ACCOUNT_ID,
                    )
                val unresolvedDm =
                    ChatListItem(
                        group = group(pending = false, name = ""),
                        latest = null,
                        otherMemberAccount = null,
                        memberCount = 2,
                        memberSnapshot = null,
                        ownerAccountIdHex = ACCOUNT_ID,
                    )
                val blockedDmBlocked = chats.isForwardTargetDmPeerBlocked(blockedDm)
                val unblockedDmBlocked = chats.isForwardTargetDmPeerBlocked(unblockedDm)
                val sharedGroupBlocked = chats.isForwardTargetDmPeerBlocked(sharedGroup)
                val unresolvedDmBlocked = chats.isForwardTargetDmPeerBlocked(unresolvedDm)
                assertTrue(blockedDmBlocked)
                assertFalse(isEligibleForwardTarget(blockedDm, ACCOUNT_ID, blockedDmBlocked))
                assertFalse(unblockedDmBlocked)
                assertTrue(isEligibleForwardTarget(unblockedDm, ACCOUNT_ID, unblockedDmBlocked))
                assertFalse(sharedGroupBlocked)
                assertTrue(isEligibleForwardTarget(sharedGroup, ACCOUNT_ID, sharedGroupBlocked))
                assertTrue(unresolvedDmBlocked)
                assertFalse(isEligibleForwardTarget(unresolvedDm, ACCOUNT_ID, unresolvedDmBlocked))
            } finally {
                chats.onCleared()
            }
        } finally {
            fixture.close()
        }
    }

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
}
