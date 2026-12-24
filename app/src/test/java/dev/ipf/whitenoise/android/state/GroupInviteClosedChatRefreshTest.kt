package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An invite that outlives its chat still updates the roster Add to groups reads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupInviteClosedChatRefreshTest {
    /** The new member's group leaves Add to groups when the invite commits after the chat closed. */
    @Test
    fun aCommittedInviteRefreshesTheRosterAfterTheChatCloses() {
        val state = inviteWhileTheChatCloses(loseReply = false, commits = true, accepted = true)
        assertTrue(offeredGroups(state).isEmpty())
    }

    /** A lost reply is read back after the chat closed, so a landed commit is neither offered again nor a failure. */
    @Test
    fun aLostReplyIsReadBackAfterTheChatCloses() {
        val state = inviteWhileTheChatCloses(loseReply = true, commits = true, accepted = true)
        assertTrue(offeredGroups(state).isEmpty())
        assertNull("a landed commit is not a failure", state.toast)
    }

    /** A rejected invite keeps its failure and offers the group again, even though the chat closed. */
    @Test
    fun aRejectedInviteStillOffersTheGroupAfterTheChatCloses() {
        val state = inviteWhileTheChatCloses(loseReply = true, commits = false, accepted = false)
        assertEquals(listOf(GROUP_ID), offeredGroups(state))
        assertNull(state.transientNotice)
        assertEquals(AppText.Resource(R.string.toast_couldnt_add_members), state.toast?.title)
    }

    /** Closes the chat while its native invite is held, lets that invite finish and returns the settled app state. */
    private fun inviteWhileTheChatCloses(
        loseReply: Boolean,
        commits: Boolean,
        accepted: Boolean,
    ): WhiteNoiseAppState {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture =
            GroupInvitePlanTestFixture(
                loseReply = loseReply,
                selectedOverride = { members -> if (commits) members else emptyList() },
                beforeInvite = { _, _, _ ->
                    entered.complete(Unit)
                    release.await()
                },
            )
        fixture.publishRoster(listOf(SELF, OTHER), listOf(SELF))
        listChat(fixture.state)
        assertEquals(listOf(GROUP_ID), offeredGroups(fixture.state))
        runBlocking {
            try {
                withTimeout(5_000) {
                    assertTrue(fixture.controller.refreshManagementState())
                    val invite =
                        async(start = CoroutineStart.UNDISPATCHED) { fixture.controller.inviteMembers(listOf(PEER)) }
                    entered.await()
                    assertTrue("a pending invite hides the group", offeredGroups(fixture.state).isEmpty())
                    fixture.controller.onCleared()
                    assertFalse(invite.isCompleted)
                    release.complete(Unit)
                    assertEquals(accepted, invite.await())
                }
            } finally {
                release.complete(Unit)
                fixture.controller.onCleared()
            }
        }
        assertTrue("the invite settled", fixture.state.groupsInvitingProfile(PEER).isEmpty())
        return fixture.state
    }

    /** Lists the group in the chat list with a cached roster from before the invite. */
    private fun listChat(state: WhiteNoiseAppState) {
        val chats = ChatsController(state, GroupInvitePlanControllerTest.ACCOUNT) { _, _ -> emptyList() }
        state.attachChatsController(chats)
        chats.applyChatListRow(chatRow(GROUP_ID))
        chats.applyLocalGroupDetails(
            conversationTimelineTestGroup().copy(name = "Group", admins = listOf(SELF)),
            listOf(
                AppGroupMemberRecordFfi(SELF, GroupInvitePlanControllerTest.ACCOUNT, true),
                AppGroupMemberRecordFfi(OTHER, null, false),
            ),
        )
    }

    /** Ids of the groups Add to groups offers for the invited person. */
    private fun offeredGroups(state: WhiteNoiseAppState): List<String> {
        val offered = state.profileAddableGroupsState(PEER).groups
        return offered.map { it.group.groupIdHex }
    }

    private companion object {
        val GROUP_ID = ConversationTimelineTestIds.GROUP_ID
        val SELF = GroupInvitePlanControllerTest.SELF
        val PEER = GroupInvitePlanControllerTest.PEER
        val OTHER = GroupInvitePlanControllerTest.OTHER
    }
}
