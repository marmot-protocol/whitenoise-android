package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageBubbleLayoutTest {
    @Test
    fun bubbleColumnLeavesAFixedOppositeGutter() {
        assertEquals(
            352.dp,
            messageBubbleColumnMaxWidth(
                containerWidth = 400.dp,
                selectionGutterWidth = 0.dp,
                senderAvatarSlotWidth = 0.dp,
            ),
        )
        assertEquals(
            312.dp,
            messageBubbleColumnMaxWidth(
                containerWidth = 400.dp,
                selectionGutterWidth = 0.dp,
                senderAvatarSlotWidth = 40.dp,
            ),
        )
        assertEquals(
            312.dp,
            messageBubbleColumnMaxWidth(
                containerWidth = 400.dp,
                selectionGutterWidth = 40.dp,
                senderAvatarSlotWidth = 40.dp,
            ),
        )
        assertEquals(
            212.dp,
            messageBubbleColumnMaxWidth(
                containerWidth = 300.dp,
                selectionGutterWidth = 40.dp,
                senderAvatarSlotWidth = 40.dp,
            ),
        )
    }

    /** The column narrows with rows under 608dp and stays at the 560dp cap from there up, with or without a photo. */
    @Test
    fun bubbleColumnStopsAtTheReadingWidthInWidePanes() {
        assertEquals(
            MessageBubbleMaxWidth,
            messageBubbleColumnMaxWidth(
                containerWidth = 859.dp,
                selectionGutterWidth = 0.dp,
                senderAvatarSlotWidth = 40.dp,
            ),
        )
        assertEquals(
            MessageBubbleMaxWidth,
            messageBubbleColumnMaxWidth(
                containerWidth = 608.dp,
                selectionGutterWidth = 0.dp,
                senderAvatarSlotWidth = 0.dp,
            ),
        )
        assertEquals(
            559.dp,
            messageBubbleColumnMaxWidth(
                containerWidth = 607.dp,
                selectionGutterWidth = 0.dp,
                senderAvatarSlotWidth = 0.dp,
            ),
        )
    }

    @Test
    fun fileCardsUseTheAvailableBubbleWidth() {
        assertEquals(
            392.dp,
            messageBubbleColumnMinWidth(
                hasGeneralFileCard = true,
                maxWidth = 392.dp,
            ),
        )
        assertEquals(
            312.dp,
            messageBubbleColumnMinWidth(
                hasGeneralFileCard = true,
                maxWidth = 312.dp,
            ),
        )
        assertEquals(
            132.dp,
            messageBubbleColumnMinWidth(
                hasGeneralFileCard = true,
                maxWidth = 132.dp,
            ),
        )
        assertEquals(
            androidx.compose.ui.unit.Dp.Unspecified,
            messageBubbleColumnMinWidth(
                hasGeneralFileCard = false,
                maxWidth = 392.dp,
            ),
        )
    }
}
