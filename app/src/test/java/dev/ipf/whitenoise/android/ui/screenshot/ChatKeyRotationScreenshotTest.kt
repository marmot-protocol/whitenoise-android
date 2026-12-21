package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.group.ChatKeyRotationSection
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Covers the key rotation card's themes, busy state, and large RTL text. */
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ChatKeyRotationScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    /** The ordinary light card preserves the account-key clarification. */
    @Test fun light() = capture("chat_key_rotation_light", ShotsLook.Light)

    /** Dark theme uses the same quiet action hierarchy. */
    @Test fun dark() = capture("chat_key_rotation_dark", ShotsLook.Dark)

    /** Busy state replaces the icon with a spinner on the AMOLED card. */
    @Test fun inProgressAmoled() = capture("chat_key_rotation_in_progress_amoled", ShotsLook.Amoled, true)

    /** Doubled text and RTL keep the title and clarification readable. */
    @Test fun amoledLargeRtl() = capture("chat_key_rotation_amoled_rtl_large", ShotsLook.AmoledLargeRtl)

    /** Captures the production section with a small surrounding surface margin. */
    private fun capture(
        name: String,
        look: ShotsLook,
        inProgress: Boolean = false,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setScaledSurface(look, modifier = Modifier.width(360.dp)) {
            Box(Modifier.testTag(TAG).padding(16.dp)) {
                ChatKeyRotationSection(enabled = !inProgress, inProgress = inProgress, onRotate = {})
            }
        }
        composeRule.mainClock.advanceTimeBy(32)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        const val TAG = "key-rotation-screenshot"
    }
}
