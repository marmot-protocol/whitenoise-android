package dev.ipf.whitenoise.android.ui

import android.net.Uri
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.StagedPreviewItem
import dev.ipf.whitenoise.android.ui.conversation.media.previewIndexAfterRemoval
import dev.ipf.whitenoise.android.ui.conversation.media.stagedPreviewItems
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the preview-screen ordering model: send order is media first then
 * documents, badge numbers are list positions, and removing an item renumbers
 * the rest by shifting them left.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaPreviewLogicTest {
    private fun uri(n: Int): Uri = Uri.parse("content://test/$n")

    private fun slot(n: Int): PendingMediaSlot = PendingMediaSlot("slot-$n", uri(n))

    @Test
    fun sendOrderIsMediaThenDocumentsInSelectionOrder() {
        val items =
            stagedPreviewItems(
                mediaSlots = listOf(slot(1), slot(2)),
                documentUris = listOf(uri(3)),
            )
        assertEquals(
            listOf<StagedPreviewItem>(
                StagedPreviewItem.Media(slot(1)),
                StagedPreviewItem.Media(slot(2)),
                StagedPreviewItem.Document(uri(3)),
            ),
            items,
        )
    }

    @Test
    fun deselectingAnItemRenumbersTheRemainingOnes() {
        val before = stagedPreviewItems(listOf(slot(1), slot(2), slot(3)), emptyList())
        assertEquals(uri(2), before[1].uri)
        val after = stagedPreviewItems(listOf(slot(1), slot(3)), emptyList())
        // uri(3) held badge 3, and moves up to badge 2 once uri(2) is removed.
        assertEquals(uri(3), after[1].uri)
        assertEquals(2, after.size)
    }

    @Test
    fun removalKeepsThePreviewCursorOnAValidNeighbour() {
        // removed, current, remaining -> expected
        val cases =
            listOf(
                "removing before the cursor shifts it left" to listOf(0, 2, 3, 1),
                "removing the cursor item keeps its slot" to listOf(1, 1, 3, 1),
                "removing the last item clamps to the new end" to listOf(2, 2, 2, 1),
                "removing after the cursor leaves it in place" to listOf(2, 0, 2, 0),
                "emptying the list resets the cursor" to listOf(0, 0, 0, 0),
            )
        for ((label, case) in cases) {
            val (removed, current, remaining, expected) = case
            assertEquals(label, expected, previewIndexAfterRemoval(removed, current, remaining))
        }
    }
}
