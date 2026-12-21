package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.settings.AccountRelayRole
import dev.ipf.whitenoise.android.ui.settings.AddRelaySheet
import dev.ipf.whitenoise.android.ui.settings.RelaysContent
import dev.ipf.whitenoise.android.ui.settings.RelaysUiState
import dev.ipf.whitenoise.android.ui.settings.relayLists
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Relays with a missing inbox list: statuses, Refresh and Publish actions, three relays and Restore defaults. */
@Config(qualifiers = "en-w360dp-h1100dp-mdpi")
class RelaysScreenScreenshotTest : ShotsComposeTest() {
    @Test fun lightTheme() = capture(name = "relay_settings_light.png")

    /** Imported onion, clearnet ws:// and unusable relays each show their own callout and summary note. */
    @Test fun importedConcernsLight() = capture(name = "relay_settings_imported_concerns_light.png", IMPORTED)

    /** Add Relay keeps its sheet visible and replaces the submit label while publication is in flight. */
    @Test fun addRelayLoading() {
        val busy = mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                AddRelaySheet(
                    existing = emptyList(),
                    busy = busy.value,
                    rejectedUrls = emptyList(),
                    onDismiss = {},
                    onAdd = { _, _, _ -> },
                )
            }
        }
        composeRule.onNodeWithTag("relay.add.url").performTextInput("wss://relay.example.com")
        composeRule.runOnIdle { busy.value = true }
        composeRule.onNodeWithText("Publishing…").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/relay_add_loading_light.png")
    }

    /** The current manual-only sheet, also reached when all defaults already belong to Inbox. */
    @Test fun addInboxRelayManualAmoled() = captureInboxSheet("relay_add_inbox_manual_amoled.png", emptyList())

    /** The Inbox repair shows the app's two default relays before the editable URL. */
    @Test fun addInboxRelaySuggestionsAmoled() {
        captureInboxSheet("relay_add_inbox_suggested_amoled.png", MarmotClient.bootstrapRelays)
    }

    /** Large RTL text on a compact display scrolls while the submit button stays visible. */
    @Config(qualifiers = "en-w360dp-h640dp-mdpi")
    @Test fun addInboxRelaySuggestionsRtlLarge() =
        captureInboxSheet(
            "relay_add_inbox_suggested_rtl_large.png",
            MarmotClient.bootstrapRelays,
            ShotsLook.LargeRtl,
        )

    /** Renders the real sheet with Inbox selected, as opened from an inbox warning. */
    private fun captureInboxSheet(
        name: String,
        suggestions: List<String>,
        look: ShotsLook = ShotsLook.Amoled,
    ) {
        composeRule.setThemedContent(look) {
            AddRelaySheet(
                existing = emptyList(),
                busy = false,
                rejectedUrls = emptyList(),
                onDismiss = {},
                onAdd = { _, _, _ -> },
                initialRoles = setOf(AccountRelayRole.Inbox),
                suggestedInboxRelays = suggestions,
            )
        }
        composeRule.onNodeWithTag("relay.add.submit").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
        composeRule.onNodeWithTag("relay.add.url").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("relay.add.submit").assertIsDisplayed()
    }

    private fun capture(
        name: String,
        lists: AccountRelayListsFfi = DEFAULT_LISTS,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                RelaysContent(
                    state = RelaysUiState(lists = lists),
                    onBack = {},
                    onOpenRelay = {},
                    onAdd = {},
                    onRefresh = {},
                    onPublishMissing = {},
                    onRestore = {},
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        val DEFAULT_LISTS =
            relayLists(
                nip65 = listOf("wss://relay.example.com", "wss://relay.us.whitenoise.chat"),
                inbox = listOf("wss://relay.example.com", "wss://inbox.example.com"),
                missing = listOf(MissingRelayListKindFfi.INBOX),
                defaults = listOf("wss://relay.us.whitenoise.chat"),
            )
        val IMPORTED =
            relayLists(
                nip65 =
                    listOf(
                        "wss://relay.example.com",
                        "ws://duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion",
                        "ws://legacy.example.com",
                        "wss://relay.example.com:7777",
                    ),
                inbox = listOf("wss://relay.example.com"),
            )
    }
}
