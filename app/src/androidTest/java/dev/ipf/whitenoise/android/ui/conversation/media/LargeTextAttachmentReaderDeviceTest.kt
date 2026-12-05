package dev.ipf.whitenoise.android.ui.conversation.media

import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opens the largest supported plain-text preview on Android, including font shaping and annotation. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class LargeTextAttachmentReaderDeviceTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** The full document stays visible, scrollable and copyable at the byte limit. */
    @Test
    fun readerOpensScrollsCopiesAndClosesAtByteLimit() {
        val original = largeDocument()
        val bytes = original.toByteArray()
        assertEquals(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES, bytes.size)
        val candidate = TextAttachmentCandidate("fixture.txt", "text/plain", TextAttachmentFormat.PlainText)
        val state =
            runBlocking {
                loadTextAttachmentPreview(candidate, bytes) { error("Plain text has no Markdown parse") }
            }
        var open by mutableStateOf(true)
        var copied: String? = null
        val started = SystemClock.elapsedRealtime()

        composeRule.setContent {
            WhiteNoiseTheme {
                if (open) {
                    TextAttachmentReaderScreen(
                        candidate = candidate,
                        state = state,
                        onDismiss = { open = false },
                        onRetry = { error("The fixture should load on the first attempt") },
                        onCopy = { copied = it },
                        onReadAloud = null,
                        onOpenExternal = null,
                        onSave = null,
                        onShare = null,
                    )
                }
            }
        }
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodesWithText("Fixture first :wn:", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        Log.i("LargeTextReaderDevice", "512 KiB ready in ${SystemClock.elapsedRealtime() - started} ms")
        composeRule.onNodeWithTag(TEXT_ATTACHMENT_READER_BODY_TAG).assertIsDisplayed().performTouchInput { swipeUp() }
        composeRule.onNodeWithContentDescription(composeRule.activity.getString(R.string.copy_text)).performClick()
        composeRule.runOnIdle { assertEquals(original, copied) }
        composeRule.onNodeWithContentDescription(composeRule.activity.getString(R.string.close)).performClick()
        composeRule.onNodeWithTag(TEXT_ATTACHMENT_READER_BODY_TAG).assertDoesNotExist()
    }

    /** Includes a shortcode and fitting paragraphs across the full preview budget. */
    private fun largeDocument(): String {
        val line = "A plain-text attachment remains scrollable after decoding on Android.\n"
        val header = "Fixture first :wn:\n"
        val tail = "\nFixture last :wn:"
        val bodyLength = TEXT_ATTACHMENT_PREVIEW_MAX_BYTES - header.length - tail.length
        return header + line.repeat(bodyLength / line.length + 1).take(bodyLength) + tail
    }
}
