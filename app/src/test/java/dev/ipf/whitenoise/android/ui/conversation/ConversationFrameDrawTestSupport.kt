package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onRoot
import org.robolectric.util.ReflectionHelpers

/**
 * Runs the window's draw pass for the current frame: every invalidated view and Compose layer records its display list
 * through the production Canvas, so draw-time writes happen exactly as they do under `captureToImage`. Robolectric's
 * hardware screenshot records the same display lists and then rasterizes the whole window into a new bitmap; frame
 * loops that only need the draw pass skip that raster. Without a display list it falls back to the screenshot.
 */
internal fun ComposeTestRule.drawFrame() {
    val root = onRoot()
    val window = (root.fetchSemanticsNode().root as ViewRootForTest).view.rootView
    if (ReflectionHelpers.callInstanceMethod<Boolean>(window, "canHaveDisplayList")) {
        ReflectionHelpers.callInstanceMethod<Any>(window, "updateDisplayListIfDirty")
    } else {
        root.captureToImage()
    }
}
