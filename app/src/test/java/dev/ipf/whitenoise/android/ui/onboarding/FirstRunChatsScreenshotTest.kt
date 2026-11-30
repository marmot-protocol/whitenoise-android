package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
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

    @Test fun light() = renderChats("first_run_chats_light")

    @Test fun amoled() = renderChats("first_run_chats_amoled", amoled = true)

    @Test fun rtlLargeText() = renderChats("first_run_chats_rtl_200", amoled = true, rtl = true)

    @Test
    fun connectShowsPublishedName() {
        renderDialog(failed = false)
        composeRule.onNodeWithText("Apricot Heron").assertIsDisplayed()
        composeRule.onNodeWithText("Connect").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/first_run_chats_connect.png")
    }

    @Test
    fun retryShowsConnectionFailure() {
        renderDialog(failed = true, amoled = true)
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/first_run_chats_retry.png")
    }

    private fun renderDialog(
        failed: Boolean,
        amoled: Boolean = false,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = amoled, amoled = amoled) {
                FirstRunConnectionDialog(
                    nickname = "Apricot Heron",
                    nicknameEditable = true,
                    connecting = false,
                    failed = failed,
                    onConnect = {},
                    onDismiss = {},
                )
            }
        }
    }

    private fun renderChats(
        name: String,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = if (rtl) 2f else 1f),
            ) {
                WhiteNoiseTheme(darkTheme = amoled, amoled = amoled) {
                    FirstRunChatsContent(
                        nickname = "Apricot Heron",
                        nicknameEditable = true,
                        onEditName = {},
                        onSignIn = {},
                        onNewChat = {},
                        onInvite = {},
                        onHelp = {},
                    )
                }
            }
        }
        val signIn = composeRule.onNodeWithText("Sign in or restore").assertIsDisplayed()
        val title = composeRule.onNodeWithText("Start your first conversation").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Edit display name", substring = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("New Message").assertIsDisplayed()
        assertTrue(signIn.fetchSemanticsNode().boundsInRoot.bottom < title.fetchSemanticsNode().boundsInRoot.top)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
