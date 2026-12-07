package dev.ipf.whitenoise.android.ui.design

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardSafePopupCoverageTest {

    @Test
    fun bottomAnchoredPopupPositionProviderPinsContentToWindowBottom() {
        val offset =
            bottomAnchoredPosition(
                windowSize = IntSize(360, 800),
                popupContentSize = IntSize(360, 240),
            )

        assertEquals(0, offset.x)
        assertEquals(560, offset.y)
    }

    @Test
    fun bottomAnchoredPopupPositionProviderUsesImeShrunkVisibleFrame() {
        // windowSize comes from the host visible display frame, which already
        // excludes the IME under adjustResize; do not subtract IME insets again.
        val offset =
            bottomAnchoredPosition(
                windowSize = IntSize(360, 400),
                popupContentSize = IntSize(360, 240),
            )

        assertEquals(0, offset.x)
        assertEquals(160, offset.y)
    }

    @Test
    fun bottomAnchoredPopupPositionProviderKeepsBottomPinnedWhenContentIsOversized() {
        val offset =
            bottomAnchoredPosition(
                windowSize = IntSize(360, 400),
                popupContentSize = IntSize(360, 520),
            )

        assertEquals(0, offset.x)
        assertEquals(-120, offset.y)
    }

    @Test
    fun bottomAnchoredPopupPositionProviderCentersHorizontallyWhenNarrowerThanWindow() {
        val offset =
            bottomAnchoredPosition(
                windowSize = IntSize(360, 800),
                popupContentSize = IntSize(280, 200),
            )

        assertEquals(40, offset.x)
        assertEquals(600, offset.y)
    }

    /** Bottom anchored position. */
    private fun bottomAnchoredPosition(
        windowSize: IntSize,
        popupContentSize: IntSize,
    ) = BottomAnchoredPopupPositionProvider.calculatePosition(
        anchorBounds = IntRect(0, 0, 0, 0),
        windowSize = windowSize,
        layoutDirection = LayoutDirection.Ltr,
        popupContentSize = popupContentSize,
    )
}
