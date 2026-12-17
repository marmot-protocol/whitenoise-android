package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.RecordingIdentityLoginCalls
import dev.ipf.whitenoise.android.state.signInTestAppState
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.settings.FirstRunSettingsAccess
import dev.ipf.whitenoise.android.ui.settings.LEARN_NEXT_BUTTON_TAG
import dev.ipf.whitenoise.android.ui.settings.LearnScreen
import dev.ipf.whitenoise.android.ui.settings.settingsSearchCatalog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercise both Back paths through the real first-run entry without creating an account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunSettingsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Saving a new name leaves the first-run actions in place and the account unpublished. */
    @Test fun changingTheSuggestionDoesNotStartSetup() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val engine = RecordingIdentityLoginCalls(loginFails = { error("unexpected sign-in") })
        val state = signInTestAppState(app, engine)
        state.firstRunChats.updateNickname("Apricot Heron")
        rule.setContent { WhiteNoiseTheme { OnboardingRoute(state) } }
        rule.onNodeWithTag("first_run.change_name").performClick()
        rule.onNodeWithTag("first_run.name", useUnmergedTree = true).performTextReplacement("Cedar Wren")
        rule.onNodeWithText("Save").performClick()
        rule.onNodeWithText("Hello, Cedar Wren").assertIsDisplayed()
        rule.onNodeWithTag("first_run.settings").assertIsDisplayed()
        rule.runOnIdle {
            assertEquals("Cedar Wren", state.firstRunChats.nickname)
            assertFalse(state.firstRunChats.started)
            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(engine.logins.isEmpty())
        }
    }

    /** The tour keeps the local name and never submits the Share, Find or Team action. */
    @Test fun tourReturnsToTheGreetingWithoutStartingSetup() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val engine = RecordingIdentityLoginCalls(loginFails = { error("unexpected sign-in") })
        val state = signInTestAppState(app, engine)
        state.firstRunChats.updateNickname("Cedar Wren")
        rule.setContent { WhiteNoiseTheme { OnboardingRoute(state) } }
        rule.onNodeWithTag("first_run.learn").performClick()
        rule.onNodeWithText("Private messaging, made simple").assertIsDisplayed()
        rule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Find your people").assertIsDisplayed()
        // Before setup the tour has no Settings pages to open, so the share row is plain text.
        rule.onNodeWithText("Show your QR code", substring = true).assertHasNoClickAction()
        rule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Talk in groups").assertIsDisplayed()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Find your people").assertIsDisplayed()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("Hello, Cedar Wren").assertIsDisplayed()
        rule.onNodeWithTag("first_run.learn").performClick()
        // Walk every screen to Done.
        repeat(LearnScreen.entries.size - 1) {
            rule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
            rule.mainClock.advanceTimeBy(600)
        }
        rule.onNodeWithText("Done").performClick()
        rule.onNodeWithText("Hello, Cedar Wren").assertIsDisplayed()
        rule.runOnIdle {
            assertEquals("Cedar Wren", state.firstRunChats.nickname)
            assertFalse(state.firstRunChats.started)
            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(engine.logins.isEmpty())
        }
    }

    /** Device settings survive recreation while account-specific colors stay out of reach. */
    @Test fun changePreferencesAndReturnToFirstRunWithoutStartingSetup() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val engine = RecordingIdentityLoginCalls(loginFails = { error("unexpected sign-in") })
        val state = signInTestAppState(app, engine)
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            WhiteNoiseTheme { FirstRunChatsScreen(state, "Apricot Heron") }
        }
        rule.onNodeWithTag("first_run.settings").performClick()
        rule.onNodeWithText("Appearance").performClick()
        rule.onNodeWithText("Action color").assertDoesNotExist()
        rule.onNodeWithText("Chat bubble colors").assertDoesNotExist()
        rule.onNodeWithTag("appearance.theme.group").performClick()
        rule.onNodeWithText("Light").performClick()
        rule.runOnIdle { assertEquals(AppThemeMode.Light, state.themeMode) }
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithText("Voice & language").performClick()
        rule.onNodeWithText("Language").performClick()
        rule.onNodeWithText("English").performClick()
        rule.runOnIdle { assertEquals("en", state.languageTag) }
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("English").assertIsSelected()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("English").assertIsDisplayed()
        rule.onNodeWithText("Voice notes").assertIsDisplayed()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithText("Settings").assertIsDisplayed()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithTag("first_run.settings").assertIsDisplayed()
        rule.runOnIdle {
            assertFalse(state.firstRunChats.started)
            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(engine.logins.isEmpty())
        }
    }

    /** Account links are absent inside the shared hubs, including actions which would start setup. */
    @Test fun firstRunSettingsOnlyOfferDeviceActions() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val engine = RecordingIdentityLoginCalls(loginFails = { error("unexpected sign-in") })
        val state = signInTestAppState(app, engine)
        rule.setContent { WhiteNoiseTheme { FirstRunChatsScreen(state, "Cedar Wren") } }
        rule.onNodeWithTag("first_run.settings").performClick()
        rule.onNodeWithText("Account").assertDoesNotExist()
        rule.onNodeWithTag("settings.icon.ai_agents").assertDoesNotExist()
        rule.onNodeWithText("Notifications").performClick()
        rule.onNodeWithTag("notifications.delivery").performScrollTo().performClick()
        rule.onNodeWithTag("notification-battery.settings").assertIsDisplayed()
        rule.onNodeWithTag("notification-delivery.choices").assertDoesNotExist()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithText("Chats").performClick()
        rule.onNodeWithText("Swipe actions").assertIsDisplayed()
        rule.onNodeWithText("Folders").assertDoesNotExist()
        rule.onNodeWithTag("appearance.custom_emoji.group").assertDoesNotExist()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithText("Privacy & security").performClick()
        val previous = rule.runOnIdle { state.forceIncognitoKeyboard }
        rule.onNodeWithText("Incognito keyboard").performClick()
        rule.runOnIdle { assertEquals(!previous, state.forceIncognitoKeyboard) }
        rule.onNodeWithTag("privacy.wipe_when_unlinked").assertDoesNotExist()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithText("Data & storage").performClick()
        rule.onNodeWithTag("data_usage.downloads.group").assertIsDisplayed()
        rule.onNodeWithTag("data_usage.storage").assertDoesNotExist()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithText("Help & support").performScrollTo().performClick()
        rule.onNodeWithText("Talk to the White Noise team").assertDoesNotExist()
        rule.onNodeWithText("Developer tools").performClick()
        rule.onNodeWithTag("developer.mode.switch").assertIsDisplayed()
        rule.onNodeWithTag("developer.demo.action").assertDoesNotExist()
        rule.onNodeWithTag("developer.key_packages.row").assertDoesNotExist()
        rule.runOnIdle {
            assertFalse(state.firstRunChats.started)
            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(engine.logins.isEmpty())
        }
    }

    /** Settings search must never bypass the same first-launch restrictions. */
    @Test fun searchExcludesAccountControlsAndKeepsDevicePreferences() {
        val access = FirstRunSettingsAccess(runtimeReady = false)
        val results = settingsSearchCatalog().filter(access::searchable).map { it.id }
        assertTrue("Appearance.theme" in results)
        assertTrue("Chats.enter_behavior" in results)
        assertTrue("Notifications.battery" in results)
        assertFalse("Developer.review_demo" in results)
        assertFalse("Appearance.action_color" in results)
        assertFalse("Data.manage_storage" in results)
        assertFalse("Privacy.wipe_when_unlinked" in results)
        assertFalse("DevicePrivacy.diagnostics" in results)
        assertFalse("home.ChatWithSupport" in results)
    }
}
