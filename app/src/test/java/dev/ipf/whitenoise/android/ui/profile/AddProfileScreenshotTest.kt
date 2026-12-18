package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingAction
import dev.ipf.whitenoise.android.ui.onboarding.assertWelcomeActionsAtBottom
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Local synthetic presentation records exercise Add profile chrome without generating identities or keys. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AddProfileScreenshotTest : ShotsComposeTest() {
    @Test fun welcomeLight() = capture("welcome_light")

    @Test fun welcomeDark() = capture("welcome_dark", dark = true)

    @Test fun welcomeAmoled() = capture("welcome_amoled", dark = true, amoled = true)

    @Test
    @Config(qualifiers = "en-w1000dp-h780dp-mdpi")
    fun tablet() = capture("tablet")

    /** RTL 200% controls remain scrollable in a short window. */
    @Test
    @Config(qualifiers = "en-w780dp-h360dp-mdpi")
    fun shortLargeRtl() = capture("short_rtl_200", rtl = true, scale = 2f)

    @Test fun signIn() = capture("sign_in", openSignIn = true)

    /** Real Amber stage two label, with no invented completion state. */
    @Test fun amberBusy() = capture("amber_busy", action = OnboardingAction.AmberLogin)

    @Test fun importError() = capture("import_error", openSignIn = true, error = R.string.sign_in_error_public_key)

    /** Native-safe failure is visible above the secure full-screen flow. */
    @Test fun amberFailure() {
        composeRule.setContent {
            WhiteNoiseTheme {
                AddProfileFeedbackDialog(
                    ToastMessage(
                        AppText.Resource(R.string.toast_couldnt_login_amber),
                        AppText.Resource(R.string.error_try_again),
                        copyable = true,
                        diagnosticReport = "operation=AMBER_LOGIN",
                    ),
                ) {}
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_profile_amber_failure.png")
    }

    /** The duplicate-account guidance remains readable in the actual Add profile feedback host. */
    @Test fun amberDuplicateIdentity() {
        composeRule.setContent {
            WhiteNoiseTheme {
                AddProfileFeedbackDialog(
                    ToastMessage(
                        AppText.Resource(R.string.toast_couldnt_login_amber),
                        AppText.Resource(R.string.amber_identity_already_added),
                        copyable = true,
                        diagnosticReport = "operation=AMBER_SIGN_IN\nerror=ALREADY_EXISTS\nmarmot=DuplicateIdentity",
                    ),
                ) {}
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_profile_amber_duplicate_identity.png")
    }

    /** Renders state only; private key input remains empty and every native callback is a no-op. */
    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
        openSignIn: Boolean = false,
        action: OnboardingAction = OnboardingAction.Idle,
        error: Int? = null,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                AddAccountSheetContent(
                    amberSignerAvailable = true,
                    inFlightAction = action,
                    identity = "",
                    importErrorRes = error,
                    onCreate = {},
                    onLoginWithAmber = {},
                    onIdentityChange = {},
                    onErrorChange = {},
                    onImport = {},
                    amberSignInStage = 2,
                )
            }
        }
        if (openSignIn) {
            composeRule.onNodeWithTag("onboarding.welcome.sign_in").performClick()
            composeRule.onNodeWithTag("onboarding.sign_in.private_key").assertIsDisplayed()
            composeRule.waitForIdle()
        }
        if (!openSignIn && action == OnboardingAction.Idle) composeRule.assertWelcomeActionsAtBottom()
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/add_profile_$name.png")
    }
}
