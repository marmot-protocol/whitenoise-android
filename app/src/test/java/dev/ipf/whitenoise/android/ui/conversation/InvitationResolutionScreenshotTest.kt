package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setScaledSurface
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Invitation-specific progress and recovery never expose consent actions while authority is unknown. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class InvitationResolutionScreenshotTest : ShotsComposeTest() {
    @Test fun checkingInvitationLight() = capture(dark = false, rtl = false, state = GroupRosterLoadState.LOADING)

    @Test fun failedInvitationDarkLargeRtl() = capture(dark = true, rtl = true, state = GroupRosterLoadState.FAILED)

    /** Renders the invitation resolution banner under the requested look and checks action gating. */
    private fun capture(
        dark: Boolean,
        rtl: Boolean,
        state: GroupRosterLoadState,
    ) {
        var retries = 0
        composeRule.setScaledSurface(
            look = ShotsLook(darkTheme = dark, fontScale = if (rtl) 1.5f else 1f, rtl = rtl),
            modifier = Modifier.fillMaxSize(),
        ) {
            Column { InviteAcceptanceResolutionStatus(state = state, onRetry = { retries += 1 }) }
        }
        composeRule.onNodeWithText("Accept").assertDoesNotExist()
        composeRule.onNodeWithText("Decline").assertDoesNotExist()
        val failed = state == GroupRosterLoadState.FAILED
        if (failed) {
            composeRule.onNodeWithText("Couldn’t check invitation").assertExists()
            composeRule.onNodeWithText("Retry").assertHasClickAction().performClick()
            assertEquals(1, retries)
        } else {
            composeRule.onNodeWithText("Checking invitation…").assertExists()
            composeRule.onNodeWithText("Retry").assertDoesNotExist()
        }
        val variant = if (failed) "failed_dark_large_rtl" else "checking_light"
        composeRule.onRoot().captureRoboImage("src/test/snapshots/invitation_resolution_$variant.png")
    }
}
