package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.advanceBindEpoch
import dev.ipf.whitenoise.android.state.memberSnapshotRetryDelayMillis
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.state.resolveForwardTargetMembers
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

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

    /** Whether [OLDER]'s list holds only this account until the wait before a second read is over. */
    private var olderIsLate = false
    private var firstOlderReadAt: Long? = null

    /** Whether every read of [OLDER]'s list after the first one fails. */
    private var olderFailsAfterFirstRead = false

    /** Holds back the next read of each of these chats' lists until completed. */
    private val heldReads = mutableMapOf<String, CompletableDeferred<Unit>>()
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

        // The older chat's list is read on its own, and may arrive after the loaded one's.
        composeRule.waitUntil(WAIT_MS) {
            sawFailure || listOf(LOADED, OLDER).all { controllers.single().hasMemberSnapshot(it) }
        }
        composeRule.waitForIdle()
        assertFalse(sawFailure)
        assertEquals(setOf(PEER_B), suggested(state))
    }

    /** Another chat's member list arriving first does not cut the wait before the second read short. */
    @Test
    fun aLateMemberListIsStillReadAfterAnotherOneArrives() {
        olderIsLate = true
        presented = presented + directRow(SECOND_OLDER)
        rosters[SECOND_OLDER] = roster(PEER_C)
        val state = suggestionState()
        render(state)

        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications() // The reads write state outside composition.
            controllers.single().hasMemberSnapshot(OLDER)
        }
        composeRule.waitForIdle()
        assertEquals(setOf(PEER_A, PEER_B, PEER_C), suggested(state))
        assertFalse(sawFailure)
    }

    /** Joining a read that does not wait itself, such as the profile picker's, keeps the wait as well. */
    @Test
    fun joiningAnotherReadStillWaitsBeforeTheSecondRead() {
        olderIsLate = true
        val held = holdNextRead(OLDER)
        val state = suggestionState()
        readElsewhere(OLDER)
        render(state)
        composeRule.waitUntil(WAIT_MS) { listReads > 0 }
        awaitReadElsewhere { OLDER !in heldReads }
        composeRule.waitForIdle()
        // The screen has joined the outside read and started none of its own.
        assertEquals(1, rosterReads.count { it == OLDER })

        composeRule.runOnIdle { held.complete(Unit) }
        // The outside read resumes on the main looper, which only an idle wait drains.
        composeRule.waitForIdle()

        awaitOlderSuggestion(state)
    }

    /** A read that starts after another one found only this account waits before it reads again. */
    @Test
    fun aMemberListFoundIncompleteElsewhereIsReadAfterTheWait() {
        olderIsLate = true
        val state = suggestionState()
        readElsewhere(OLDER)
        awaitReadElsewhere { !controllers.single().memberFetches.isInFlight(OLDER) }
        assertEquals(1, rosterReads.count { it == OLDER })

        render(state)

        awaitOlderSuggestion(state)
    }

    /** Leaving the screen during the wait frees the member list, so that a later read is not blocked. */
    @Test
    fun leavingDuringTheWaitLeavesTheMemberListReadable() {
        olderIsLate = true
        val state = suggestionState()
        val shown = mutableStateOf(true)
        composeRule.setContent {
            if (shown.value) rememberTrustedSuggestionSources(state, state.activeAccountRef, state.runtimeGeneration)
        }
        awaitWaitForSecondRead()

        composeRule.runOnIdle { shown.value = false }
        composeRule.waitForIdle()
        assertFalse(controllers.single().hasMemberSnapshot(OLDER))
        assertFalse(controllers.single().memberFetches.isInFlight(OLDER))
    }

    /** Binding the account again keeps the loaded chats; it must not keep the member list blocked. */
    @Test
    fun bindingAgainDuringTheWaitLeavesTheMemberListReadable() {
        olderIsLate = true
        render(suggestionState())
        awaitWaitForSecondRead()

        composeRule.runOnIdle { controllers.single().advanceBindEpoch() }
        composeRule.waitUntil(WAIT_MS) { !controllers.single().memberFetches.isInFlight(OLDER) }
    }

    /** A retry the chat list scheduled, due during the wait, survives leaving the screen. */
    @Test
    fun aRetryDueDuringTheWaitSurvivesLeavingTheScreen() {
        rosters[LOADED] = roster()
        val state = suggestionState(loadedMembersCached = false)
        val fetches = controllers.single().memberFetches
        composeRule.runOnUiThread { controllers.single().requestMemberSnapshots(listOf(LOADED)) }
        composeRule.waitUntil(WAIT_MS) {
            fetches.isSelfOnlyDirectGraceElapsed(LOADED) && fetches.hasActiveRetry(LOADED)
        }
        val shown = mutableStateOf(true)
        composeRule.setContent {
            if (shown.value) rememberTrustedSuggestionSources(state, state.activeAccountRef, state.runtimeGeneration)
        }
        awaitWaitForSecondRead(LOADED)
        composeRule.mainClock.autoAdvance = false

        // The chat list's retry runs on the main looper, apart from the screen's test clock.
        composeRule.runOnUiThread {
            ShadowLooper.idleMainLooper(memberSnapshotRetryDelayMillis(0), TimeUnit.MILLISECONDS)
            shown.value = false
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertTrue(controllers.single().hasMemberSnapshot(LOADED) || fetches.isFetchPending(LOADED))
    }

    /** A retry pending since a failed read waits the delay again when it comes due during the screen's first read. */
    @Test
    fun aRetryDueDuringTheFirstReadKeepsTheDelay() {
        rosters.remove(LOADED)
        val state = suggestionState(loadedMembersCached = false)
        val fetches = controllers.single().memberFetches
        composeRule.runOnUiThread { controllers.single().requestMemberSnapshots(listOf(LOADED)) }
        composeRule.waitUntil(WAIT_MS) { fetches.hasActiveRetry(LOADED) }
        rosters[LOADED] = roster()
        val held = holdNextRead(LOADED)
        render(state)
        awaitHeldRead(LOADED)

        passChatListRetryDelay()
        composeRule.runOnUiThread { held.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) {
            fetches.isSelfOnlyDirectGraceElapsed(LOADED) || controllers.single().hasMemberSnapshot(LOADED)
        }
        composeRule.waitForIdle()

        // The failed read and the held one; the final read has not started.
        assertEquals(2, rosterReads.count { it == LOADED })
        rosters[LOADED] = roster(PEER_A)
        passChatListRetryDelay()
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications() // The reads write state outside composition.
            suggested(state) == setOf(PEER_A, PEER_B)
        }
        assertFalse(sawFailure)
    }

    /** The same retry waits the delay again when another read found only this account shortly before it is due. */
    @Test
    fun aRetryDueSoonAfterTheFirstReadKeepsTheDelay() {
        rosters.remove(LOADED)
        suggestionState(loadedMembersCached = false)
        val fetches = controllers.single().memberFetches
        composeRule.runOnUiThread { controllers.single().requestMemberSnapshots(listOf(LOADED)) }
        composeRule.waitUntil(WAIT_MS) { fetches.hasActiveRetry(LOADED) }
        rosters[LOADED] = roster()
        val untilDue = memberSnapshotRetryDelayMillis(0) / 2
        passChatListRetryDelay(untilDue)
        readElsewhere(LOADED)
        awaitReadElsewhere { fetches.isSelfOnlyDirectGraceElapsed(LOADED) }

        passChatListRetryDelay(untilDue)
        assertEquals(2, rosterReads.count { it == LOADED })
        passChatListRetryDelay()
        assertEquals(3, rosterReads.count { it == LOADED })
    }

    /** A second read that another chat's change made outdated runs again; the screen waiting for it reports nothing. */
    @Test
    fun aDiscardedSecondReadElsewhereIsNotAFailure() {
        olderIsLate = true
        val state = suggestionState()
        composeRule.setContent {
            repeat(2) {
                latest = rememberTrustedSuggestionSources(state, state.activeAccountRef, state.runtimeGeneration)
                sawFailure = sawFailure || latest.failed
            }
        }
        awaitWaitForSecondRead()
        val second = holdNextRead(OLDER)
        awaitHeldRead(OLDER)

        val repeated = discardRead(OLDER, second)
        assertFalse(sawFailure)

        composeRule.runOnUiThread { repeated.complete(Unit) }
        awaitOlderSuggestion(state)
        assertFalse(sawFailure)
    }

    /** The same holds when the discarded read is the chat list's own. */
    @Test
    fun aDiscardedChatListReadIsNotAFailure() {
        rosters[LOADED] = roster()
        val state = suggestionState(loadedMembersCached = false)
        // With both chats loaded, the screen asks for both lists at once, before the chat list reads one of them.
        controllers.single().applyChatListRow(directRow(OLDER).row)
        val fetches = controllers.single().memberFetches
        composeRule.runOnUiThread { controllers.single().requestMemberSnapshots(listOf(LOADED)) }
        composeRule.waitUntil(WAIT_MS) { fetches.hasActiveRetry(LOADED) }
        val older = holdNextRead(OLDER)
        render(state)
        awaitHeldRead(OLDER)
        val second = holdNextRead(LOADED)
        passChatListRetryDelay()
        awaitHeldRead(LOADED)
        // Only now does the screen find the chat list reading the chat it left for its second read.
        composeRule.runOnUiThread { older.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { controllers.single().hasMemberSnapshot(OLDER) }
        composeRule.waitForIdle()

        val repeated = discardRead(LOADED, second)
        assertFalse(sawFailure)

        composeRule.runOnUiThread { repeated.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { controllers.single().hasMemberSnapshot(LOADED) }
        composeRule.waitForIdle()
        assertFalse(sawFailure)
    }

    /** A repeat of a discarded read that fails is an answer, so the waiting screen does not read the list again. */
    @Test
    fun aFailedRepeatOfADiscardedReadIsNotReadAgain() {
        rosters[LOADED] = roster()
        val state = suggestionState(loadedMembersCached = false)
        controllers.single().applyChatListRow(directRow(OLDER).row)
        val fetches = controllers.single().memberFetches
        composeRule.runOnUiThread { controllers.single().requestMemberSnapshots(listOf(LOADED)) }
        composeRule.waitUntil(WAIT_MS) { fetches.hasActiveRetry(LOADED) }
        val older = holdNextRead(OLDER)
        render(state)
        awaitHeldRead(OLDER)
        val second = holdNextRead(LOADED)
        passChatListRetryDelay()
        awaitHeldRead(LOADED)
        composeRule.runOnUiThread { older.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { controllers.single().hasMemberSnapshot(OLDER) }
        composeRule.waitForIdle()
        val repeated = discardRead(LOADED, second)
        val readsWithRepeat = rosterReads.count { it == LOADED }

        rosters.remove(LOADED)
        composeRule.runOnUiThread { repeated.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { sawFailure }
        composeRule.waitForIdle()

        assertEquals(readsWithRepeat, rosterReads.count { it == LOADED })
    }

    /** A retry that starts while another chat is still loading keeps the error hidden until that retry settles. */
    @Test
    fun aRetryStartedWhileAnotherChatLoadsDelaysFailureUntilItSettles() {
        rosters.remove(LOADED)
        val state = suggestionState(loadedMembersCached = false)
        controllers.single().applyChatListRow(directRow(OLDER).row)
        val first = holdNextRead(LOADED)
        composeRule.runOnUiThread { controllers.single().requestMemberSnapshots(listOf(LOADED)) }
        awaitHeldRead(LOADED)

        val older = holdNextRead(OLDER)
        render(state)
        awaitHeldRead(OLDER)

        composeRule.runOnUiThread { first.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { controllers.single().memberFetches.hasActiveRetry(LOADED) }
        rosters[LOADED] = roster(PEER_A)
        val retry = holdNextRead(LOADED)
        passChatListRetryDelay()
        awaitHeldRead(LOADED)

        composeRule.runOnUiThread { older.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { controllers.single().hasMemberSnapshot(OLDER) }
        composeRule.waitForIdle()
        assertFalse(sawFailure)

        composeRule.runOnUiThread { retry.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { controllers.single().hasMemberSnapshot(LOADED) }
        composeRule.waitForIdle()
        assertFalse(sawFailure)
        assertEquals(setOf(PEER_A, PEER_B), suggested(state))
    }

    /** A screen that opens after the change, while the outdated first read still runs, waits for its repeat as well. */
    @Test
    fun aDiscardedFirstReadIsNotAFailureForAScreenOpenedLater() {
        val state = suggestionState(loadedMembersCached = false)
        val first = holdNextRead(LOADED)
        composeRule.runOnUiThread { controllers.single().requestMemberSnapshots(listOf(LOADED)) }
        awaitHeldRead(LOADED)
        composeRule.runOnUiThread { controllers.single().applyLocalGroupDetails(group(GROUP), roster(PEER_C)) }
        render(state)
        composeRule.waitUntil(WAIT_MS) { controllers.single().hasMemberSnapshot(OLDER) }
        composeRule.waitForIdle()
        // Only the read that the change made outdated is still running, and the screen waits for it.
        assertEquals(1, rosterReads.count { it == LOADED })

        val repeated = holdNextRead(LOADED)
        composeRule.runOnUiThread { first.complete(Unit) }
        awaitHeldRead(LOADED)
        composeRule.waitForIdle()
        assertFalse(sawFailure)

        composeRule.runOnUiThread { repeated.complete(Unit) }
        composeRule.waitUntil(WAIT_MS) { controllers.single().hasMemberSnapshot(LOADED) }
        composeRule.waitForIdle()
        assertFalse(sawFailure)
        assertEquals(setOf(PEER_A, PEER_B), suggested(state))
    }

    /** A screen that finds another one waiting leaves the second read to it, even when that read fails. */
    @Test
    fun aFailedSecondReadElsewhereIsNotRepeated() {
        olderIsLate = true
        olderFailsAfterFirstRead = true
        val state = suggestionState()
        composeRule.setContent {
            repeat(2) {
                val sources = rememberTrustedSuggestionSources(state, state.activeAccountRef, state.runtimeGeneration)
                sawFailure = sawFailure || sources.failed
            }
        }

        composeRule.waitUntil(WAIT_MS) { sawFailure }
        composeRule.mainClock.advanceTimeBy(WAIT_MS)
        composeRule.waitForIdle()

        assertEquals(2, rosterReads.count { it == OLDER })
    }

    /** A screen that was waiting for another one takes the second read over when that one is left. */
    @Test
    fun aSecondReadAbandonedElsewhereIsTakenOver() {
        olderIsLate = true
        val state = suggestionState()
        val firstShown = mutableStateOf(true)
        composeRule.setContent {
            if (firstShown.value) {
                rememberTrustedSuggestionSources(state, state.activeAccountRef, state.runtimeGeneration)
            }
            latest = rememberTrustedSuggestionSources(state, state.activeAccountRef, state.runtimeGeneration)
        }
        awaitWaitForSecondRead()

        composeRule.runOnIdle { firstShown.value = false }

        awaitOlderSuggestion(state)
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

    /** Starts a read of [groupIdHex]'s list outside the screen, as the profile picker does. */
    private fun readElsewhere(groupIdHex: String) =
        composeRule.runOnUiThread {
            MainScope().launch(start = CoroutineStart.UNDISPATCHED) {
                controllers.single().resolveForwardTargetMembers(listOf(directRow(groupIdHex)))
            }
        }

    /**
     * Waits for [condition] on a read that [readElsewhere] started. That read passes through a background thread
     * and then resumes on the main looper, which waitUntil alone does not drain.
     */
    private fun awaitReadElsewhere(condition: () -> Boolean) =
        composeRule.waitUntil(WAIT_MS) {
            passChatListRetryDelay(0)
            condition()
        }

    /** Holds back the next read of [groupIdHex]'s list until the result is completed. */
    private fun holdNextRead(groupIdHex: String) = CompletableDeferred<Unit>().also { heldReads[groupIdHex] = it }

    /** Waits until the read of [groupIdHex]'s list that [holdNextRead] holds back has started. */
    private fun awaitHeldRead(groupIdHex: String) = composeRule.waitUntil(WAIT_MS) { groupIdHex !in heldReads }

    /** Lets the chat list's first retry delay pass; it runs on the main looper, apart from the screen's test clock. */
    private fun passChatListRetryDelay(millis: Long = memberSnapshotRetryDelayMillis(0)) =
        composeRule.runOnUiThread { ShadowLooper.idleMainLooper(millis, TimeUnit.MILLISECONDS) }

    /** Ends the [held] read of [groupIdHex]'s list after another chat's list changed, and holds the repeated read. */
    private fun discardRead(
        groupIdHex: String,
        held: CompletableDeferred<Unit>,
    ): CompletableDeferred<Unit> {
        val repeated = holdNextRead(groupIdHex)
        composeRule.runOnUiThread {
            controllers.single().applyLocalGroupDetails(group(GROUP), roster(PEER_C))
            held.complete(Unit)
        }
        awaitHeldRead(groupIdHex)
        // Gives a screen that was waiting for the discarded read the time to give the chat up.
        composeRule.mainClock.advanceTimeBy(memberSnapshotRetryDelayMillis(0))
        composeRule.waitForIdle()
        return repeated
    }

    /** Waits for [OLDER]'s list and expects its member among the suggestions. */
    private fun awaitOlderSuggestion(state: WhiteNoiseAppState) {
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications() // The reads write state outside composition.
            controllers.single().hasMemberSnapshot(OLDER)
        }
        composeRule.waitForIdle()
        assertEquals(setOf(PEER_A, PEER_B), suggested(state))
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
                    val incomplete = groupIdHex == OLDER && olderIsLate && !retryDelayPassed()
                    heldReads.remove(groupIdHex)?.await()
                    val failing = olderFailsAfterFirstRead && rosterReads.count { it == OLDER } > 1
                    check(!(groupIdHex == OLDER && failing)) { "second read failed" }
                    if (incomplete) roster() else rosters.getValue(groupIdHex)
                },
            ).also(controllers::add)
        controller.applyChatListRow(directRow(LOADED).row)
        if (loadedMembersCached) controller.applyLocalGroupDetails(group(LOADED), roster(PEER_A))
        state.attachChatsController(controller)
        return state
    }

    /** Waits until [groupIdHex]'s first member list was incomplete and its second read is being delayed. */
    private fun awaitWaitForSecondRead(groupIdHex: String = OLDER) {
        val fetches = controllers.single().memberFetches
        composeRule.waitUntil(WAIT_MS) {
            Snapshot.sendApplyNotifications() // The reads write state outside composition.
            fetches.isSelfOnlyDirectGraceElapsed(groupIdHex) && fetches.isInFlight(groupIdHex)
        }
    }

    /** Whether the wait before a second read is over, counted from the first call. */
    private fun retryDelayPassed(): Boolean {
        val now = composeRule.mainClock.currentTime
        val firstRead = firstOlderReadAt ?: now.also { firstOlderReadAt = it }
        return now - firstRead >= memberSnapshotRetryDelayMillis(0)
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
        val SECOND_OLDER = "c5".repeat(32)
        val PEER_C = "b3".repeat(32)
        val GROUP_KIND = ChatConversationKindFfi.GROUP
    }
}
