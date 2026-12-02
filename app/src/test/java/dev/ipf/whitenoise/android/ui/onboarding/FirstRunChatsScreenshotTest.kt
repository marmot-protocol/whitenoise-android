package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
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
        renderChats("first_run_chats_light", failed = false)
        composeRule.onNodeWithText("Your account is ready", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Change name").assertIsEnabled()
        composeRule.onNodeWithText("Find people").assertIsEnabled()
        composeRule.onNodeWithText("Share your contact").assertIsEnabled()
        composeRule.onNodeWithText("Say hi to the White Noise team").assertIsEnabled()
        composeRule.onNodeWithText("Sign in with an existing account").assertIsEnabled()
    }

    @Test fun amoled() = renderChats("first_run_chats_amoled", failed = false, amoled = true)

    @Test fun rtlLargeText() = renderChats("first_run_chats_rtl_200", failed = false, amoled = true, rtl = true)

    @Test
    fun retryKeepsSignInAvailable() {
        renderChats("first_run_chats_retry", failed = true)
        composeRule.onNodeWithText("Couldn’t create your account", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Retry").assertIsEnabled()
        composeRule.onNodeWithText("Share your contact").assertDoesNotExist()
        composeRule.onNodeWithText("Sign in with an existing account").assertIsEnabled()
    }

    @Test
    fun settingUpReplacesTheChoices() {
        renderChats("first_run_chats_setting_up", failed = false, connecting = true)
        composeRule.onNodeWithText("Setting up your account…").assertIsDisplayed()
        composeRule.onNodeWithText("Share your contact").assertDoesNotExist()
    }

    @Test
    fun findPage() {
        composeRule.setContent {
            WhiteNoiseTheme {
                FirstRunFindPage(resolve = { null }, onBack = {}, onContact = {}, onSearchByName = {})
            }
        }
        composeRule.onNodeWithText("Ask your friend", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Scan QR code").assertIsEnabled()
        composeRule.onNodeWithText("Search by name").assertIsEnabled()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/first_run_find_light.png")
    }

    private fun renderChats(
        name: String,
        failed: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
        connecting: Boolean = false,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = if (rtl) 2f else 1f),
            ) {
                WhiteNoiseTheme(darkTheme = amoled, amoled = amoled) {
                    FirstRunChatsContent(
                        nickname = "Apricot Heron",
                        connecting = connecting,
                        failed = failed,
                        suggestName = { "Cedar Wren" },
                        onRename = {},
                        onAction = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("Hi, Apricot Heron!").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
