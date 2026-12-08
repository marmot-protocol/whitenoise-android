package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * The question an admin invitee answers before Decline steps them down, across light, dark, AMOLED and large RTL
 * text, with each button wired to exactly one callback.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class InviteDeclineStepDownDialogScreenshotTest : ShotsComposeTest() {
    /** The step-down question and both answers in the light dialog surface. */
    @Test fun stepDownQuestionLight() = capture("light", dark = false)

    /** The step-down question stays legible on the dark dialog surface. */
    @Test fun stepDownQuestionDark() = capture("dark", dark = true)

    /** AMOLED keeps the dialog outline and the error-coloured confirm action. */
    @Test fun stepDownQuestionAmoled() = capture("amoled", dark = true, amoled = true)

    /** At 200% RTL text the explanation wraps and both answers stay reachable. */
    @Test fun stepDownQuestionLargeRtl() = capture("large_rtl", dark = true, largeRtl = true)

    /** Renders the dialog, records its baseline, and checks that each answer reaches only its own callback. */
    private fun capture(
        name: String,
        dark: Boolean,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val lifetime = mutableStateOf(0)
        var confirmed = 0
        var dismissed = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                key(lifetime.value) {
                    InviteDeclineStepDownDialog(onConfirm = { confirmed++ }, onDismiss = { dismissed++ })
                }
            }
        }
        composeRule.onNodeWithText("Step down and decline?").assertIsDisplayed()
        composeRule
            .onNodeWithText(
                "This invitation makes you an admin. To decline, you’ll step down as admin first, " +
                    "and the group’s members will see that you stepped down.",
            ).assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/invite_decline_step_down_$name.png")
        composeRule.onNodeWithTag("invite.decline.stepDown.cancel").performClick()
        composeRule.runOnIdle { assertEquals(0 to 1, confirmed to dismissed) }
        composeRule.runOnIdle { lifetime.value++ }
        composeRule.onNodeWithTag("invite.decline.stepDown.confirm").performClick()
        composeRule.runOnIdle { assertEquals(1 to 1, confirmed to dismissed) }
    }
}
