package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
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
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** New chat and the people pickers suggest people from chats the loaded chat list does not hold (#6403). */
@RunWith(RobolectricTestRunner::class)
class RecipientSuggestionsAllChatsTest {
    @get:Rule val composeRule = createComposeRule()
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val controllers = mutableListOf<ChatsController>()
    private var listReads = 0
    private var suggestions = emptyList<RecipientSearch.Candidate>()

    /** Stops the controller and state scopes a test started. */
    @After
    fun releaseFixtureOwners() {
        controllers.forEach { it.onCleared() }
        states.forEach {
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
        }
    }

    /** Loaded chats answer at once, and an older chat adds its members when their local read finishes. */
    @Test
    fun anOlderChatAddsItsMembersWithoutHoldingBackTheLoadedOnes() {
        val olderRoster = CompletableDeferred<List<AppGroupMemberRecordFfi>>()
        collect(suggestionsState(olderRoster = olderRoster::await))
        assertEquals(listOf(PEER_A), suggestedPeople())

        olderRoster.complete(roster(PEER_B))
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        assertEquals(listOf(PEER_A, PEER_B), suggestedPeople())
        assertEquals(1, listReads)
    }

    /**
     * An older direct chat suggests its peer without naming the chat. Picking such a person asks MDK for the
     * existing chat, whereas a named chat that is not loaded could not be opened.
     */
    @Test
    fun anOlderDirectChatSuggestsItsPeerWithoutNamingTheChat() {
        collect(suggestionsState(olderName = ""))
        composeRule.waitUntil(WAIT_MS) { suggestedPeople().size == 2 }

        val peer = suggestions.single { it.accountIdHex == PEER_B }
        assertEquals(RecipientSearch.Source.InDm, peer.source)
        assertNull(peer.existingDmGroupIdHex)
    }

    /** Archived chats suggest nobody, whether or not the chat list has loaded them. */
    @Test
    fun anArchivedOlderChatSuggestsNobody() {
        collect(suggestionsState(olderArchived = true))
        composeRule.waitUntil(WAIT_MS) { listReads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** A failed read leaves the loaded chats' people in place. */
    @Test
    fun aFailedReadKeepsTheLoadedPeople() {
        collect(suggestionsState(presented = { error("read failed") }))
        composeRule.waitUntil(WAIT_MS) { listReads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** While the chat list still belongs to the previous account, its older chats suggest nobody. */
    @Test
    fun anotherAccountsOlderChatsSuggestNobody() {
        collect(suggestionsState(activeAccountRef = OTHER_REF))
        composeRule.waitUntil(WAIT_MS) { listReads == 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(PEER_A), suggestedPeople())
    }

    /** Renders the suggestions as every people picker does. */
    private fun collect(state: WhiteNoiseAppState) {
        composeRule.setContent { suggestions = rememberRecipientCandidates(state, ACCOUNT_HEX) }
        composeRule.waitForIdle()
    }

    private fun suggestedPeople() = suggestions.map { it.accountIdHex }

    /** One loaded group with [PEER_A] and one older chat with [PEER_B] that only the complete list holds. */
    private fun suggestionsState(
        activeAccountRef: String = ACCOUNT_REF,
        olderName: String = "Older group",
        olderArchived: Boolean = false,
        olderRoster: suspend () -> List<AppGroupMemberRecordFfi> = { roster(PEER_B) },
        presented: () -> List<PresentedChatRowFfi> = {
            listOf(presentedRow(LOADED), olderRow(olderName, olderArchived))
        },
    ): WhiteNoiseAppState {
        val state =
            emptyAppState(
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(OTHER_REF, OTHER_HEX)),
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
        val older = group(OLDER).copy(name = olderName, archived = olderArchived)
        val controller =
            ChatsController(
                state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        ACCOUNT_REF,
                        ACCOUNT_HEX,
                        emptyList(),
                        listOf(older),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { _, _ -> olderRoster() },
            ).also(controllers::add)
        controller.applyChatListRow(chatRow(LOADED))
        controller.applyLocalGroupDetails(group(LOADED), roster(PEER_A))
        state.attachChatsController(controller)
        // The list publishes after a delay on the main looper, which nothing advances here.
        controller.recompute(scheduleBackgroundEnrichment = false)
        assertEquals(listOf(LOADED), state.chatListItems.map { it.group.groupIdHex })
        return state
    }

    private fun olderRow(
        name: String,
        archived: Boolean,
    ): PresentedChatRowFfi {
        val presented = presentedRow(OLDER)
        val kind = if (name.isEmpty()) ChatConversationKindFfi.DIRECT else ChatConversationKindFfi.GROUP
        return presented.copy(
            row = presented.row.copy(groupName = name, conversationKind = kind, archived = archived),
        )
    }

    /** The account itself and [peer]. */
    private fun roster(peer: String) = listOf(member(ACCOUNT_HEX, local = true), member(peer, local = false))

    private companion object {
        const val WAIT_MS = 5_000L
        const val OTHER_REF = "bob"
        val OTHER_HEX = "b0".repeat(32)
        val LOADED = "c2".repeat(32)
        val OLDER = "c3".repeat(32)
    }
}
