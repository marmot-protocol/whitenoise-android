package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Covers the history-only composer, including the explicit confirmation needed to stop waiting. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class UpgradeComposerNoticeScreenshotTest : ShotsComposeTest() {
    /** Waiting for a welcome is silent apart from the read-only explanation. */
    @Test fun awaitingUpgrade() {
        render(ReInitSuccessorStatusFfi.AWAITING)
        capture("awaiting")
        composeRule.onNodeWithText("Stop waiting").assertDoesNotExist()
    }

    /** Only explicit confirmation may permanently abandon the missing successor. */
    @Test fun missingUpgrade() {
        var confirmed = 0
        render(ReInitSuccessorStatusFfi.NOT_RECEIVED, dark = true) { confirmed++ }
        capture("missing")
        composeRule.onNodeWithText("Stop waiting").performClick()
        composeRule.onNodeWithText("Stop waiting for this chat?").assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(0, confirmed)
        composeRule.onNodeWithText("Stop waiting").performClick()
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(1, confirmed)
    }

    /** Dismissal leaves the prior messages readable without offering the destructive action again. */
    @Test fun dismissedUpgrade() {
        render(ReInitSuccessorStatusFfi.DISMISSED)
        capture("dismissed")
        composeRule.onNodeWithText("Stop waiting").assertDoesNotExist()
    }

    /** Renders the real composer notice with the current upgrade status from MDK. */
    private fun render(
        status: ReInitSuccessorStatusFfi,
        dark: Boolean = false,
        confirm: () -> Unit = {},
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark) {
                Surface { UpgradeComposerNotice(status, busy = false, onConfirm = confirm) }
            }
        }
    }

    /** Capture just the composer panel, independent of the host activity’s status and navigation bars. */
    private fun capture(name: String) {
        composeRule
            .onNodeWithTag("conversation.upgrade_notice")
            .captureRoboImage("src/test/snapshots/composer_upgrade_$name.png")
    }
}
