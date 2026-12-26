package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Welcome, retained-account recovery and masked Sign In across theme and adaptive states. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class WelcomeScreenScreenshotTest : ShotsComposeTest() {
    @Test fun welcomeLight() = render("welcome_light")

    @Test fun welcomeDark() = render("welcome_dark", dark = true)

    @Test fun welcomeAmoled() = render("welcome_amoled", dark = true, amoled = true)

    @Test fun retainedProfilesLight() = render("welcome_retained_profiles_light", retained = true)

    /** Retained-account Welcome on AMOLED keeps Continue as the sole bright-outlined primary CTA. */
    @Test fun retainedProfilesAmoled() =
        render(
            "welcome_retained_profiles_amoled",
            dark = true,
            amoled = true,
            retained = true,
        )

    @Test fun retainedBusyLight() = render("welcome_retained_busy_light", retained = true, busy = true)

    /** Offline setup retry remains in the scrolling action column. */
    @Test fun welcomeOfflineLight() = render("welcome_offline_light", offline = true)

    /** Explicit chooser uses the shared sheet and 48 dp identity rows. */
    @Test fun retainedProfilesSheetLight() {
        render("welcome_retained_before_sheet", retained = true)
        composeRule.onNodeWithText("Choose profile").performClick()
        composeRule.onNode(hasText("Bob") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        composeRule
            .onNode(isDialog())
            .captureRoboImage("src/test/snapshots/welcome_retained_profiles_sheet_light.png")
    }

    @Config(qualifiers = "en-rUS-w1000dp-h780dp-mdpi")
    @Test
    fun welcomeTablet() = render("welcome_tablet")

    /** Welcome with retained profiles at 200% text and RTL. */
    @Test fun welcomeRtlLargeText() = render("welcome_retained_rtl_200", retained = true, rtl = true, scale = 2f)

    @Test fun signInLight() = render("sign_in_light", signIn = true)

    /** First launch supplies the remote signer route. Amber appears on devices that have it installed. */
    @Test fun signInWithSignersLight() {
        render("sign_in_with_signers_light", signIn = true, amber = true, remoteSigner = true)
        composeRule.onNodeWithTag("onboarding.sign_in.scan").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.remote_signer").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.amber").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.action").assertIsDisplayed()
    }

    /** The first-run signer list keeps the key field and both signer actions aligned. */
    @Test fun signInWithSignersAmoled() =
        render(
            "sign_in_with_signers_amoled",
            dark = true,
            amoled = true,
            signIn = true,
            amber = true,
            remoteSigner = true,
        )

    @Test fun signInAmberBusyDark() {
        render(
            "sign_in_amber_busy_dark",
            signIn = true,
            amber = true,
            busy = true,
            dark = true,
            remoteSigner = true,
        )
        composeRule.onNodeWithTag("onboarding.sign_in.amber").assertIsNotEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.remote_signer").assertIsNotEnabled()
        composeRule.onNodeWithTag("onboarding.sign_in.action").assertIsNotEnabled()
    }

    /** Inline invalid key and outlined actions on true black. */
    @Test fun signInInvalidAmoled() =
        render(
            "sign_in_invalid_amoled",
            signIn = true,
            error = true,
            dark = true,
            amoled = true,
        )

    /** Form wrapping at 200% with the optional signer action. */
    @Test fun signInRtlLargeText() =
        render(
            "sign_in_rtl_200",
            signIn = true,
            amber = true,
            remoteSigner = true,
            rtl = true,
            scale = 2f,
        )

    private fun render(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        retained: Boolean = false,
        busy: Boolean = false,
        offline: Boolean = false,
        signIn: Boolean = false,
        amber: Boolean = false,
        remoteSigner: Boolean = false,
        error: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                if (signIn) {
                    SignInContent(
                        identity = if (error) "invalid" else "",
                        busy = busy,
                        errorRes = if (error) R.string.identity_entry_error_invalid_key else null,
                        onIdentityChange = {},
                        onErrorChange = {},
                        onBack = {},
                        onSignIn = {},
                        amberSignerAvailable = amber,
                        loggingInWithAmber = amber && busy,
                        amberSignInStage = 2,
                        groupSignerOptions = true,
                        onUseRemoteSigner = if (remoteSigner) ({}) else null,
                    )
                } else {
                    OnboardingContent(
                        "",
                        false,
                        false,
                        {},
                        {},
                        {},
                        offlineErrorVisible = offline,
                        savedAccounts = if (retained) listOf(saved("Alice"), saved("Bob")) else emptyList(),
                        reactivatingAccountLabel = if (busy) "Alice" else null,
                    )
                }
            }
        }
        if (!signIn && !retained && !offline) composeRule.assertWelcomeActionsAtBottom()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun saved(name: String) = OnboardingSavedAccountUi(name, name, name, "npub1…$name", null)
}
