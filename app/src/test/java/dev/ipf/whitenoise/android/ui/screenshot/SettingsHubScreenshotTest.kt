package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.nativePushCapabilityForContext
import dev.ipf.whitenoise.android.ui.chats.WelcomeChats
import dev.ipf.whitenoise.android.ui.profile.ProfileReadiness
import dev.ipf.whitenoise.android.ui.settings.AccountHubGroup
import dev.ipf.whitenoise.android.ui.settings.AccountScreen
import dev.ipf.whitenoise.android.ui.settings.ChatsScreen
import dev.ipf.whitenoise.android.ui.settings.HelpSupportScreen
import dev.ipf.whitenoise.android.ui.settings.LEARN_NEXT_BUTTON_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_PRACTICE_REACT_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_TOPICS_LIST_TAG
import dev.ipf.whitenoise.android.ui.settings.LearnScreen
import dev.ipf.whitenoise.android.ui.settings.LearnWhiteNoiseScreen
import dev.ipf.whitenoise.android.ui.settings.NotificationDeliveryScreen
import dev.ipf.whitenoise.android.ui.settings.NotificationSoundsScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.VoiceLanguageScreen
import dev.ipf.whitenoise.android.ui.settings.VoiceNoteSettingsScreen
import dev.ipf.whitenoise.android.ui.settings.learnTopicRowTag
import org.junit.Rule
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Settings hub pages (Account, Chats, Voice & language, Help & support, Sounds, Delivery) and first-run help. */
@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class SettingsHubScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val pushTokenKey = PushTokenKeyRule()

    @get:Rule val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Context>()

    @Test fun accountLight() = capture("settings_account_light") { AccountScreen(it, {}, {}) }

    @Test fun accountRtlLargeFont() {
        capture("settings_account_rtl_large_font", ShotsLook.LargeRtl) { AccountScreen(it, {}, {}) }
    }

    /** The inbox warning appears as a subtitle in the same Relays row, keeping the Account layout intact. */
    @Test fun accountInboxWarningLight() =
        capture("settings_account_inbox_warning_light") {
            SettingsScaffold(title = app.getString(R.string.account), onBack = {}) {
                SettingsList {
                    item(key = "search.Account.1") {
                        AccountHubGroup(
                            readiness = ProfileReadiness.Unavailable,
                            onOpenLinkedDevices = {},
                            relayWarning = app.getString(R.string.relay_health_unreachable_title),
                            onOpenDetail = {},
                        )
                    }
                }
            }
        }

    @Test fun chatsLight() = capture("settings_chats_light") { ChatsScreen(it, {}, {}) }

    @Test fun voiceLanguageLight() = capture("settings_voice_language_light") { VoiceLanguageScreen(it, {}, {}) }

    /** The transcription row shows progress until readiness discovery answers, so the baseline waits for its switch. */
    @Test fun voiceNotesRtlLargeFont() =
        capture(
            name = "settings_voice_notes_rtl_large_font",
            look = ShotsLook.LargeRtl,
            beforeCapture = { awaitTranscriptionSwitch() },
        ) {
            VoiceNoteSettingsScreen(it, {})
        }

    /** Waits until the automatic-transcription row is editable, which it is once readiness is known. */
    private fun awaitTranscriptionSwitch() {
        val title = app.getString(R.string.voice_transcribe_automatically)
        composeRule.waitUntil(READINESS_TIMEOUT_MS) {
            // Discovery resumes on the main looper, which waitUntil does not idle by itself.
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.onAllNodes(hasText(title) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun helpSupportLight() = capture("settings_help_support_light") { HelpSupportScreen(it, {}, {}) }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun emptyChatsFirstRunHelp() =
        capture("empty_chats_first_run_help_amoled", ShotsLook.Amoled) {
            WelcomeSurface(created = false)
        }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun emptyChatsFirstRunHelpLight() =
        capture("empty_chats_first_run_help_light") {
            WelcomeSurface(created = true)
        }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun emptyChatsFirstRunHelpRtlLargeFont() =
        capture("empty_chats_first_run_help_rtl_large_font", ShotsLook.LargeRtl) {
            WelcomeSurface(created = true)
        }

    @Composable
    private fun WelcomeSurface(created: Boolean) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            WelcomeChats(name = "Apricot Heron", onAction = { _, _ -> }, created = created)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    @OptIn(ExperimentalMaterial3Api::class)
    fun firstRunWalkthrough() =
        capture(
            "learn_white_noise_amoled",
            ShotsLook.Amoled,
            afterCapture = {
                advanceWalkthrough("Find your people")
                advanceWalkthrough("Talk in groups")
                advanceWalkthrough("Reply, react and more")
                composeRule.onNodeWithTag(LEARN_PRACTICE_REACT_TAG).performClick()
                composeRule.mainClock.advanceTimeBy(600)
                composeRule.onNodeWithText("I’ll save us a table.").assertExists()
                composeRule.onNodeWithText("10:24", useUnmergedTree = true).assertExists()
                composeRule.onNodeWithText("10:25", useUnmergedTree = true).assertExists()
                composeRule.onNodeWithText("Coffee at ten?").assertExists()
                for (text in listOf("I’ll save us a table.", "Coffee at ten?")) {
                    composeRule.onNodeWithText(text).performScrollTo().performTouchInput { longClick() }
                    composeRule.mainClock.advanceTimeBy(600)
                    composeRule.onNodeWithText("Reply").performClick()
                    composeRule.mainClock.advanceTimeBy(900)
                    composeRule.onNodeWithText("You").assertIsDisplayed()
                    composeRule.onNodeWithContentDescription("Cancel reply").performClick()
                }
                val example = composeRule.onNodeWithText("See you tomorrow!")
                example.performScrollTo().performTouchInput { longClick() }
                composeRule.onNodeWithText("Reply").assertExists()
                composeRule.mainClock.advanceTimeBy(600)
                composeRule
                    .settledPracticeMenu()
                    .captureRoboImage("src/test/snapshots/learn_white_noise_demo_actions_amoled.png")
                composeRule.onNodeWithText("Reply").performClick()
                composeRule.mainClock.advanceTimeBy(600)
                composeRule.onNodeWithText("Demo contact").assertExists()
                composeRule.onNodeWithContentDescription("Cancel reply").performClick()
                composeRule.onNodeWithText("Demo contact").assertDoesNotExist()
                example.performTouchInput { swipeRight() }
                composeRule.onNodeWithText("Demo contact").assertExists()
                composeRule.onNodeWithContentDescription("Close").performClick()
                composeRule.mainClock.advanceTimeBy(600)
                advanceWalkthrough("Send more than text")
                composeRule.onNodeWithText("All topics").performClick()
                composeRule.mainClock.advanceTimeBy(600)
                composeRule
                    .onNodeWithTag(LEARN_TOPICS_LIST_TAG)
                    .performScrollToNode(hasTestTag(learnTopicRowTag(LearnScreen.BuiltOnMarmot)))
                composeRule.onNodeWithTag(learnTopicRowTag(LearnScreen.BuiltOnMarmot)).performClick()
                composeRule.mainClock.advanceTimeBy(600)
                composeRule.onNodeWithText("Built on Marmot").assertExists()
            },
        ) {
            // The previous long press can still ripple behind the next menu after the Compose clock stops.
            CompositionLocalProvider(LocalRippleConfiguration provides null) {
                LearnWhiteNoiseScreen(onBack = {}, openSetting = { { } })
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun firstRunWalkthroughRtlLargeFont() =
        capture("learn_white_noise_rtl_large_font", ShotsLook.LargeRtl) {
            LearnWhiteNoiseScreen(onBack = {}, openSetting = { { } })
        }

    private fun advanceWalkthrough(title: String) {
        composeRule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText(title).assertExists()
    }

    @Test fun soundsLight() = capture("notification_sounds_light") { NotificationSoundsScreen(it, {}) }

    @Test fun deliveryLight() =
        capture("notification_delivery_light", beforeCapture = composeRule::awaitDeliveryStatus) {
            NotificationDeliveryScreen(it, {})
        }

    /** Push is available at 200 % in RTL, so the longer disclosure wraps. */
    @Test fun deliveryPushAvailableRtlLargeFont() =
        capture(
            name = "notification_delivery_push_available_rtl_large_font",
            look = ShotsLook.LargeRtl,
            pushAvailable = true,
            beforeCapture = { appState ->
                composeRule.awaitDeliveryStatus(appState)
                composeRule.onNodeWithTag("notification-delivery.fcm").assertExists()
            },
        ) {
            NotificationDeliveryScreen(it, {})
        }

    /** Renders [content] for an account-less app state under the requested theme and records its baseline. */
    private fun capture(
        name: String,
        look: ShotsLook = ShotsLook.Light,
        pushAvailable: Boolean = false,
        beforeCapture: (WhiteNoiseAppState) -> Unit = {},
        afterCapture: () -> Unit = {},
        content: @Composable (WhiteNoiseAppState) -> Unit,
    ) {
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "missing-account",
                nativePushCapabilityResolver = {
                    if (pushAvailable) NativePushCapability.Available else nativePushCapabilityForContext(app, it)
                },
            )
        if (pushAvailable) {
            appState.notificationDelivery.nativePushCapabilityCache.capability = NativePushCapability.Available
        }
        composeRule.setScaledContent(look) { content(appState) }
        beforeCapture(appState)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        afterCapture()
    }

    private companion object {
        const val READINESS_TIMEOUT_MS = 5_000L
    }
}
