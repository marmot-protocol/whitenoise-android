package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Relays that does not open at its start keeps its place when the lists and health load: a screen restored with a
 * scrolled position, as after returning from a relay's page, and one opened from a settings search result. Both load
 * again after a first frame short enough to fit the viewport, which clamps any position to the start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class RelaysReturnPositionTest {
    @get:Rule
    val composeRule = createComposeRule()
    private lateinit var loaded: MutableState<Boolean>
    private var startLoaded = false

    /**
     * A scrolled list restored before its lists and health load is not sent back to the warning at the top. The tall
     * viewport fits the unloaded screen, and twelve relays still overflow it once loaded.
     */
    @Test
    @Config(qualifiers = "en-w360dp-h1400dp-mdpi")
    fun restoredScrolledListKeepsItsPlace() {
        val restoration = StateRestorationTester(composeRule)
        startLoaded = true
        restoration.setContent { RelaysUnderTest(relayCount = 12) }
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("relays.restore"))
        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsNotDisplayed()

        // Like a return to Relays, the recreated screen starts without its lists and health.
        startLoaded = false
        restoration.emulateSavedInstanceStateRestore()
        // The unloaded screen fits, so its first frame clamps the restored position to the start.
        composeRule.onNodeWithTag("relay.publication.group").assertIsDisplayed()
        composeRule.onNodeWithTag("relays.restore").assertIsDisplayed()
        composeRule.runOnIdle { loaded.value = true }

        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsNotDisplayed()
        composeRule.onNodeWithTag("relays.group").assertIsDisplayed()
    }

    /**
     * Relays opened from a search for Add relay keeps that row in view when the lists and health load. With five
     * relays the row shows from Relay lists down, but not below the warning at the top.
     */
    @Test fun searchRevealKeepsItsRow() {
        val target = settingsSearchCatalog().single { it.id == "Relays.add" }
        composeRule.setContent {
            CompositionLocalProvider(LocalSettingsSearchTarget provides target) {
                RelaysUnderTest(relayCount = 5)
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { loaded.value = true }

        composeRule.onNodeWithText("Add relay").assertIsDisplayed()
        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsNotDisplayed()
    }

    /**
     * The search result for Relays itself names no item or row, so nothing is revealed and the screen opens at its
     * start: the warning that loads late shows at the top, as on a plain open.
     */
    @Test fun searchForRelaysOpensAtItsWarning() {
        val target = settingsSearchCatalog().single { it.id == "home.Relays" }
        composeRule.setContent {
            CompositionLocalProvider(LocalSettingsSearchTarget provides target) {
                RelaysUnderTest(relayCount = 5)
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { loaded.value = true }

        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsDisplayed()
    }

    /**
     * Staggered 17-relay list and health loads defer the one-shot Settings Search reveal until both settle, so
     * searching for Profile relays, Inbox relays, or Add relay brings the target row cleanly into view.
     */
    @Test fun staggeredSeventeenRelayLoadsRevealSearchTargetsCleanly() {
        assertStaggeredReveal("Relays.posting", "Profile relays")
    }

    /** Searching for Inbox relays still reveals it below 17 relays after staggered list and health loads. */
    @Test fun staggeredSeventeenRelayLoadsRevealInboxRelays() {
        assertStaggeredReveal("Relays.receiving", "Inbox relays")
    }

    /** Searching for Add relay still reveals it at the bottom of 17 relays after staggered list and health loads. */
    @Test fun staggeredSeventeenRelayLoadsRevealAddRelay() {
        assertStaggeredReveal("Relays.add", "Add relay")
    }

    /** A superseded initial health read cannot mark [AccountRelayHealthState.initialReadSettled] prematurely. */
    @Test fun supersededInitialHealthReadDoesNotSettleRevealEarly() =
        runBlocking {
            val firstGate = CompletableDeferred<Unit>()
            val secondGate = CompletableDeferred<Unit>()
            var calls = 0
            val healthState =
                AccountRelayHealthState(
                    account = "alice",
                    read = {
                        val call = ++calls
                        if (call == 1) firstGate.await() else secondGate.await()
                        WARNING_VIEW.health
                    },
                    inboxCheck = { WARNING_VIEW.health },
                )
            val firstRead = async { healthState.refresh(forceNew = true) }
            yield()
            val secondRead = async { healthState.refresh(forceNew = true) }
            yield()
            firstGate.complete(Unit)
            firstRead.await()
            assertFalse(healthState.initialReadSettled)
            secondGate.complete(Unit)
            secondRead.await()
            assertTrue(healthState.initialReadSettled)
        }

    /** A cancelled initial health read (such as backgrounding) does not mark [AccountRelayHealthState] settled. */
    @Test fun cancelledInitialHealthReadDoesNotSettleRevealEarly() =
        runBlocking {
            val firstGate = CompletableDeferred<Unit>()
            var calls = 0
            val healthState =
                AccountRelayHealthState(
                    account = "alice",
                    read = {
                        if (++calls == 1) firstGate.await()
                        WARNING_VIEW.health
                    },
                    inboxCheck = { WARNING_VIEW.health },
                )
            val cancelledRead = async { healthState.refresh(forceNew = true) }
            yield()
            cancelledRead.cancel()
            runCatching { cancelledRead.await() }
            assertFalse(healthState.initialReadSettled)
            healthState.refresh(forceNew = true)
            assertTrue(healthState.initialReadSettled)
        }

    /**
     * A failed initial list load does not consume the Settings Search reveal, so retrying into a 17-relay list still
     * reveals Inbox relays and clears its highlight cleanly after 2.2 seconds.
     */
    @Test fun failedInitialLoadPreservesRevealUntilRetryDeliversRelays() {
        val target = settingsSearchCatalog().single { it.id == "Relays.receiving" }
        val refreshState = mutableStateOf(RelayListRefresh.Failed)
        val loadedLists = mutableStateOf<dev.ipf.marmotkit.AccountRelayListsFfi?>(null)
        val consumed = mutableStateOf(false)
        composeRule.setContent {
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides target,
                LocalSettingsSearchRevealConsumed provides consumed.value,
                LocalSettingsSearchOnReveal provides { consumed.value = true },
            ) {
                WhiteNoiseTheme(darkTheme = false) {
                    RelaysContent(
                        state = RelaysUiState(lists = loadedLists.value, refresh = refreshState.value),
                        onBack = {},
                        onOpenRelay = {},
                        onAdd = {},
                        onRefresh = {},
                        onRestore = {},
                        health = WARNING_VIEW,
                        revealReady = isRelaysSearchRevealReady(loadedLists.value, null),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertFalse(consumed.value)
        composeRule.runOnIdle {
            refreshState.value = RelayListRefresh.Idle
            loadedLists.value = lists(17)
        }
        composeRule.waitForIdle()
        assertTrue(consumed.value)
        composeRule.onNodeWithText("Inbox relays").assertIsDisplayed()
        composeRule.mainClock.advanceTimeBy(2_500L)
        composeRule.waitForIdle()
        composeRule.onNode(hasStateDescription("Inbox relays. Setting highlighted.")).assertDoesNotExist()
    }

    /**
     * Cancelling an active reveal mid-highlight (for example when a reload drops [revealReady]) clears the highlight
     * state immediately rather than leaving it stuck after the effect cancels.
     */
    @Test fun cancellingRevealMidHighlightClearsHighlightImmediately() {
        val target = settingsSearchCatalog().single { it.id == "Relays.receiving" }
        val revealReady = mutableStateOf(true)
        val consumed = mutableStateOf(false)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides target,
                LocalSettingsSearchRevealConsumed provides consumed.value,
                LocalSettingsSearchOnReveal provides { consumed.value = true },
            ) {
                WhiteNoiseTheme(darkTheme = false) {
                    RelaysContent(
                        state = RelaysUiState(lists = lists(17)),
                        onBack = {},
                        onOpenRelay = {},
                        onAdd = {},
                        onRefresh = {},
                        onRestore = {},
                        health = WARNING_VIEW,
                        revealReady = revealReady.value,
                    )
                }
            }
        }
        repeat(5) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.mainClock.advanceTimeBy(100L)
        assertTrue(consumed.value)
        composeRule.onNode(hasStateDescription("Inbox relays. Setting highlighted.")).assertExists()

        composeRule.runOnUiThread {
            revealReady.value = false
            Snapshot.sendApplyNotifications()
        }
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNode(hasStateDescription("Inbox relays. Setting highlighted.")).assertDoesNotExist()
    }

    /** Verifies staggered lists-then-health settlement keeps [expectedText] visible for [targetId]. */
    private fun assertStaggeredReveal(
        targetId: String,
        expectedText: String,
    ) {
        val target = settingsSearchCatalog().single { it.id == targetId }
        val listsLoaded = mutableStateOf(false)
        val healthLoaded = mutableStateOf(false)
        val consumed = mutableStateOf(false)
        composeRule.setContent {
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides target,
                LocalSettingsSearchRevealConsumed provides consumed.value,
                LocalSettingsSearchOnReveal provides { consumed.value = true },
            ) {
                WhiteNoiseTheme(darkTheme = false) {
                    RelaysContent(
                        state = RelaysUiState(lists = lists(17).takeIf { listsLoaded.value }),
                        onBack = {},
                        onOpenRelay = {},
                        onAdd = {},
                        onRefresh = {},
                        onRestore = {},
                        health = WARNING_VIEW.takeIf { healthLoaded.value },
                        revealReady = listsLoaded.value && healthLoaded.value,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertFalse(consumed.value)
        composeRule.runOnIdle { listsLoaded.value = true }
        composeRule.waitForIdle()
        assertFalse(consumed.value)
        composeRule.runOnIdle { healthLoaded.value = true }
        composeRule.waitForIdle()
        assertTrue(consumed.value)
        composeRule.onNodeWithText(expectedText).assertIsDisplayed()
        composeRule.mainClock.advanceTimeBy(2_500L)
        composeRule.waitForIdle()
        composeRule.onNode(hasStateDescription("$expectedText. Setting highlighted.")).assertDoesNotExist()
    }

    /**
     * Relays with [relayCount] relays, whose lists and health appear once [loaded] is set. The flag starts as
     * [startLoaded] and is remembered, not saved, so a restored screen starts afresh with its scroll position.
     */
    @Composable
    private fun RelaysUnderTest(relayCount: Int) {
        val state = remember { mutableStateOf(startLoaded) }
        loaded = state
        WhiteNoiseTheme(darkTheme = false) {
            RelaysContent(
                state = RelaysUiState(lists = lists(relayCount).takeIf { state.value }),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = WARNING_VIEW.takeIf { state.value },
            )
        }
    }

    /** The refusing inbox relay followed by numbered posting relays, [count] in all. */
    private fun lists(count: Int) =
        relayLists(
            nip65 = listOf(FAILING) + List(count - 1) { index -> "wss://relay-${index + 1}.example.com" },
            inbox = listOf(FAILING),
        )

    private companion object {
        const val FAILING = "wss://paid.example.com"
        const val RELAY_WARNING_TAG = "relay-warning.INBOX_RELAY_FAILING"
        val WARNING_VIEW =
            RelayHealthView(
                health(
                    rows = listOf(healthRow(url = FAILING, state = RelayHealthStateFfi.FAILING)),
                    warnings =
                        listOf(
                            warning(
                                relays = listOf(FAILING),
                                actions = listOf(RelayRepairActionFfi.REMOVE_INBOX_RELAY),
                            ),
                        ),
                ),
            )
    }
}
