package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pixel baselines for the two compact-viewport composer contracts: a
 * landscape-with-IME-sized remainder keeps the editor and every primary action
 * viable, and a manually shrunk long draft shows the position-tracking
 * overflow affordance on the editor's trailing edge.
 */
@Config(qualifiers = "w780dp-h360dp-land-mdpi")
class ComposerCompactHeightScreenshotTest : ShotsComposeTest() {
    @Test fun compactHeightComposerLight() {
        renderCompact(darkTheme = false)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_compact_height_light.png")
    }

    /** The compact-height composer on AMOLED black, right to left. */
    @Test fun compactHeightComposerAmoledRtl() {
        renderCompact(darkTheme = true, amoled = true, rtl = true)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_compact_height_amoled_rtl.png")
    }

    @Test fun shrunkOverflowAffordanceLight() {
        renderShrunkOverflow(darkTheme = false)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_shrunk_overflow_light.png")
    }

    /** A landscape-with-IME remainder: the composer viewport is the compact viable allowance. */
    private fun renderCompact(
        darkTheme: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        val draft = (1..8).joinToString("\n") { "Compact landscape line $it" }
        composeRule.setContent {
            ShotsTheme(darkTheme = darkTheme, amoled = amoled, rtl = rtl) {
                Surface(modifier = Modifier.width(720.dp).height(150.dp)) {
                    Box(contentAlignment = Alignment.BottomCenter, modifier = Modifier.fillMaxSize()) {
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            onPickFromGallery = {},
                            onPickDocument = {},
                            initialDraft = TextFieldValue(draft, TextRange(draft.length)),
                            modifier = Modifier.testTag(TAG),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** A long draft manually shortened with the resize handle, so the affordance must appear. */
    private fun renderShrunkOverflow(darkTheme: Boolean) {
        val draft = (1..40).joinToString("\n") { "Draft line $it" }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme) {
                Surface(modifier = Modifier.width(360.dp).height(340.dp)) {
                    Box(contentAlignment = Alignment.BottomCenter, modifier = Modifier.fillMaxSize()) {
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            onPickFromGallery = {},
                            onPickDocument = {},
                            initialDraft = TextFieldValue(draft, TextRange(draft.length)),
                            modifier = Modifier.testTag(TAG),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        // Focus and place the caret without opening a native cursor-handle popup.
        // Native touch selection is covered separately; this fixture measures resize overflow.
        composeRule.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.OnClick)
        val cursor = draft.indexOf("\nDraft line 38")
        composeRule.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.SetSelection) {
            it(cursor, cursor, true)
        }
        composeRule.onNode(hasSetTextAction()).assertIsFocused()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(COMPOSER_RESIZE_GESTURE_TAG, useUnmergedTree = true)
            .performTouchInput {
                swipe(center, Offset(center.x, center.y + 120f), durationMillis = 320)
            }
        composeRule.waitForIdle()
    }

    private companion object {
        const val TAG = "compact-composer"
    }
}
