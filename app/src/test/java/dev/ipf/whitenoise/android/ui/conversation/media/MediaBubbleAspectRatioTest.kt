package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMediaTileShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaBubbleAspectRatioTest {
    @Test
    fun metadataDimensionsOwnTheInitialGeometry() {
        assertEquals(1.5f, initialMediaBubbleAspectRatio(dim = "1200x800") ?: error("expected metadata ratio"), 0f)
    }

    @Test
    fun missingGeometryUsesTheSameFixedFallbackRegardlessOfPixelCacheState() {
        assertNull(initialMediaBubbleAspectRatio(dim = null))
        assertNull(initialMediaBubbleAspectRatio(dim = "invalid"))
    }

    @Test
    fun mediaInsideABubbleKeepsItsOwnRoundedCorners() {
        assertEquals(RoundedCornerShape(10.dp), ConversationMediaTileShape)
    }

    /** Landscape fills 256 dp width; portrait keeps 256 dp height and a readable min width. */
    @Test
    fun singleMediaFrameFollowsThePrototypeExtents() {
        assertEquals(256f to 256f, singleMediaSizeDp(ratio = 1.5f))
        assertEquals(192f to 256f, singleMediaSizeDp(ratio = 0.75f))
        assertEquals(144f to 256f, singleMediaSizeDp(ratio = 9f / 20f))
        assertEquals(256f to 256f, singleMediaSizeDp(ratio = null))
    }

    /** Sources smaller than the frame render at 192 dp instead of being blown up to it. */
    @Test
    fun smallSourcesDisplayAtTheReducedExtent() {
        assertEquals(192f to 192f, singleMediaSizeDp(ratio = 1f, sourceShortSidePx = 120))
        assertEquals(256f to 256f, singleMediaSizeDp(ratio = 1f, sourceShortSidePx = 1200))
        assertEquals(minOf(320, 180), sourceShortSideFromDim("320x180"))
        assertNull(sourceShortSideFromDim("0x180"))
    }

    @Test
    fun onlyCaptionedPortraitMediaUsesStandardWidth() {
        assertTrue(shouldExpandCaptionedPortrait(hasCaption = true, dim = "600x1200"))
        assertFalse(shouldExpandCaptionedPortrait(hasCaption = false, dim = "600x1200"))
        assertFalse(shouldExpandCaptionedPortrait(hasCaption = true, dim = "1200x1200"))
        assertFalse(shouldExpandCaptionedPortrait(hasCaption = true, dim = "1200x600"))
        assertFalse(shouldExpandCaptionedPortrait(hasCaption = true, dim = null))
        assertFalse(shouldExpandCaptionedPortrait(hasCaption = true, dim = "invalid"))
    }
}
