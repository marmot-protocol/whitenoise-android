package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.chats.WelcomeSetup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunChatsScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun light() {
        renderChats("first_run_chats_light", WelcomeSetup.Connecting)
        composeRule.onNodeWithText("Finishing setup…").assertIsDisplayed()
        composeRule.onNodeWithText("Customize your profile").assertIsNotEnabled()
        composeRule.onNodeWithText("Sign in or restore").assertIsNotEnabled()
    }

    @Test fun amoled() = renderChats("first_run_chats_amoled", WelcomeSetup.Connecting, amoled = true)

    @Test fun rtlLargeText() = renderChats("first_run_chats_rtl_200", WelcomeSetup.Failed, amoled = true, rtl = true)

    @Test
    fun retryKeepsSignInAvailable() {
        renderChats("first_run_chats_retry", WelcomeSetup.Failed)
        composeRule.onNodeWithText("Retry").assertIsEnabled()
        composeRule.onNodeWithText("Share your profile").assertIsNotEnabled()
        composeRule.onNodeWithText("Sign in or restore").assertIsEnabled()
    }

    private fun renderChats(
        name: String,
        setup: WelcomeSetup,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = if (rtl) 2f else 1f),
            ) {
                WhiteNoiseTheme(darkTheme = amoled, amoled = amoled) {
                    FirstRunChatsContent(nickname = "Apricot Heron", setup = setup, onAction = {})
                }
            }
        }
        composeRule.onNodeWithText("Welcome to White Noise").assertIsDisplayed()
        composeRule.onNodeWithText("Apricot Heron", substring = true).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
