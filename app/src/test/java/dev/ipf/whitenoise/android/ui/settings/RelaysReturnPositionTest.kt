package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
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
     * Searching for Profile relays defers reveal until the delayed 17-relay list loads, then scrolls past the
     * expanded account-relay group so the publication row lands in view and consumes reveal once.
     */
    @Test fun searchForProfileRelaysStaysVisibleAfterLargeDelayedLoad() {
        assertDelayedPublicationReveal(targetId = "Relays.posting", rowTag = "relay.publication.posting")
    }

    /**
     * Searching for Inbox relays defers reveal until the delayed 17-relay list loads, then scrolls past the
     * expanded account-relay group so the publication row lands in view and consumes reveal once.
     */
    @Test fun searchForInboxRelaysStaysVisibleAfterLargeDelayedLoad() {
        assertDelayedPublicationReveal(targetId = "Relays.receiving", rowTag = "relay.publication.receiving")
    }

    /**
     * Searching for Add relay on a 17-relay account waits until the list loads and brings the bottom action row
     * inside the expanded group into view without consuming reveal early.
     */
    @Test fun searchForAddRelayStaysVisibleAfterLargeDelayedLoad() {
        val target = settingsSearchCatalog().single { it.id == "Relays.add" }
        var reveals = 0
        composeRule.setContent {
            var consumed by remember { mutableStateOf(false) }
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides target,
                LocalSettingsSearchRevealConsumed provides consumed,
                LocalSettingsSearchOnReveal provides {
                    consumed = true
                    reveals++
                },
            ) {
                RelaysUnderTest(relayCount = 17)
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(0, reveals) }
        composeRule.runOnIdle { loaded.value = true }

        composeRule.onNodeWithText("Add relay").assertIsDisplayed()
        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsNotDisplayed()
        composeRule.runOnIdle { assertEquals(1, reveals) }
    }

    /** When the first relay-list read fails without lists, a deferred publication search reveal still completes. */
    @Test fun searchForProfileRelaysRevealsWhenInitialLoadFails() {
        val target = settingsSearchCatalog().single { it.id == "Relays.posting" }
        var reveals = 0
        var refreshState: MutableState<RelayListRefresh>? = null
        composeRule.setContent {
            val refresh = remember { mutableStateOf(RelayListRefresh.Running) }
            refreshState = refresh
            var consumed by remember { mutableStateOf(false) }
            WhiteNoiseTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalSettingsSearchTarget provides target,
                    LocalSettingsSearchRevealConsumed provides consumed,
                    LocalSettingsSearchOnReveal provides {
                        consumed = true
                        reveals++
                    },
                ) {
                    RelaysContent(
                        state = RelaysUiState(lists = null, refresh = refresh.value),
                        onBack = {},
                        onOpenRelay = {},
                        onAdd = {},
                        onRefresh = {},
                        onRestore = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(0, reveals) }
        composeRule.runOnIdle { refreshState!!.value = RelayListRefresh.Failed }

        composeRule.onNodeWithTag("relay.publication.posting").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(1, reveals) }
    }

    private fun assertDelayedPublicationReveal(
        targetId: String,
        rowTag: String,
    ) {
        val target = settingsSearchCatalog().single { it.id == targetId }
        var reveals = 0
        composeRule.setContent {
            var consumed by remember { mutableStateOf(false) }
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides target,
                LocalSettingsSearchRevealConsumed provides consumed,
                LocalSettingsSearchOnReveal provides {
                    consumed = true
                    reveals++
                },
            ) {
                RelaysUnderTest(relayCount = 17)
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals(0, reveals) }
        composeRule.runOnIdle { loaded.value = true }

        composeRule.onNodeWithTag(rowTag).assertIsDisplayed()
        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsNotDisplayed()
        composeRule.runOnIdle { assertEquals(1, reveals) }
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
