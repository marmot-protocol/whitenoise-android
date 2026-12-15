package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_OVERLAY_FRAME_TEST_TAG

/**
 * The popup takes ownership on its first draw. Advancing the Compose clock alone does not draw the
 * Android window. Give the practice row a frame to retire its copy before comparing the settled menu.
 */
internal fun ComposeContentTestRule.capturePracticeMenu(path: String) {
    val popup = onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG)
    popup.captureToImage()
    mainClock.advanceTimeByFrame()
    waitForIdle()
    popup.captureRoboImage(path)
}
