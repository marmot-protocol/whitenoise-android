package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.ProfileAccountWideGroups
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** An invitation counts shared groups over all of the account's chats, not only the loaded chat-list window. */
@RunWith(RobolectricTestRunner::class)
class InviteAccountChatsTest {
    @get:Rule val composeRule = createComposeRule()
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val controllers = mutableListOf<ChatsController>()
    private val invitations = mutableListOf<ConversationController>()
    private val olderRoster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
    private var listReads = 0

    /** Reads the loaded chat's member list; null while that list is already cached. */
    private var loadedRoster: (suspend () -> List<AppGroupMemberRecordFfi>)? = null

    /** Stops controller scopes and pending roster reads before the next test. */
    @After
    fun releaseFixtureOwners() {
        invitations.forEach { it.onCleared() }
        controllers.forEach { it.onCleared() }
        olderRoster.cancel()
        states.forEach {
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
        }
    }

    /** The count stays unknown until the older chat's member list is read, then includes that chat. */
    @Test
    fun anOlderSharedGroupIsCountedOnceItsMembersAreRead() {
        val state = inviteState(presented = { listOf(presentedRow(LOADED), presentedRow(OLDER)) })
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }

        composeRule.waitUntil(WAIT_MS) { latest.missingMemberGroupIds == setOf(OLDER) }
        assertNull(latest.sharedGroupCount)
        assertFalse(latest.settled)

        olderRoster.complete(roster(PEER_A, PEER_B))
        composeRule.waitUntil(WAIT_MS) { latest.settled }
        assertEquals(2, latest.sharedGroupCount)
        assertTrue(PEER_B in activeChatPeerHexes(latest.chats, ACCOUNT_HEX))
    }

    /** Nothing is read until an invitation needs it. */
    @Test
    fun noChatListReadHappensWhileDisabled() {
        val state = inviteState(presented = { listOf(presentedRow(LOADED), presentedRow(OLDER)) })
        olderRoster.complete(roster(PEER_B))
        val enabled = mutableStateOf(false)
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled.value) }

        composeRule.waitForIdle()
        assertEquals(0, listReads)
        assertEquals(InviteAccountChats(), latest)

        composeRule.runOnIdle { enabled.value = true }
        // Applies the change made outside composition; waitUntil alone only advances the clock.
        composeRule.waitForIdle()
        composeRule.waitUntil(WAIT_MS) { latest.settled }
        assertEquals(1, listReads)
        assertEquals(1, latest.sharedGroupCount)
    }

    /** A failed read leaves the count unknown; the loaded chats alone could be too few. */
    @Test
    fun aFailedChatListReadShowsNoCount() {
        val state = inviteState(presented = { error("read failed") })
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }

        composeRule.waitUntil(WAIT_MS) { listReads > 0 }
        composeRule.waitForIdle()
        assertNull(latest.sharedGroupCount)
        assertFalse(latest.settled)
        assertEquals(listOf(LOADED), latest.chats.map { it.group.groupIdHex })
    }

    /** One member list that cannot be read does not hide the groups that are known to be shared. */
    @Test
    fun anUnreadableMemberListDoesNotHideKnownSharedGroups() {
        val state = inviteState(presented = { listOf(presentedRow(LOADED), presentedRow(OLDER)) })
        olderRoster.completeExceptionally(IllegalStateException("roster failed"))
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }

        composeRule.waitUntil(WAIT_MS) { latest.settled }
        assertEquals(1, latest.sharedGroupCount)
        assertEquals(setOf(OLDER), latest.missingMemberGroupIds)
    }

    /** Reading a loaded chat's failed member list again keeps the counted groups until the new result is in. */
    @Test
    fun readingAFailedLoadedMemberListAgainKeepsTheCount() {
        loadedRoster = { error("roster failed") }
        olderRoster.complete(roster(PEER_A, PEER_B))
        val state = inviteState(presented = { listOf(presentedRow(LOADED), presentedRow(OLDER)) })
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }
        composeRule.waitUntil(WAIT_MS) { latest.settled }
        assertEquals(1, latest.sharedGroupCount)

        val secondRead = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        loadedRoster = secondRead::await
        composeRule.runOnIdle { controllers.single().retryMemberSnapshots(setOf(LOADED)) }
        composeRule.waitForIdle()
        assertTrue(latest.settled)
        assertEquals(1, latest.sharedGroupCount)

        secondRead.complete(roster(PEER_A))
        composeRule.waitUntil(WAIT_MS) {
            ShadowLooper.idleMainLooper() // The controller publishes a loaded chat's member list on the main thread.
            // Delivers that change here, because Compose's own delivery stays stuck if an earlier test left one queued.
            Snapshot.sendApplyNotifications()
            latest.sharedGroupCount == 2
        }
    }

    /** A new chat in the loaded window starts a second read; the first result stays until that read ends. */
    @Test
    fun aChangedWindowKeepsTheCountUntilTheListIsReadAgain() {
        val release = CompletableDeferred<Unit>()
        val state = rereadingState(release)
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }
        composeRule.waitUntil(WAIT_MS) { latest.settled }
        changeWindow()

        assertTrue(latest.settled)
        assertEquals(2, latest.sharedGroupCount)
        assertTrue(PEER_B in activeChatPeerHexes(latest.chats, ACCOUNT_HEX))

        release.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { latest.sharedGroupCount == 3 }
    }

    /** When reading again fails, the first result is gone for good: it could still count a group just left. */
    @Test
    fun aFailedSecondReadDropsTheCount() {
        val fail = CompletableDeferred<Unit>()
        olderRoster.complete(roster(PEER_A, PEER_B))
        val state =
            inviteState(
                presented = {
                    if (listReads == 2) fail.await().also { error("read failed") }
                    if (listReads > 2) awaitCancellation()
                    listOf(presentedRow(LOADED), presentedRow(OLDER))
                },
            )
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }
        awaitApplied { latest.settled }
        changeWindow()
        assertEquals(2, latest.sharedGroupCount)

        fail.complete(Unit)
        awaitApplied { !latest.settled }
        assertNull(latest.sharedGroupCount)

        changeWindow(added = ADDED_LATER, readsBefore = 2)
        assertFalse(latest.settled)
        assertNull(latest.sharedGroupCount)
    }

    /** A kept result belongs to one inviter: another one starts without a count. */
    @Test
    fun aKeptResultIsNotShownForAnotherInviter() {
        val state = rereadingState(CompletableDeferred())
        val inviter = mutableStateOf(PEER_A)
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, inviter.value, enabled = true) }
        composeRule.waitUntil(WAIT_MS) { latest.settled }
        changeWindow()
        assertTrue(latest.settled)

        composeRule.runOnIdle { inviter.value = PEER_B }
        composeRule.waitForIdle()
        assertFalse(latest.settled)
        assertNull(latest.sharedGroupCount)
    }

    /** A kept result belongs to one account: after a switch none of its chats are left. */
    @Test
    fun aKeptResultIsNotShownForAnotherAccount() {
        val state = rereadingState(CompletableDeferred())
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }
        composeRule.waitUntil(WAIT_MS) { latest.settled }
        changeWindow()
        assertTrue(latest.settled)

        composeRule.runOnIdle { activateAccount(state, OTHER_REF) }
        composeRule.waitForIdle()
        assertEquals(InviteAccountChats(), latest)
    }

    /** Member lists of loaded and older chats are read without requesting anyone's profile. */
    @Test
    fun openingAnInvitationRequestsNoProfile() {
        loadedRoster = { roster(PEER_A) }
        olderRoster.complete(roster(PEER_B))
        val state = inviteState(loadedRow = unnamedRow(LOADED)) { listOf(unnamedRow(LOADED), unnamedRow(OLDER)) }
        val controller = controllers.single()
        // A stopped chat list records a profile request instead of sending it, so none can be missed here.
        controller.setChatListHostStarted(false)
        assertFalse(controller.pendingStoppedProfileRefresh)
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }

        composeRule.waitUntil(WAIT_MS) { latest.settled }
        assertTrue(latest.missingMemberGroupIds.isEmpty())
        assertFalse(controller.pendingStoppedProfileRefresh)
    }

    /** A loaded chat's empty first member list starts no later read that would request the member's profile. */
    @Test
    fun anIncompleteLoadedMemberListRequestsNoProfile() {
        var loadedReads = 0
        var complete = false
        loadedRoster = {
            loadedReads++
            if (complete) roster(PEER_A) else emptyList()
        }
        // The conversation covers the chat list, which would otherwise read this member list itself. There is no
        // older chat either: its member list arriving would read the loaded one again before a retry could.
        val chatList = CompletableDeferred<List<PresentedChatRowFfi>>()
        val state = inviteState(loadedRow = unnamedRow(LOADED), listVisible = false) { chatList.await() }
        val controller = controllers.single()
        controller.setChatListHostStarted(false)
        assertFalse(controller.pendingStoppedProfileRefresh)
        var latest = InviteAccountChats()
        composeRule.setContent { latest = rememberInviteAccountChats(state, PEER_A, enabled = true) }

        // The chat list arrives only once the card is waiting for it. If it were there at once, the card would read
        // the member list twice, and the result settles after the first read while the second may still be running.
        composeRule.waitForIdle()
        assertEquals(1, listReads)
        assertEquals(0, loadedReads)
        chatList.complete(listOf(unnamedRow(LOADED)))
        awaitApplied { latest.settled }
        // A later read would now succeed and request the member's profile.
        complete = true
        ShadowLooper.idleMainLooper(WAIT_MS, TimeUnit.MILLISECONDS)
        composeRule.waitForIdle()
        assertFalse(controller.pendingStoppedProfileRefresh)
        assertEquals(1, loadedReads)
        assertEquals(setOf(LOADED), latest.missingMemberGroupIds)
    }

    /** The invitation card's own state counts the older chat's group and its member. */
    @Test
    fun theInvitationCardCountsAnOlderChat() {
        olderRoster.complete(roster(PEER_A, PEER_B))
        val state = inviteState(presented = { listOf(presentedRow(LOADED), presentedRow(OLDER)) })
        val invitation =
            ConversationController(
                appState = state,
                initialGroup = group(INVITED).copy(pendingConfirmation = true, welcomerAccountIdHex = PEER_A),
                initialMemberSnapshot = GroupMemberSnapshot(roster(PEER_A, PEER_B)),
                accountRefOverride = ACCOUNT_REF,
            ).also(invitations::add)
        lateinit var latest: InviteTrustContext
        composeRule.setContent { latest = rememberInviteTrustContext(state, invitation) }

        awaitApplied { latest.sharedGroupCount != null }
        assertEquals(PEER_A, latest.inviterAccountIdHex)
        assertEquals(2, latest.sharedGroupCount)
        assertEquals(2, latest.knownMemberCount)
    }

    /** Chats of a controller that still belongs to the previous account are not used. */
    @Test
    fun anotherAccountsChatsAreNotUsed() {
        val state = inviteState(activeAccountRef = OTHER_REF, presented = { listOf(presentedRow(LOADED)) })
        assertEquals(InviteAccountChats(), state.inviteAccountChats(PEER_A, ProfileAccountWideGroups()))
    }

    /** Two shared groups; every chat list read after the first waits for [release] and then adds [ADDED]. */
    private fun rereadingState(release: CompletableDeferred<Unit>): WhiteNoiseAppState {
        olderRoster.complete(roster(PEER_A, PEER_B))
        return inviteState(
            presented = {
                if (listReads > 1) release.await()
                listOf(LOADED, OLDER, ADDED).take(if (listReads > 1) 3 else 2).map(::presentedRow)
            },
        )
    }

    /** Waits for [condition], first applying state written outside composition, which waitUntil alone does not do. */
    private fun awaitApplied(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications()
            condition()
        }

    /** Adds a chat to the loaded window and waits until the chat list is being read again. */
    private fun changeWindow(
        added: String = ADDED,
        readsBefore: Int = 1,
    ) {
        composeRule.runOnIdle { controllers.single().applyChatListRow(chatRow(added)) }
        composeRule.waitForIdle()
        composeRule.waitUntil(WAIT_MS) { listReads > readsBefore }
        composeRule.waitForIdle()
    }

    /** Activates [accountRef] without the surrounding runtime, whose setter is production-private. */
    private fun activateAccount(
        state: WhiteNoiseAppState,
        accountRef: String,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(state, accountRef)
    }

    /** A chat without a name, whose row would show the other member's profile. */
    private fun unnamedRow(groupIdHex: String): PresentedChatRowFfi {
        val named = presentedRow(groupIdHex)
        return named.copy(row = named.row.copy(groupName = "", title = ""))
    }

    /** One loaded shared group and, when presented, one older chat whose member list is read on request. */
    private fun inviteState(
        activeAccountRef: String = ACCOUNT_REF,
        loadedRow: PresentedChatRowFfi = presentedRow(LOADED),
        listVisible: Boolean = true,
        presented: suspend () -> List<PresentedChatRowFfi>,
    ): WhiteNoiseAppState {
        val state =
            emptyAppState(
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(OTHER_REF, PEER_B)),
                activeAccountRef = activeAccountRef,
            ).also(states::add)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ ->
                    listReads++
                    presented()
                },
            )
        val controller =
            ChatsController(
                state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        ACCOUNT_REF,
                        ACCOUNT_HEX,
                        emptyList(),
                        listOf(group(OLDER)),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { _, groupIdHex ->
                    loadedRoster?.takeIf { groupIdHex == LOADED }?.invoke() ?: olderRoster.await()
                },
            ).also(controllers::add)
        controller.setChatListVisible(listVisible)
        if (loadedRoster == null) {
            controller.applyChatListRow(chatRow(LOADED))
            controller.applyLocalGroupDetails(group(LOADED), roster(PEER_A))
        } else {
            controller.applyChatListRow(loadedRow.row)
        }
        state.attachChatsController(controller)
        return state
    }

    private fun roster(vararg peers: String): List<AppGroupMemberRecordFfi> {
        val self = member(ACCOUNT_HEX, local = true)
        return listOf(self) + peers.map { member(it, local = false) }
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val OTHER_REF = "bob"
        val LOADED = "c2".repeat(32)
        val OLDER = "c3".repeat(32)
        val ADDED = "c4".repeat(32)
        val ADDED_LATER = "c5".repeat(32)
        val INVITED = "c6".repeat(32)
    }
}
