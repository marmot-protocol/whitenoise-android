package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class AgentActivityEmptyScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A chat stretch without agent activity shows a centered, muted note in the light theme. */
    @Test
    fun emptyActivityLight() = record(dark = false, amoled = false, LayoutDirection.Ltr, fontScale = 1f, "light")

    /** The empty state keeps the dark theme's colors. */
    @Test
    fun emptyActivityDark() = record(dark = true, amoled = false, LayoutDirection.Ltr, fontScale = 1f, "dark")

    /** The empty state stays centered and wraps in AMOLED, right-to-left and a large font. */
    @Test
    fun emptyActivityAmoledRtlLarge() {
        record(dark = true, amoled = true, LayoutDirection.Rtl, fontScale = 1.3f, "amoled_rtl_large")
    }

    /** While the first page loads, the sheet shows a labelled spinner. */
    @Test
    fun loadingActivityLight() {
        recordState(dark = false, LayoutDirection.Ltr, fontScale = 1f, "agent_activity_loading_light", loading = true)
        composeRule.onNodeWithText("Loading agent activity…").assertExists()
    }

    /** A failed load says what failed and offers Retry, which asks for another attempt. */
    @Test
    fun failedActivityLight() {
        var retries = 0
        recordState(dark = false, LayoutDirection.Ltr, 1f, "agent_activity_failed_light", onRetry = { retries++ })
        composeRule.onNodeWithText("Couldn't load agent activity").assertExists()
        composeRule.onNodeWithText("Retry").performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    /** The failure keeps its message and Retry readable in AMOLED, right-to-left and a large font. */
    @Test
    fun failedActivityAmoledRtlLarge() {
        recordState(dark = true, LayoutDirection.Rtl, fontScale = 1.3f, "agent_activity_failed_amoled_rtl_large")
    }

    /** Renders the Agent activity empty state at sheet width and records it under [suffix]. */
    private fun record(
        dark: Boolean,
        amoled: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        suffix: String,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale) {
                    Surface(Modifier.width(360.dp).testTag(TAG)) { AgentActivityEmpty() }
                }
            }
        }
        composeRule.onNodeWithText("No agent activity in this part of the chat").assertExists()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_activity_empty_$suffix.png")
    }

    /** Renders the loading or failed sheet state; dark always means AMOLED here, as in the other agent tests. */
    private fun recordState(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        name: String,
        loading: Boolean = false,
        onRetry: () -> Unit = {},
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, amoled = dark, fontScale = fontScale) {
                    Surface(Modifier.width(360.dp).testTag(TAG)) {
                        AgentActivityHistoryState(disconnected = !loading, loading = loading, empty = false, onRetry)
                    }
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        const val TAG = "agent-activity-empty"
    }
}
