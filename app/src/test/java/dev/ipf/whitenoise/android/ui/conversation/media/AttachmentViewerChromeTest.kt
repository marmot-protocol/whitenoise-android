package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The shared attachment viewer chrome: Close by default, one title style, actions and one overflow slot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentViewerChromeTest {
    @get:Rule val rule = createComposeRule()

    /** A viewer leads with an X labelled Close, which runs the viewer's close callback once. */
    @Test
    fun viewerLeadsWithCloseAndRunsTheCallback() {
        var closes = 0
        rule.setContent { WhiteNoiseTheme { AttachmentViewerChrome(title = "report.pdf", onClose = { closes++ }) } }
        rule.onNodeWithText("report.pdf").assertExists()
        rule.onNodeWithContentDescription("Close").performClick()
        rule.onNodeWithContentDescription("Back").assertDoesNotExist()
        assertEquals(1, closes)
    }

    /** A disabled chrome ignores taps on Close while the viewer is committing work. */
    @Test
    fun disabledCloseIgnoresTaps() {
        var closes = 0
        rule.setContent {
            WhiteNoiseTheme { AttachmentViewerChrome(title = "Edit", onClose = { closes++ }, closeEnabled = false) }
        }
        rule.onNodeWithTag(ATTACHMENT_VIEWER_CLOSE_TAG).assertIsNotEnabled().performClick()
        assertEquals(0, closes)
    }

    /** The subtitle, direct actions and the viewer's own overflow all render inside the one row. */
    @Test
    fun subtitleActionsAndOverflowRender() {
        rule.setContent {
            WhiteNoiseTheme {
                AttachmentViewerChrome(
                    title = "Alice",
                    subtitle = "Today · 1 of 3",
                    onClose = {},
                    actions = { IconButton(onClick = {}) { Text("Share") } },
                    overflow = { IconButton(onClick = {}) { Text("More") } },
                )
            }
        }
        rule.onNodeWithText("Today · 1 of 3").assertExists()
        rule.onNodeWithText("Share").assertExists()
        rule.onNodeWithText("More").assertExists()
    }

    /** With pass-through, a tap on the chrome's empty background reaches the media below; a bar chrome takes it. */
    @Test
    fun passThroughChromeLetsBackgroundTapsReachTheMedia() {
        var mediaTaps = 0
        var closes = 0
        val passThrough = mutableStateOf(true)
        rule.setContent {
            WhiteNoiseTheme {
                // The chrome is the media's sibling, drawn over it, as in the Nostr video player.
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().clickable { mediaTaps++ })
                    AttachmentViewerChrome(
                        title = "Video",
                        onClose = { closes++ },
                        modifier = Modifier.testTag("chrome"),
                        passTouchesThrough = passThrough.value,
                    )
                }
            }
        }
        val chrome = rule.onNodeWithTag("chrome", useUnmergedTree = true)
        chrome.performTouchInput { click(Offset(width - 4f, height / 2f)) }
        assertEquals("a pass-through chrome lets the tap reach the media", 1, mediaTaps)
        rule.onNodeWithTag(ATTACHMENT_VIEWER_CLOSE_TAG, useUnmergedTree = true).performTouchInput { click() }
        assertEquals("Close still closes in pass-through mode", 1, closes)
        assertEquals("Close takes its own tap", 1, mediaTaps)
        rule.runOnIdle { passThrough.value = false }
        chrome.performTouchInput { click(Offset(width - 4f, height / 2f)) }
        assertEquals("a bar chrome takes the tap itself", 1, mediaTaps)
    }

}
