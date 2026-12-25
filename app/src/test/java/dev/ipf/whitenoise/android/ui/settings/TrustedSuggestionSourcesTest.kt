package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Trusted people suggests direct chats that the loaded chat-list window does not hold. */
@RunWith(RobolectricTestRunner::class)
class TrustedSuggestionSourcesTest {
    @get:Rule val composeRule = createComposeRule()
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val controllers = mutableListOf<ChatsController>()
    private var listReads = 0
    private var failRead = false
    private var sawFailure = false
    private val rosterReads = mutableListOf<String>()

    /** The rows of the complete list; the loaded window holds only [LOADED]. */
    private var presented = listOf(directRow(LOADED), directRow(OLDER))

    /** The member lists local storage returns; reading any other chat's list fails. */
    private val rosters = mutableMapOf(LOADED to roster(PEER_A), OLDER to roster(PEER_B))
    private var latest = TrustedSuggestionSources(emptyList(), emptyList(), failed = false, retry = {})

    /** Stops controller scopes before the next test. */
    @After
    fun releaseFixtureOwners() {
        controllers.forEach { it.onCleared() }
        states.forEach {
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
        }
    }

    /** Both the loaded and the older direct chat suggest their other member. */
    @Test
    fun anOlderDirectChatIsSuggested() {
        val state = suggestionState()
        render(state)

        composeRule.waitUntil(WAIT_MS) { PEER_B in suggested(state) }
        assertEquals(setOf(PEER_A, PEER_B), suggested(state))
        assertFalse(latest.failed)
    }

    /** A failed chat read keeps the loaded suggestions, reports the gap, and recovers through retry. */
    @Test
    fun aFailedChatReadCanBeRetried() {
        failRead = true
        val state = suggestionState()
        render(state)

        composeRule.waitUntil(WAIT_MS) { latest.failed }
        assertEquals(setOf(PEER_A), suggested(state))

        failRead = false
        composeRule.runOnIdle { latest.retry() }
        composeRule.waitUntil(WAIT_MS) { PEER_B in suggested(state) }
        composeRule.waitForIdle()
        assertFalse(latest.failed)
    }

    /** A direct chat whose member list cannot be read is reported and recovers through retry. */
    @Test
    fun anUnreadableDirectChatCanBeRetried() {
        rosters.remove(OLDER)
        val state = suggestionState()
        render(state)

        composeRule.waitUntil(WAIT_MS) { latest.failed }
        assertEquals(setOf(PEER_A), suggested(state))

        rosters[OLDER] = roster(PEER_B)
        composeRule.runOnIdle { latest.retry() }
        composeRule.waitUntil(WAIT_MS) { PEER_B in suggested(state) }
        composeRule.waitForIdle()
        assertFalse(latest.failed)
    }

    /** A group suggests nobody, so its member list is not read and cannot be reported as missing. */
    @Test
    fun anUnreadableGroupIsNotAFailure() {
        presented = presented + presentedRow(GROUP).let { it.copy(row = it.row.copy(conversationKind = GROUP_KIND)) }
        val state = suggestionState()
        render(state)

        composeRule.waitUntil(WAIT_MS) { PEER_B in suggested(state) }
        composeRule.waitForIdle()
        assertFalse(GROUP in rosterReads)
        assertFalse(sawFailure)
    }

    /** An older direct chat with only this account left is read, suggests nobody and is not a failure. */
    @Test
    fun anOlderDirectChatWithOnlyThisAccountIsNotAFailure() {
        rosters[OLDER] = roster()
        val state = suggestionState()
        render(state)

        composeRule.waitUntil(WAIT_MS) { sawFailure || controllers.single().hasMemberSnapshot(OLDER) }
        composeRule.waitForIdle()
        assertFalse(sawFailure)
        assertEquals(setOf(PEER_A), suggested(state))
    }

    /** The same holds for a loaded direct chat whose member list was not read yet. */
    @Test
    fun aLoadedDirectChatWithOnlyThisAccountIsNotAFailure() {
        rosters[LOADED] = roster()
        val state = suggestionState(loadedMembersCached = false)
        render(state)

        composeRule.waitUntil(WAIT_MS) { sawFailure || controllers.single().hasMemberSnapshot(LOADED) }
        composeRule.waitForIdle()
        assertFalse(sawFailure)
        assertEquals(setOf(PEER_B), suggested(state))
    }

    /** Chats of a controller that still belongs to the previous account are not suggested. */
    @Test
    fun anotherAccountsChatsAreNotSuggested() {
        val state = suggestionState(activeAccountRef = OTHER_REF)
        render(state)

        composeRule.waitUntil(WAIT_MS) { listReads > 0 }
        composeRule.waitForIdle()
        assertTrue(latest.chats.isEmpty())
        assertTrue(suggested(state).isEmpty())
    }

    /** Keeps the newest sources for [state] in [latest]. */
    private fun render(state: WhiteNoiseAppState) =
        composeRule.setContent {
            latest = rememberTrustedSuggestionSources(state, state.activeAccountRef, state.runtimeGeneration)
            sawFailure = sawFailure || latest.failed
        }

    /** The people the screen would suggest from [latest]. */
    private fun suggested(state: WhiteNoiseAppState) =
        trustedSuggestionHexes(
            appState = state,
            followIds = latest.followIds,
            chats = latest.chats,
            selfHex = ACCOUNT_HEX,
            alreadyTrusted = emptySet(),
        ).toSet()

    /** One loaded direct chat with [PEER_A] and an older one with [PEER_B] that only the complete list holds. */
    private fun suggestionState(
        activeAccountRef: String = ACCOUNT_REF,
        loadedMembersCached: Boolean = true,
    ): WhiteNoiseAppState {
        val state =
            emptyAppState(
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(OTHER_REF, OTHER_HEX)),
                activeAccountRef = activeAccountRef,
            ).also(states::add)
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = activeAccountRef)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ ->
                    listReads++
                    if (failRead) error("read failed")
                    presented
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
                    rosterReads += groupIdHex
                    rosters.getValue(groupIdHex)
                },
            ).also(controllers::add)
        controller.applyChatListRow(directRow(LOADED).row)
        if (loadedMembersCached) controller.applyLocalGroupDetails(group(LOADED), roster(PEER_A))
        state.attachChatsController(controller)
        return state
    }

    /** A direct chat as the complete list presents it. */
    private fun directRow(groupIdHex: String): PresentedChatRowFfi =
        presentedRow(groupIdHex).let { it.copy(row = it.row.copy(conversationKind = ChatConversationKindFfi.DIRECT)) }

    /** The account itself and [peers]. */
    private fun roster(vararg peers: String): List<AppGroupMemberRecordFfi> {
        val self = member(ACCOUNT_HEX, local = true)
        return listOf(self) + peers.map { member(it, local = false) }
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val OTHER_REF = "bob"
        val OTHER_HEX = "b0".repeat(32)
        val LOADED = "c2".repeat(32)
        val OLDER = "c3".repeat(32)
        val GROUP = "c4".repeat(32)
        val GROUP_KIND = ChatConversationKindFfi.GROUP
    }
}
