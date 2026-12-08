package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onRoot
import org.robolectric.util.ReflectionHelpers

/** Runs the draw pass for this frame without a raster; falls back to a screenshot without a display list. */
internal fun ComposeTestRule.drawFrame() {
    val root = onRoot()
    val window = (root.fetchSemanticsNode().root as ViewRootForTest).view.rootView
    if (ReflectionHelpers.callInstanceMethod<Boolean>(window, "canHaveDisplayList")) {
        ReflectionHelpers.callInstanceMethod<Any>(window, "updateDisplayListIfDirty")
    } else {
        root.captureToImage()
    }
}
