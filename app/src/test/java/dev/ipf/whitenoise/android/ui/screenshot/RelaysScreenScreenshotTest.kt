package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.settings.AccountRelayRole
import dev.ipf.whitenoise.android.ui.settings.AddRelaySheet
import dev.ipf.whitenoise.android.ui.settings.NewRelayListConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.RelaysContent
import dev.ipf.whitenoise.android.ui.settings.RelaysUiState
import dev.ipf.whitenoise.android.ui.settings.relayLists
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Relays with a missing inbox list: statuses, the Refresh action, posting relays and Restore defaults. */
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

    /** Missing White Noise Inbox relays add only a warning triangle to the sheet header. */
    @Test fun addInboxRelayWarningAmoled() {
        captureInboxSheet("relay_add_inbox_warning_amoled.png", MarmotClient.bootstrapRelays)
    }

    /** Tapping the warning triangle explains the gap and offers the one Inbox repair. */
    @Test fun addInboxRelayWarningDialogAmoled() {
        captureInboxSheet("relay_add_inbox_warning_amoled.png", MarmotClient.bootstrapRelays, record = false)
        composeRule.onNodeWithTag("relay.add.inbox_warning").performClick()
        composeRule.onNodeWithTag("relay.add.suggested").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/relay_add_inbox_warning_dialog_amoled.png")
    }

    /** Large RTL text on a compact display scrolls while the submit button stays visible. */
    @Config(qualifiers = "en-w360dp-h640dp-mdpi")
    @Test
    fun addInboxRelayWarningRtlLarge() =
        captureInboxSheet(
            "relay_add_inbox_warning_rtl_large.png",
            MarmotClient.bootstrapRelays,
            ShotsLook.LargeRtl,
        )

    /** The question before an addition publishes a relay list that no read found (#3818), in the light theme. */
    @Test fun newListConfirmLight() = captureNewListConfirm("relay_new_list_confirm_light.png", ShotsLook.Light)

    /** The same question in the dark theme. */
    @Test fun newListConfirmDark() = captureNewListConfirm("relay_new_list_confirm_dark.png", ShotsLook.Dark)

    /** The question with large right-to-left text on a compact display keeps both answers reachable. */
    @Config(qualifiers = "en-w360dp-h640dp-mdpi")
    @Test
    fun newListConfirmRtlLarge() = captureNewListConfirm("relay_new_list_confirm_rtl_large.png", ShotsLook.LargeRtl)

    /** Renders the real confirmation dialog in [look] and records only its window. */
    private fun captureNewListConfirm(
        name: String,
        look: ShotsLook,
    ) {
        composeRule.setThemedContent(look) { NewRelayListConfirmDialog(onConfirm = {}, onDismiss = {}) }
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name")
    }

    /** Renders the real sheet with Inbox selected, as opened from an inbox warning. */
    private fun captureInboxSheet(
        name: String,
        suggestions: List<String>,
        look: ShotsLook = ShotsLook.Amoled,
        record: Boolean = true,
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
        if (record) composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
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
                inbox = emptyList(),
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
