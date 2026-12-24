package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Relays opens at its top even though MDK's relay health, which leads the list, arrives after the first frame, and a
 * list the reader has already scrolled stays where they left it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
class RelaysLateHealthTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val health = mutableStateOf<RelayHealthView?>(null)

    /** Health that arrives after the lists still shows its warning at the top, not above the viewport. */
    @Test fun lateHealthOpensAtItsWarning() {
        render()
        composeRule.onNodeWithTag("relay.publication.group").assertIsDisplayed()

        composeRule.runOnIdle { health.value = WARNING_VIEW }

        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(RELAY_HEALTH_CHECK_TAG).assertIsDisplayed()
    }

    /** Health that arrives after the reader scrolled leaves the row they scrolled to in view. */
    @Test fun lateHealthKeepsAScrolledPosition() {
        render()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("relays.restore"))
        composeRule.onNodeWithTag("relays.restore").assertIsDisplayed()

        composeRule.runOnIdle { health.value = WARNING_VIEW }

        composeRule.onNodeWithTag("relays.restore").assertIsDisplayed()
        composeRule.onNodeWithTag(RELAY_WARNING_TAG).assertIsNotDisplayed()
    }

    /** Renders the loaded lists with [health] as the only state that changes. */
    private fun render() {
        composeRule.setUiOtherContent(darkTheme = false) {
            RelaysContent(
                state = RelaysUiState(lists = relayLists(nip65 = listOf(WORKING, FAILING), inbox = listOf(FAILING))),
                onBack = {},
                onOpenRelay = {},
                onAdd = {},
                onRefresh = {},
                onRestore = {},
                health = health.value,
            )
        }
    }

    private companion object {
        const val WORKING = "wss://relay.example.com"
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
