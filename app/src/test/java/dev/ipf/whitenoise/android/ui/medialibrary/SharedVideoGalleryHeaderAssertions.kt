package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Compares the filter, month label and first row without relying on glyph pixels. */
internal fun ComposeContentTestRule.sharedVideoGalleryLayout(firstVideoTag: String): Triple<Float, Float, Float> {
    val filter = onNodeWithTag("shared.filter.Videos")
    val month = onNode(isHeading() and hasAnyAncestor(hasTestTag("shared.media.grid")))
    val firstTile = onNodeWithTag(firstVideoTag)
    return Triple(
        filter.fetchSemanticsNode().boundsInRoot.top,
        month.fetchSemanticsNode().boundsInRoot.top,
        firstTile.fetchSemanticsNode().boundsInRoot.top,
    )
}

/** Verifies full title layout and separate, accessible targets above the existing filter row. */
internal fun ComposeContentTestRule.assertCompactVideoGalleryHeader(batchButton: SemanticsNodeInteraction) {
    val button =
        batchButton
            .assertIsDisplayed()
            .assertIsEnabled()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    val title = onNodeWithText(appString(R.string.shared_content_photos_videos)).assertIsDisplayed()
    val back = onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).assertIsDisplayed()
    val buttonBounds = button.fetchSemanticsNode().boundsInRoot
    val titleBounds = title.fetchSemanticsNode().boundsInRoot
    val backBounds = back.fetchSemanticsNode().boundsInRoot
    assertTrue("The bulk control must have room beside the title", !buttonBounds.overlaps(titleBounds))
    assertTrue("The bulk control must fit beside navigation", !buttonBounds.overlaps(backBounds))
    assertTrue("The title must fit beside navigation", !titleBounds.overlaps(backBounds))
    val layouts = mutableListOf<TextLayoutResult>()
    title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
    val layout = layouts.single()
    val lastLine = layout.lineCount - 1
    assertEquals(
        "The last line includes the end of the title",
        layout.layoutInput.text.length,
        layout.getLineEnd(lastLine),
    )
    assertTrue("The title fits vertically", !layout.didOverflowHeight)
    // Semantics can rebuild the paragraph at slot width even when the visible text node is narrower.
    repeat(layout.lineCount) { line ->
        val lineWidth = layout.getLineRight(line) - layout.getLineLeft(line)
        assertTrue("Title line $line is not ellipsized", !layout.isLineEllipsized(line))
        assertTrue(
            "Title line $line width $lineWidth fits ${titleBounds.width}",
            lineWidth <= titleBounds.width + 0.5f,
        )
    }
}
