package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.FeatureShotTheme
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Test
import org.robolectric.annotation.Config

/** The unreadable-list line and its confirmation where space, direction or contrast is hardest. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class HiddenListNoticeScreenshotTest : ShotsComposeTest() {
    /** The line keeps its outline and stays legible on pure black. */
    @Test fun lineAmoled() = captureLine(FeatureShotTheme.AMOLED)

    /** At 200% right-to-left text the line wraps beside a reachable Details action. */
    @Test fun lineLargeRtl() = captureLine(FeatureShotTheme.LARGE_RTL)

    /** At 200% right-to-left text the consequence is in view with both actions, and only the explanation scrolls. */
    @Test fun dialogLargeRtl() {
        show(FeatureShotTheme.LARGE_RTL)
        composeRule.onNodeWithTag("conversation.hidden_list.details").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/hidden_list_clear_dialog_large_rtl.png")
    }

    /** Captures the line alone in [theme]. */
    private fun captureLine(theme: FeatureShotTheme) {
        show(theme)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/hidden_list_unreadable_${theme.slug}.png")
    }

    /** Shows the notice in [theme]. */
    private fun show(theme: FeatureShotTheme) =
        composeRule.setFeatureShotSurface(
            darkTheme = theme.darkTheme,
            amoled = theme.amoled,
            fontScale = theme.fontScale,
            rtl = theme.rtl,
            useBackgroundColor = true,
        ) {
            Column(Modifier.fillMaxWidth().testTag(TAG)) { HiddenListNotice(onClear = {}) }
        }

    private companion object {
        const val TAG = "hidden-list-notice"
    }
}
