package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Agent details in the pure black theme while they load. The test clock keeps the progress circle still. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-xhdpi")
class AgentLoadingSheetScreenshotTest : AgentStopRoutesCase() {
    /** The agent whose details are loading leaves the chat while the other one works: that one is listed with Stop. */
    @Test
    fun theOtherAgentStaysOnceTheSelectedOneLeft() {
        // The sheet loads for as long as one agent's sessions cannot be read.
        native.failingSenders += codex.sender
        open(pinned = false)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 && working.size == 2 }
        leave(claude)
        await { stops(claude) == 0 }
        settle()
        composeRule.waitForIdle()
        // A capture of the node itself would take in the whole window, with the dimmed chat behind the sheet.
        val content = composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).captureToImage().asAndroidBitmap()
        content.captureRoboImage("src/test/snapshots/agent_loading_sheet_selected_left_amoled.png")
    }
}
