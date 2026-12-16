package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_EDIT_PENCIL_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_PILL_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import kotlin.math.abs

/** Pixel baselines for short and wrapping message edits. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ComposerEditScreenshotTest : ShotsComposeTest() {
    /** The compact pencil precedes Cancel with no visible text beside the icon. */
    @Test fun composerShortEditLight() {
        var cancelled = 0
        render(darkTheme = false, width = 360, fontScale = 1f, rtl = false, editText = "Short edit") { cancelled++ }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val description = context.getString(R.string.edit_message)
        composeRule.onNodeWithText(description).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(description).assertExists()
        val pencil = composeRule.onNodeWithTag(COMPOSER_EDIT_PENCIL_TAG).fetchSemanticsNode().boundsInRoot
        val cancel =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.cancel_edit))
                .fetchSemanticsNode()
        val xHalfWidth = with(composeRule.density) { 7.dp.toPx() }
        assertTrue("The pencil leads the X in LTR", pencil.right <= cancel.boundsInRoot.center.x - xHalfWidth)
        assertTrue(pencil.width > 0f)
        val editor = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val send =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.send))
                .fetchSemanticsNode()
                .boundsInRoot
        val emoji =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.open_emoji_picker))
                .fetchSemanticsNode()
                .boundsInRoot
        // Edit uses the normal expanded geometry, whose field padding reaches 4dp into the 48dp
        // action targets while staying clear of the painted icons.
        val allowedOverlap = with(composeRule.density) { 4.dp.toPx() }
        assertTrue(
            "Edit text should stay above its separate control row",
            editor.bottom <= send.top + allowedOverlap && editor.bottom <= emoji.top + allowedOverlap,
        )
        assertTrue(
            "Emoji and Send should share one bottom action line",
            abs(send.center.y - emoji.center.y) <= with(composeRule.density) { 1.dp.toPx() },
        )
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_short_edit_light.png")
        tapCancelNearSend(cancel.boundsInRoot.center, rtl = false)
        assertEquals(1, cancelled)
    }

    /** A long edit wraps across lines in the dark theme, right to left at 1.6x font. */
    @Test fun composerWrappingEditLargeRtl() {
        render(
            darkTheme = true,
            width = 300,
            fontScale = 1.6f,
            rtl = true,
            editText = "A longer edit that wraps across several lines while the controls remain available.",
        )
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/composer_wrapping_edit_large_rtl.png")
    }

    /** The pill announces edit mode separately from the Cancel button, even at 2x in RTL. */
    @Test fun editingAccessoryIsInsideTheSurfaceAndStillCancels() {
        var cancelled = 0
        render(
            darkTheme = true,
            width = 320,
            fontScale = 2f,
            rtl = true,
            editText = "Message being edited",
            onCancelEdit = { cancelled += 1 },
        )
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val surface = composeRule.onNodeWithTag(COMPOSER_PILL_SURFACE_TAG).fetchSemanticsNode().boundsInRoot
        val cancelButton = composeRule.onNodeWithContentDescription(context.getString(R.string.cancel_edit))
        val cancel = cancelButton.fetchSemanticsNode().boundsInRoot
        val touch = cancelButton.fetchSemanticsNode().touchBoundsInRoot
        val minimum = with(composeRule.density) { 48.dp.toPx() }
        assertTrue(touch.width >= minimum && touch.height >= minimum)
        val description = context.getString(R.string.edit_message)
        composeRule.onNodeWithText(description).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(description).assertExists()
        val pencil = composeRule.onNodeWithTag(COMPOSER_EDIT_PENCIL_TAG).fetchSemanticsNode().boundsInRoot
        val xHalfWidth = with(composeRule.density) { 7.dp.toPx() }
        assertTrue("The pencil leads the X in RTL", pencil.left >= cancel.center.x + xHalfWidth)
        assertTrue(pencil.width > 0f)
        val editor = composeRule.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val send =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.send))
                .fetchSemanticsNode()
                .boundsInRoot
        val onePx = with(composeRule.density) { 1.dp.toPx() }
        assertTrue(cancel.left >= surface.left && cancel.right <= surface.right)
        assertTrue(
            "The Edit pill should sit on the Send action line",
            abs(pencil.center.y - send.center.y) <= onePx,
        )
        assertTrue(
            "Cancel X should be vertically centered on the pencil",
            abs(cancel.center.y - pencil.center.y) <= onePx,
        )
        assertTrue(
            "The Edit pill should not overlap Send",
            cancel.right <= send.left || cancel.left >= send.right,
        )
        assertTrue(editor.top < pencil.top && editor.bottom <= surface.bottom)
        tapCancelNearSend(cancel.center, rtl = true)
        assertEquals(1, cancelled)
    }

    /** Hit-test the edge closest to Send on the actual composer instead of calling the semantics action. */
    private fun tapCancelNearSend(
        center: Offset,
        rtl: Boolean,
    ) {
        val root = composeRule.onNodeWithTag(TAG)
        val local = center - root.fetchSemanticsNode().boundsInRoot.topLeft
        val offset = with(composeRule.density) { 22.dp.toPx() }
        root.performTouchInput { click(local + Offset(if (rtl) -offset else offset, 0f)) }
        composeRule.waitForIdle()
    }

    private fun render(
        darkTheme: Boolean,
        width: Int,
        fontScale: Float,
        rtl: Boolean,
        editText: String,
        onCancelEdit: () -> Unit = {},
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = darkTheme,
                fontScale = fontScale,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(modifier = Modifier.width(width.dp).testTag(TAG)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onCancelEdit = onCancelEdit,
                        onSend = { _, _ -> error("A tap inside Cancel reached Send") },
                        initialDraft = TextFieldValue(""),
                        editingMessageId = "edited-message",
                        editingInitialText = editText,
                        // The conversation keeps its attachment action while editing.
                        onPickFromGallery = {},
                    )
                }
            }
        }
    }

    private companion object {
        const val TAG = "composer-edit-screenshot"
    }
}
