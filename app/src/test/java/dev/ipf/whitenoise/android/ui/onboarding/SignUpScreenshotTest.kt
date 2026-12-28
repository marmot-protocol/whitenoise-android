package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import org.junit.Test
import org.robolectric.annotation.Config

/** Profile form geometry and truthful partial-publication states with no native side effects. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SignUpScreenshotTest : ShotsComposeTest() {
    @Test fun light() = render("signup_light")

    /** A fresh account begins without a name but keeps the dice beside the editable field. */
    @Test fun emptyName() = render("signup_empty_name", initialName = "")

    @Test fun dark() = render("signup_dark", dark = true)

    @Test fun amoled() = render("signup_amoled", dark = true, amoled = true, initialAbout = "")

    @Config(qualifiers = "en-rUS-w1000dp-h780dp-mdpi")
    @Test
    fun tablet() = render("signup_tablet")

    /** Focused empty About and retained pinned action at 200 percent RTL. */
    @Test fun rtlLargeText() = render("signup_rtl_200", rtl = true, scale = 2f, initialAbout = "", focusAbout = true)

    /** A failed creation says so above Retry. */
    @Test fun creationFailure() = render("signup_creation_failed", stage = SignUpStage.CreateFailed)

    @Test fun offline() = render("signup_offline", offline = true)

    /** Creating the account blocks editing and names the work. */
    @Test fun creatingAccount() = render("signup_creating", stage = SignUpStage.Creating)

    @Test fun generatedNameHelp() =
        render(
            "signup_generated_name_help",
            initialName = "Quiet Otter",
            showNameHelp = true,
        )

    @Test fun generatedNameHelpRtlLargeText() =
        render(
            "signup_generated_name_help_rtl_200",
            dark = true,
            rtl = true,
            scale = 2f,
            initialName = "Quiet Otter",
            showNameHelp = true,
        )

    /** Records the sign-up form in one theme, direction and text size. */
    private fun render(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
        offline: Boolean = false,
        stage: SignUpStage = SignUpStage.Editing,
        initialName: String = "Alice",
        initialAbout: String = "A local profile description",
        showNameHelp: Boolean = false,
        focusAbout: Boolean = false,
    ) {
        composeRule.mainClock.autoAdvance = showNameHelp
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                ExplanationHost {
                    SignUpContent(
                        TextFieldState(initialName),
                        TextFieldState(initialAbout),
                        null,
                        stage,
                        editable = stage == SignUpStage.Editing || stage == SignUpStage.CreateFailed,
                        preparingPhoto = false,
                        offline = offline,
                        onSuggestName = {},
                        onSubmit = {},
                        onBack = {},
                        photoControls = {
                            FilledTonalButton(
                                onClick = {},
                                enabled = !stage.busy,
                                border =
                                    amoledOutlineBorder(!stage.busy),
                            ) { Text("Add photo") }
                        },
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(160)
        if (focusAbout) {
            composeRule.onNodeWithTag("onboarding.sign_up.about").performSemanticsAction(SemanticsActions.RequestFocus)
            composeRule.mainClock.advanceTimeBy(160)
        }
        if (showNameHelp) {
            composeRule.onNodeWithTag("onboarding.sign_up.suggest_name").performTouchInput { longClick() }
            composeRule.onNodeWithTag("explanation.sheet").assertIsDisplayed()
            captureScreenRoboImage("src/test/snapshots/$name.png")
        } else {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        }
    }
}
