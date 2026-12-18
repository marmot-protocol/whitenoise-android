package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w360dp-h112dp-mdpi")
class ReceivedGenericFileScreenshotTest : MessageBubbleV2ScreenshotTest() {
    /** Unknown remote filenames use a neutral file label in the actual received card. */
    @Test fun unnamedGeneralFileUsesNeutralFallback() {
        val reference = fileReference("", "application/octet-stream")
        composeRule.setContent { ReceivedFileCardSurface(reference) }
        composeRule.onNodeWithText("file").assertExists()
        composeRule.onRoot().captureRoboImage(SNAPSHOT_PATH)
    }
}

private const val SNAPSHOT_PATH = "src/test/snapshots/received_file_unnamed_generic_light.png"
