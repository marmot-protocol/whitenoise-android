package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.ui.conversation.LocalConversationMotionEnabled
import dev.ipf.whitenoise.android.ui.conversation.PlaybackDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real window admission and thumbnail lookup budgets, independent of pixel golden rendering. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h640dp-mdpi")
class MediaViewerWindowAdmissionTest {
    @get:Rule val composeRule = createComposeRule()

    /** The real dialog delegates motion to its content without changing its host window. */
    @Test
    @Suppress("LongMethod") // One real window lifecycle verifies content-owned motion and host isolation.
    fun thumbnailTravelDisablesTheDialogsAdditionalPlatformAnimation() {
        var dialogDim: Float? = null
        var hostAnimation: Int? = null
        var dialogAnimation: Int? = null
        var currentHostAnimation: Int? = null
        val registry = MediaViewerThumbnailRegistry()
        val id = ConversationMediaViewerAttachmentId("dialog-admission", 0)
        composeRule.setContent {
            val hostView = LocalView.current
            val activity =
                generateSequence(hostView.context) { (it as? android.content.ContextWrapper)?.baseContext }
                    .filterIsInstance<android.app.Activity>()
                    .first()
            SideEffect { if (hostAnimation == null) hostAnimation = activity.window.attributes.windowAnimations }
            var shown by remember { mutableStateOf(false) }
            CompositionLocalProvider(LocalConversationMotionEnabled provides true) {
                WhiteNoiseTheme {
                    MediaViewerThumbnailHost(registry) {
                        Box(
                            Modifier
                                .size(40.dp)
                                .testTag("window-motion-source")
                                .clickable { shown = true }
                                .mediaViewerThumbnail(id.messageIdHex, id.attachmentIndex, 7uL)
                                .background(Color.Red),
                        )
                    }
                    if (shown) {
                        PlaybackDialog(
                            onDismissRequest = { shown = false },
                            properties =
                                DialogProperties(
                                    usePlatformDefaultWidth = false,
                                    decorFitsSystemWindows = false,
                                ),
                        ) {
                            val view = LocalView.current
                            MediaViewerMotion(
                                registry = registry,
                                opening = id,
                                selected = id,
                                closing = false,
                                onClosed = {},
                                attachmentAspectRatio = 1f,
                            ) {
                                Box(it.fillMaxSize())
                            }
                            SideEffect {
                                val attributes = (view.parent as DialogWindowProvider).window.attributes
                                dialogAnimation = attributes.windowAnimations
                                dialogDim = attributes.dimAmount
                                currentHostAnimation = activity.window.attributes.windowAnimations
                            }
                        }
                    }
                }
            }
        }
        flushInitialNativeDraw()
        composeRule.runOnIdle { assertNotNull(registry.find(id)) }
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag("window-motion-source").performClick()
            composeRule.submitMediaViewerDialogFrame()
            composeRule.runOnIdle {
                assertEquals(0, checkNotNull(dialogAnimation))
                assertEquals(0f, checkNotNull(dialogDim), 0f)
                assertEquals(hostAnimation, currentHostAnimation)
            }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Resolving one animation frame must not traverse layout once per bounds/corner property. */
    @Test
    fun thumbnailResolutionMeasuresOnceAndNeverCachesAcrossLookups() {
        lateinit var layer: GraphicsLayer
        composeRule.setContent {
            val ownedLayer = rememberGraphicsLayer()
            SideEffect { layer = ownedLayer }
        }
        composeRule.runOnIdle {
            val registry = MediaViewerThumbnailRegistry()
            val id = ConversationMediaViewerAttachmentId("geometry-budget", 0)
            var bounds = Rect(10f, 20f, 110f, 80f)
            val corners = MediaThumbnailCorners(8f, 0f, 8f, 0f)
            var geometryReads = 0
            val thumbnail =
                MediaViewerThumbnailRegistry.Thumbnail(layer, 7uL) {
                    geometryReads++
                    bounds to corners
                }
            thumbnail.ready = true
            registry.register(id, thumbnail)

            val first = checkNotNull(registry.resolve(id))
            assertEquals(1, geometryReads)
            assertEquals(bounds, first.bounds)
            assertEquals(corners, first.corners)
            assertEquals(1, geometryReads)

            bounds = Rect(30f, 40f, 130f, 100f)
            assertEquals(bounds, checkNotNull(registry.resolve(id)).bounds)
            assertEquals(2, geometryReads)
            bounds = Rect.Zero
            assertNull(registry.resolve(id))
            assertEquals(3, geometryReads)
            registry.remove(id, thumbnail)
            assertNull(registry.resolve(id))
            assertEquals(3, geometryReads)
        }
    }

    /** Settled frames have no source-measurement budget; active frames must still resolve current eligibility. */
    @Test
    fun settledAndDisabledViewerBodiesNeverProbeThumbnailGeometry() {
        var reads = 0
        val available = {
            reads++
            true
        }
        assertEquals(1f, mediaViewerContentAlpha(false, 0.5f, available), 0f)
        assertEquals(1f, mediaViewerContentAlpha(true, 1f, available), 0f)
        assertEquals(0, reads)
        assertEquals(0f, mediaViewerContentAlpha(true, 0.5f, available), 0f)
        assertEquals(1, reads)
        assertEquals(1f, mediaViewerContentAlpha(true, 0.5f) { false }, 0f)
    }

    /** Samples both directions for aspect-matched photo travel to verify one unblended owner per frame. */
    @Test
    fun photoTravelDrawsExactlyOneImageThroughTheHandoff() {
        val registry = MediaViewerThumbnailRegistry()
        val attachment = ConversationMediaViewerAttachmentId("drawn-photo", 0)
        var open by mutableStateOf(false)
        var closing by mutableStateOf(false)
        var dismissCount = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalConversationMotionEnabled provides true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    MediaViewerThumbnailHost(registry) {
                        Box(
                            Modifier
                                .size(96.dp, 72.dp)
                                .mediaViewerThumbnail(attachment.messageIdHex, 0, 0uL)
                                .background(Color.Red),
                        )
                    }
                    if (open) {
                        Box(Modifier.fillMaxSize().background(Color.Black)) {
                            MediaViewerMotion(
                                registry = registry,
                                opening = attachment,
                                selected = attachment,
                                closing = closing,
                                onClosed = { dismissCount++ },
                                attachmentAspectRatio = 4f / 3f,
                            ) { modifier ->
                                Box(Modifier.fillMaxSize().then(modifier).background(Color.Green))
                            }
                        }
                    }
                }
            }
        }
        flushInitialNativeDraw()
        assertNotNull(registry.find(attachment))
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.runOnIdle { open = true }
            flushQueuedComposition()
            assertEquals(Color.Red, opaquePhotoOwner())
            val opening = samplePhotoHandoff()
            assertTrue(Color.Red in opening)
            assertEquals(Color.Green, opening.last())

            composeRule.runOnIdle { closing = true }
            flushQueuedComposition()
            val returning = samplePhotoHandoff()
            assertTrue(Color.Red in returning)
            assertEquals(Color.Red, returning.last())
            composeRule.runOnIdle { assertEquals(1, dismissCount) }
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Thumbnail-less opens keep platform enter animations until closing claims fallback fade exit. */
    @Test
    fun thumbnailLessOpenKeepsPlatformAnimationUntilClose() {
        var dialogAnimation: Int? = null
        var closing by mutableStateOf(false)
        val id = ConversationMediaViewerAttachmentId("no-thumb-open", 0)
        composeRule.setContent {
            CompositionLocalProvider(LocalConversationMotionEnabled provides true) {
                WhiteNoiseTheme {
                    PlaybackDialog(
                        onDismissRequest = {},
                        properties =
                            DialogProperties(
                                usePlatformDefaultWidth = false,
                                decorFitsSystemWindows = false,
                            ),
                    ) {
                        val view = LocalView.current
                        MediaViewerMotion(
                            registry = null,
                            opening = id,
                            selected = id,
                            closing = closing,
                            onClosed = {},
                            attachmentAspectRatio = 1f,
                        ) { Box(it.fillMaxSize()) }
                        SideEffect {
                            dialogAnimation =
                                (view.parent as DialogWindowProvider).window.attributes.windowAnimations
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertTrue("Thumbnail-less open must keep platform animation", checkNotNull(dialogAnimation) != 0)
        composeRule.runOnIdle { closing = true }
        composeRule.waitForIdle()
        assertEquals("Closing must disable duplicate platform exit animation", 0, checkNotNull(dialogAnimation))
    }

    /** Toggling allowMotion while closing is in flight must invoke onClosed exactly once. */
    @Test
    fun togglingAllowMotionMidCloseInvokesOnClosedOnce() {
        val registry = MediaViewerThumbnailRegistry()
        val id = ConversationMediaViewerAttachmentId("toggle-motion-close", 0)
        var closing by mutableStateOf(false)
        var allowMotion by mutableStateOf(true)
        var closedCount = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalConversationMotionEnabled provides true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    MediaViewerThumbnailHost(registry) {
                        Box(
                            Modifier
                                .size(72.dp)
                                .mediaViewerThumbnail(id.messageIdHex, 0, 0uL)
                                .background(Color.Red),
                        )
                    }
                    MediaViewerMotion(
                        registry = registry,
                        opening = id,
                        selected = id,
                        closing = closing,
                        onClosed = { closedCount++ },
                        allowMotion = allowMotion,
                        attachmentAspectRatio = 4f / 3f,
                    ) { Box(Modifier.fillMaxSize().then(it).background(Color.Green)) }
                }
            }
        }
        flushInitialNativeDraw()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.runOnIdle { closing = true }
            flushQueuedComposition()
            composeRule.mainClock.advanceTimeBy(64)
            composeRule.runOnIdle { allowMotion = false }
            flushQueuedComposition()
            composeRule.mainClock.advanceTimeBy(400)
            composeRule.waitForIdle()
            assertEquals("onClosed must fire exactly once across mid-close motion toggle", 1, closedCount)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Losing the return thumbnail mid-close keeps drawing the shrinking copy instead of snapping fullscreen. */
    @Test
    fun midCloseSourceLossKeepsShrinkingCopyWithoutSnappingBackFullscreen() {
        val registry = MediaViewerThumbnailRegistry()
        val id = ConversationMediaViewerAttachmentId("lost-mid-close", 0)
        var keepSource by mutableStateOf(true)
        var closing by mutableStateOf(false)
        var closedCount = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalConversationMotionEnabled provides true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    MediaViewerThumbnailHost(registry) {
                        if (keepSource) {
                            Box(
                                Modifier
                                    .size(72.dp)
                                    .mediaViewerThumbnail(id.messageIdHex, 0, 0uL)
                                    .background(Color.Red),
                            )
                        }
                    }
                    MediaViewerMotion(
                        registry = registry,
                        opening = id,
                        selected = id,
                        closing = closing,
                        onClosed = { closedCount++ },
                        attachmentAspectRatio = 4f / 3f,
                    ) { Box(Modifier.fillMaxSize().then(it).background(Color.Green)) }
                }
            }
        }
        flushInitialNativeDraw()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.runOnIdle { closing = true }
            flushQueuedComposition()
            composeRule.mainClock.advanceTimeBy(64)
            composeRule.waitForIdle()
            assertEquals("Active close draws the traveling crop", Color.Red, opaquePhotoOwner())
            composeRule.runOnIdle { keepSource = false }
            flushQueuedComposition()
            composeRule.mainClock.advanceTimeBy(48)
            composeRule.waitForIdle()
            val pixels = composeRule.onRoot().captureToImage().toPixelMap()
            var hasFullscreenGreen = false
            for (y in 0 until pixels.height step 8) {
                for (x in 0 until pixels.width step 8) {
                    val p = pixels[x, y]
                    if (p.green > 0.2f && p.red < 0.1f) hasFullscreenGreen = true
                }
            }
            assertTrue("Mid-close source loss must not snap back to fullscreen body", !hasFullscreenGreen)
            composeRule.mainClock.advanceTimeBy(400)
            composeRule.waitForIdle()
            assertEquals(1, closedCount)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun samplePhotoHandoff(): List<Color> =
        List(22) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            opaquePhotoOwner()
        }

    private fun opaquePhotoOwner(): Color {
        val pixels = composeRule.onRoot().captureToImage().toPixelMap()
        var hasCrop = false
        var hasPager = false
        var hasOpaqueImageInk = false
        for (y in 0 until pixels.height step 8) {
            for (x in 0 until pixels.width step 8) {
                val pixel = pixels[x, y]
                if (pixel.blue < .1f) {
                    hasCrop = hasCrop || pixel.red > .1f
                    hasPager = hasPager || pixel.green > .1f
                    hasOpaqueImageInk = hasOpaqueImageInk || pixel == Color.Red || pixel == Color.Green
                }
            }
        }
        assertTrue("One image must paint each frame", hasCrop xor hasPager)
        assertTrue("The image must stay opaque", hasOpaqueImageInk)
        return if (hasCrop) Color.Red else Color.Green
    }

    /** Robolectric may compose/layout without drawing until a screenshot is requested. The
     * production registry deliberately becomes ready only after actual content was drawn. */
    private fun flushInitialNativeDraw() {
        composeRule.mainClock.advanceTimeBy(64)
        composeRule.waitForIdle()
        composeRule.onRoot().captureToImage()
        // Parent canvas registration and first-draw readiness can enqueue another composition.
        flushQueuedComposition()
        composeRule.onRoot().captureToImage()
    }

    /** Publish pending state invalidations before delivering their recomposition frame. With a
     * paused clock, advancing first can miss the newly scheduled frame entirely. */
    private fun flushQueuedComposition() {
        composeRule.runOnUiThread { Snapshot.sendApplyNotifications() }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }
}
