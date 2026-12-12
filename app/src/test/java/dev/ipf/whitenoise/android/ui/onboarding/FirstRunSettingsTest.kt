package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.RecordingIdentityLoginCalls
import dev.ipf.whitenoise.android.state.signInTestAppState
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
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
        rule.onNodeWithText("Next").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Share your profile").assertIsDisplayed()
        rule.onNodeWithText("Open Share & connect").assertDoesNotExist()
        rule.onNodeWithText("Next").performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Tap Find people", substring = true).assertIsDisplayed()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithText("Share your profile").assertIsDisplayed()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("Hello, Cedar Wren").assertIsDisplayed()
        rule.onNodeWithTag("first_run.learn").performClick()
        repeat(5) {
            rule.onNodeWithText("Next").performClick()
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
        rule.onNodeWithText("Light").assertIsDisplayed()

        rule.onNodeWithText("Language").performClick()
        rule.onNodeWithText("English").performClick()
        rule.runOnIdle { assertEquals("en", state.languageTag) }
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("English").assertIsSelected()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("Settings").assertIsDisplayed()
        rule.onNodeWithText("English").assertIsDisplayed()
        rule.onNodeWithText("Light").assertIsDisplayed()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithTag("first_run.settings").assertIsDisplayed()
        rule.runOnIdle {
            assertFalse(state.firstRunChats.started)
            assertTrue(engine.setupBegins.isEmpty())
            assertTrue(engine.logins.isEmpty())
        }
    }
}
