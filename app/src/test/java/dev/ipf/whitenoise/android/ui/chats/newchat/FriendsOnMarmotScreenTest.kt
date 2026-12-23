package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshPhaseFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.actions
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.hex
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.newDiscovery
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.people
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotFixtures.state
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import dev.ipf.whitenoise.android.ui.common.rememberReadyPeopleSource
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
class FriendsOnMarmotScreenTest {
    @get:Rule val rule = createComposeRule()

    @Test fun entryAttachesWhenUnreadAccountsBecomeAuthoritative() {
        val account = AccountSummaryFfi("friend-owner", hex(1), true, false, false, true, false)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                error("Inventory publication must not call ${method.name}")
            } as MarmotInterface
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = listOf(account),
                activeAccountRef = account.label,
                initialMarmotRuntime = AppMarmotRuntime("friends-screen", marmot),
            ).apply { accountListLoaded = false }
        try {
            var discovery: FriendsOnMarmotDiscovery? = null
            rule.setContent {
                val attached = rememberFriendsOnMarmot(appState, account.label)
                SideEffect { discovery = attached }
            }
            rule.runOnIdle {
                assertNull(appState.authoritativeAccounts.value)
                assertNull(discovery)
                appState.accountListLoaded = true
            }
            rule.runOnIdle {
                assertEquals(listOf(account), appState.authoritativeAccounts.value)
                assertNotNull(discovery)
            }
        } finally {
            appState.mutationsScope.cancel()
            appState.notificationScope.cancel()
            appState.profileScope.cancel()
        }
    }

    @Test fun readyBadgesAttachWhenInventoryRecoversInTheSameComposition() {
        val account = AccountSummaryFfi("badge-owner", hex(1), true, false, false, true, false)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                check(method.name.substringBefore('-') == "followAvailabilityPage")
                FollowAvailabilityPageFfi(emptyList(), null)
            } as MarmotInterface
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = listOf(account),
                activeAccountRef = account.label,
                initialMarmotRuntime = AppMarmotRuntime("ready-badges", marmot),
            ).apply { accountListLoaded = false }
        try {
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(appState, AppPhase.Ready)
            var source: ReadyPeopleSource? = null
            rule.setContent {
                val attached = rememberReadyPeopleSource(appState, FollowedPeople.None)
                SideEffect { source = attached }
            }
            rule.runOnIdle {
                assertEquals(AppPhase.Ready, appState.phase)
                assertNull(appState.authoritativeAccounts.value)
                assertNull(source)
                appState.accountListLoaded = true
            }
            rule.runOnIdle {
                assertEquals(AppPhase.Ready, appState.phase)
                assertEquals(account.label, source?.accountRef)
            }
        } finally {
            appState.mutationsScope.cancel()
            appState.notificationScope.cancel()
            appState.profileScope.cancel()
        }
    }

    @Test fun entryIsHiddenWhenTheAccountFollowsNobody() {
        var entry: FriendsOnMarmotEntry? = FriendsOnMarmotEntry(null)
        rule.setContent {
            val scope = rememberCoroutineScope()
            val discovery = remember { newDiscovery(RowsReader(emptyList()), scope) }
            LaunchedEffect(discovery) { discovery.load() }
            entry = friendsOnMarmotEntry(discovery)
        }
        rule.waitForIdle()
        assertNull(entry)
    }

    @Test fun entryShowsTheCachedReadyCount() {
        var entry: FriendsOnMarmotEntry? = null
        val rows = listOf(row(0, FollowAvailabilityStateFfi.READY), row(1, FollowAvailabilityStateFfi.NOT_FOUND))
        rule.setContent {
            val scope = rememberCoroutineScope()
            val discovery = remember { newDiscovery(RowsReader(rows), scope) }
            LaunchedEffect(discovery) { discovery.load() }
            entry = friendsOnMarmotEntry(discovery)
        }
        rule.waitForIdle()
        assertEquals(FriendsOnMarmotEntry(readyCount = 1), entry)
    }

    @Test fun entryUsesTheFollowListBeforeRowsAreRead() {
        var entry: FriendsOnMarmotEntry? = null
        rule.setContent {
            CompositionLocalProvider(LocalFollowedPeople provides FollowedPeople(setOf(hex(0)))) {
                val scope = rememberCoroutineScope()
                val discovery = remember { newDiscovery(RowsReader(emptyList()), scope) }
                entry = friendsOnMarmotEntry(discovery)
            }
        }
        rule.waitForIdle()
        assertEquals(FriendsOnMarmotEntry(readyCount = null), entry)
    }

    /** The New message entry shows how many friends are ready and opens their screen. */
    @Test fun entryRowShowsTheCountAndOpensTheScreen() {
        var opened = 0
        val actions =
            messageActions(friends = { opened++ })
        rule.setUiOtherContent {
            NewMessageContent(
                TextFieldState(""),
                emptyList(),
                RecipientLookupFeedback(),
                connectQrEnabled = true,
                creatingHex = null,
                error = null,
                actions = actions,
                isValidNpub = { true },
                friendsEntry = FriendsOnMarmotEntry(readyCount = 3),
            )
        }
        rule.onNodeWithText("3 ready to chat").assertExists()
        rule.onNodeWithTag("new_message.friends").performClick()
        assertEquals(1, opened)
    }

    /** Without an entry, New message shows no friends row. */
    @Test fun entryRowIsAbsentWithoutAnEntry() {
        rule.setUiOtherContent {
            NewMessageContent(
                TextFieldState(""),
                emptyList(),
                RecipientLookupFeedback(),
                connectQrEnabled = true,
                creatingHex = null,
                error = null,
                actions = messageActions(),
                isValidNpub = { true },
            )
        }
        rule.onNodeWithTag("new_message.friends").assertDoesNotExist()
    }

    @Test fun tappingAReadyFollowStartsTheirChat() {
        val chats = mutableListOf<RecipientSearch.Candidate>()
        val profiles = mutableListOf<RecipientSearch.Candidate>()
        setScreen(actions(chat = { chats += it }, profile = { profiles += it }))
        rule.onNodeWithTag("friends_on_marmot.person.${hex(2)}").performClick()
        assertEquals(listOf(hex(2)), chats.map { it.accountIdHex })
        assertEquals(true, chats.single().isFollowing)
        assertEquals(emptyList<RecipientSearch.Candidate>(), profiles)
    }

    @Test fun longPressingAReadyFollowOpensTheirProfile() {
        val chats = mutableListOf<RecipientSearch.Candidate>()
        val profiles = mutableListOf<RecipientSearch.Candidate>()
        setScreen(actions(chat = { chats += it }, profile = { profiles += it }))
        rule.onNodeWithTag("friends_on_marmot.person.${hex(1)}").performTouchInput { longClick() }
        assertEquals(listOf(hex(1)), profiles.map { it.accountIdHex })
        assertEquals(emptyList<RecipientSearch.Candidate>(), chats)
    }

    @Test fun tryAgainRestartsThePartialCheck() {
        var retries = 0
        setScreen(actions(retry = { retries++ }), state(FriendsOnMarmotPhase.Done, total = 40, ready = 3, failed = 2))
        rule.onNodeWithText("Couldn't check 2 people.").assertExists()
        rule.onNodeWithTag("friends_on_marmot.retry").performClick()
        assertEquals(1, retries)
    }

    @Test fun unansweredFollowsOfferTryAgainInsteadOfNoneReady() {
        var retries = 0
        setScreen(
            actions(retry = { retries++ }),
            state(FriendsOnMarmotPhase.Done, total = 12, ready = 0, failed = 9, unchecked = 3),
        )
        rule.onNodeWithTag("friends_on_marmot.none_ready").assertDoesNotExist()
        rule.onNodeWithTag("friends_on_marmot.status").assertDoesNotExist()
        rule.onNodeWithText("Couldn't check 12 people.").assertExists()
        rule.onNodeWithTag("friends_on_marmot.retry").performClick()
        assertEquals(1, retries)
    }

    /** Default counts cannot render the completed empty page while the cache is unread. */
    @Test fun completionWithoutLoadedRowsKeepsTheListVisible() {
        setScreen(actions(), FriendsOnMarmotState(phase = FriendsOnMarmotPhase.Done))
        rule.onNodeWithTag("friends_on_marmot.list").assertExists()
        rule.onNodeWithTag("friends_on_marmot.none_ready").assertDoesNotExist()
    }

    @Test fun completeCheckWithNobodyReadyShowsTheInvitePage() {
        setScreen(actions(), state(FriendsOnMarmotPhase.Done, total = 12, ready = 0))
        rule.onNodeWithTag("friends_on_marmot.none_ready").assertExists()
        rule.onNodeWithTag("friends_on_marmot.retry").assertDoesNotExist()
    }

    @Test fun chatFailureStaysVisibleWhenNobodyIsReadyAnyMore() {
        setScreen(
            actions(),
            state(FriendsOnMarmotPhase.Done, total = 12, ready = 0),
            error = StartChatErrorUiState("npub", hex(0), AppText.Plain("Relay unavailable")),
        )
        rule.onNodeWithTag("friends_on_marmot.none_ready").assertDoesNotExist()
        rule.onNodeWithText("Couldn't start chat").assertExists()
    }

    @Test fun errorBannerRetriesAndKeepsCachedRows() {
        var retries = 0
        setScreen(
            actions(retry = { retries++ }),
            state(FriendsOnMarmotPhase.Failed, total = 40, ready = 3, error = true),
        )
        rule.onNodeWithTag("friends_on_marmot.person.${hex(0)}").assertExists()
        rule.onNodeWithText("Retry").performClick()
        assertEquals(1, retries)
    }

    @Test fun checkingShowsTheProgressInTheReadyHeading() {
        setScreen(
            actions(),
            state(FriendsOnMarmotPhase.Checking, total = 240, ready = 2, checked = 100, unchecked = 140),
        )
        rule.onNodeWithText("Ready to chat (2)").assertExists()
        rule.onNodeWithText("100 of 240 checked").assertExists()
    }

    @Test fun checkingWithNobodyReadyYetKeepsTheHeading() {
        setScreen(
            actions(),
            state(FriendsOnMarmotPhase.Waiting, total = 240, ready = 0, checked = 100, unchecked = 140),
        )
        rule.onNodeWithText("Ready to chat").assertExists()
        rule.onNodeWithText("100 of 240 checked").assertExists()
    }

    @Test fun finishedWithNobodyReadyOffersInvite() {
        var invites = 0
        setScreen(actions(invite = { invites++ }), state(FriendsOnMarmotPhase.Done, total = 12, ready = 0), 0)
        rule.onNodeWithText("No one you follow is ready yet").assertExists()
        rule.onNodeWithTag("friends_on_marmot.invite").performClick()
        assertEquals(1, invites)
    }

    private fun setScreen(
        actions: FriendsOnMarmotActions,
        state: FriendsOnMarmotState = state(FriendsOnMarmotPhase.Done, total = 10, ready = 3),
        count: Int = state.readyIds.size,
        error: StartChatErrorUiState? = null,
    ) {
        rule.setUiOtherContent {
            FriendsOnMarmotContent(state, people(count), creatingHex = null, error = error, actions = actions)
        }
    }

    private class RowsReader(
        private val rows: List<FollowAvailabilityFfi>,
    ) : FollowAvailabilityReader {
        override suspend fun page(
            after: String?,
            limit: UInt,
        ) = FollowAvailabilityPageFfi(rows, null)

        override suspend fun status() = idle()

        override suspend fun refresh() = idle()

        override suspend fun cancel(operationId: ULong) = false

        private fun idle() =
            FollowAvailabilityRefreshStatusFfi(
                null,
                FollowAvailabilityRefreshPhaseFfi.IDLE,
                0u,
                0u,
                0u,
                0u,
                0u,
                0u,
                false,
            )
    }

    private fun row(
        index: Int,
        state: FollowAvailabilityStateFfi,
    ) = FollowAvailabilityFfi(hex(index), state, 1uL, null, null, FollowAvailabilitySourceFfi.NETWORK)

    /** Neither a background stay nor leaving the page starts the check again. */
    @Test fun backgroundingAndLeavingThePageKeepTheSameCheckOnReturn() {
        val owner = TestLifecycleOwner()
        val reader = RunningReader()
        var shown by mutableStateOf(true)
        lateinit var discovery: FriendsOnMarmotDiscovery
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val scope = rememberCoroutineScope()
                discovery = remember { newDiscovery(reader, scope) }
                if (shown) FriendsOnMarmotVisit(discovery, ready = true, back = {})
            }
        }
        rule.waitForIdle()
        assertEquals(1, reader.refreshes)
        rule.runOnUiThread {
            owner.handle(Lifecycle.Event.ON_PAUSE)
            owner.handle(Lifecycle.Event.ON_STOP)
        }
        rule.waitForIdle()
        assertEquals(emptyList<ULong>(), reader.cancelled)
        assertEquals(FriendsOnMarmotPhase.Checking, discovery.state.value.phase)
        rule.runOnUiThread {
            owner.handle(Lifecycle.Event.ON_START)
            owner.handle(Lifecycle.Event.ON_RESUME)
        }
        rule.waitForIdle()
        assertEquals(1, reader.refreshes)
        rule.runOnUiThread {
            shown = false
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        assertEquals(emptyList<ULong>(), reader.cancelled)
        assertEquals(FriendsOnMarmotPhase.Checking, discovery.state.value.phase)
        rule.runOnUiThread {
            shown = true
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        assertEquals(1, reader.refreshes)
        assertEquals(emptyList<ULong>(), reader.cancelled)
    }

    /** Back returns to New message, also while a tapped person's chat is being created. */
    @Test fun backReturnsToNewMessageAlsoWhileAChatIsBeingCreated() {
        var backs = 0
        var dispatcher: OnBackPressedDispatcher? = null
        rule.setContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            val scope = rememberCoroutineScope()
            val discovery = remember { newDiscovery(RunningReader(), scope) }
            FriendsOnMarmotVisit(discovery, ready = false, back = { backs++ })
        }
        rule.waitForIdle()
        rule.runOnUiThread { checkNotNull(dispatcher).onBackPressed() }
        rule.waitForIdle()
        assertEquals(1, backs)
    }

    /** One unchecked follow; each refresh stays running until the visit's cleanup cancels it. */
    private class RunningReader : FollowAvailabilityReader {
        var refreshes = 0
        val cancelled = mutableListOf<ULong>()
        private var running: ULong? = null

        override suspend fun page(
            after: String?,
            limit: UInt,
        ) = FollowAvailabilityPageFfi(
            listOf(
                FollowAvailabilityFfi(
                    hex(0),
                    FollowAvailabilityStateFfi.UNKNOWN,
                    null,
                    null,
                    null,
                    FollowAvailabilitySourceFfi.NETWORK,
                ),
            ),
            null,
        )

        override suspend fun status(): FollowAvailabilityRefreshStatusFfi {
            val phase =
                if (running != null) {
                    FollowAvailabilityRefreshPhaseFfi.RUNNING
                } else {
                    FollowAvailabilityRefreshPhaseFfi.IDLE
                }
            return FollowAvailabilityRefreshStatusFfi(running, phase, 1u, 0u, 0u, 0u, 0u, 0u, false)
        }

        override suspend fun refresh(): FollowAvailabilityRefreshStatusFfi {
            running = (++refreshes).toULong()
            awaitCancellation()
        }

        override suspend fun cancel(operationId: ULong): Boolean {
            cancelled += operationId
            running = null
            return true
        }
    }

    /** A resumed lifecycle the test moves by hand. */
    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle = registry

        init {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        /** Dispatches [event] to every observer. */
        fun handle(event: Lifecycle.Event) {
            registry.handleLifecycleEvent(event)
        }
    }

    /** New message actions where only the Friends on Marmot entry matters. */
    private fun messageActions(friends: () -> Unit = {}): NewMessageActions {
        val lookup = recipientLookupActions()
        return NewMessageActions({}, {}, {}, {}, lookup, {}, {}, { _, _ -> }, { _, _ -> }, {}, friends = friends)
    }
}
