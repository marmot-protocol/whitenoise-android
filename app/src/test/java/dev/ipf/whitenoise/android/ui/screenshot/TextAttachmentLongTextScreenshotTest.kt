package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.bodyTextNodes
import dev.ipf.whitenoise.android.ui.conversation.media.LongPlainTextFixtures.diagnosticLog
import dev.ipf.whitenoise.android.ui.conversation.media.TEXT_ATTACHMENT_READER_BODY_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.TEXT_ATTACHMENT_READER_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentReaderScreen
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** A long plain-text file reads as one text: nothing shows where one slice ends and the next begins (#6475). */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class TextAttachmentLongTextScreenshotTest : ShotsComposeV2Test() {
    /** Lines keep their spacing across the place where two slices meet, here in the middle of the screen. */
    @Test
    fun slicesMeetWithoutAGap() {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    TextAttachmentReaderScreen(
                        candidate = LongPlainTextFixtures.candidate,
                        state = LongPlainTextFixtures.ready(diagnosticLog(20 * 1024)),
                        onDismiss = {},
                        onRetry = {},
                        onCopy = {},
                        onReadAloud = {},
                        onOpenExternal = {},
                    )
                }
            }
        }
        composeRule.waitUntil(10_000) { composeRule.bodyTextNodes().size > 2 }
        composeRule.waitForIdle()
        val slices = composeRule.bodyTextNodes()
        for ((slice, next) in slices.zipWithNext()) {
            assertEquals(slice.positionInRoot.y + slice.size.height, next.positionInRoot.y, 0.5f)
        }
        composeRule
            .onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(TEXT_ATTACHMENT_READER_BODY_TAG)))
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, slices[1].positionInRoot.y - MEETING_POINT) }
        composeRule.waitForIdle()
        assertEquals(MEETING_POINT, composeRule.bodyTextNodes()[1].positionInRoot.y, 1f)
        composeRule
            .onNodeWithTag(TEXT_ATTACHMENT_READER_TAG)
            .captureRoboImage("src/test/snapshots/text_attachment_reader_long_text.png")
    }

    private companion object {
        /** Where the second slice starts on screen. */
        const val MEETING_POINT = 400f
    }
}
