package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaViewerChromeGestureTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun singleTapTogglesChrome() {
        var singleTaps = 0
        var doubleTaps = 0
        renderGestureSurface(onSingleTap = { singleTaps++ }, onDoubleTap = { doubleTaps++ })
        composeRule.onNodeWithTag(GESTURE_TAG).performTouchInput { click() }
        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()
        assertEquals(1, singleTaps)
        assertEquals(0, doubleTaps)
    }

    @Test
    fun doubleTapDoesNotToggleChrome() {
        var singleTaps = 0
        var doubleTaps = 0
        renderGestureSurface(onSingleTap = { singleTaps++ }, onDoubleTap = { doubleTaps++ })
        composeRule.onNodeWithTag(GESTURE_TAG).performTouchInput { doubleClick() }
        composeRule.waitForIdle()
        assertEquals(0, singleTaps)
        assertEquals(1, doubleTaps)
    }

    @Test
    fun singleTapKeepsTogglingWhileThePageResizes() {
        var chromeVisible by mutableStateOf(true)
        composeRule.setContent {
            MediaViewerFrame(
                senderLabel = "Alex",
                recordedAtLabel = "Oct 15, 2026, 9:41 AM",
                onDismiss = {},
                onSave = {},
                onShare = {},
                snackbarHostState = remember { SnackbarHostState() },
                contentWindowInsets = WindowInsets(top = 24.dp, bottom = 48.dp),
                chromeVisible = chromeVisible,
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .viewerTapGestureModifier(Unit, { chromeVisible = !chromeVisible }, {})
                        .testTag(GESTURE_TAG),
                )
            }
        }
        listOf(false, true, false).forEach { expected ->
            composeRule.onNodeWithTag(GESTURE_TAG).performTouchInput { click() }
            composeRule.mainClock.advanceTimeBy(500L)
            composeRule.waitForIdle()
            composeRule.runOnIdle { assertEquals(expected, chromeVisible) }
            val chrome = composeRule.onNodeWithTag(MEDIA_VIEWER_TOP_CHROME_TAG)
            if (expected) chrome.assertExists() else chrome.assertDoesNotExist()
        }
    }

    private fun renderGestureSurface(
        onSingleTap: () -> Unit,
        onDoubleTap: () -> Unit,
    ) {
        composeRule.setContent {
            Box(
                Modifier
                    .size(240.dp)
                    .viewerTapGestureModifier(Unit, onSingleTap) { onDoubleTap() }
                    .testTag(GESTURE_TAG),
            )
        }
    }

    @Test
    fun viewerLeadsWithCloseAndRunsTheCallback() {
        var closes = 0
        composeRule.setContent {
            WhiteNoiseTheme { AttachmentViewerChrome(title = "report.pdf", onClose = { closes++ }) }
        }
        composeRule.onNodeWithText("report.pdf").assertExists()
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.onNodeWithContentDescription("Back").assertDoesNotExist()
        assertEquals(1, closes)
    }

    @Test
    fun disabledCloseIgnoresTaps() {
        var closes = 0
        composeRule.setContent {
            WhiteNoiseTheme { AttachmentViewerChrome(title = "Edit", onClose = { closes++ }, closeEnabled = false) }
        }
        composeRule.onNodeWithTag(ATTACHMENT_VIEWER_CLOSE_TAG).assertIsNotEnabled().performClick()
        assertEquals(0, closes)
    }

    @Test
    fun subtitleActionsAndOverflowRender() {
        composeRule.setThemed {
            AttachmentViewerChrome(
                title = "Alice",
                subtitle = "Today · 1 of 3",
                onClose = {},
                actions = { IconButton(onClick = {}) { Text("Share") } },
                overflow = { IconButton(onClick = {}) { Text("More") } },
            )
        }
        composeRule.onNodeWithText("Today · 1 of 3").assertExists()
        composeRule.onNodeWithText("Share").assertExists()
        composeRule.onNodeWithText("More").assertExists()
    }

    @Test
    fun passThroughChromeLetsBackgroundTapsReachTheMedia() {
        var mediaTaps = 0
        var closes = 0
        val passThrough = mutableStateOf(true)
        composeRule.setThemed {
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
        val chrome = composeRule.onNodeWithTag("chrome", useUnmergedTree = true)
        chrome.performTouchInput { click(Offset(width - 4f, height / 2f)) }
        assertEquals("a pass-through chrome lets the tap reach the media", 1, mediaTaps)
        composeRule.onNodeWithTag(ATTACHMENT_VIEWER_CLOSE_TAG, useUnmergedTree = true).performTouchInput { click() }
        assertEquals("Close still closes in pass-through mode", 1, closes)
        assertEquals("Close takes its own tap", 1, mediaTaps)
        composeRule.runOnIdle { passThrough.value = false }
        chrome.performTouchInput { click(Offset(width - 4f, height / 2f)) }
        assertEquals("a bar chrome takes the tap itself", 1, mediaTaps)
    }

    private companion object {
        const val GESTURE_TAG = "media-viewer-chrome-gesture"
    }
}
