package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Layout measurement must not erase a source owner's restored transform before positive constraints arrive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ImageViewerViewportStateTest {
    @get:Rule val rule = createComposeRule()

    /** Restores a zoomed owner before measurement and verifies that an initial zero-size parent does not reset it. */
    @Test
    fun zeroSizedParentPreservesRestoredTransformUntilPositiveMeasurement() {
        var parentSize by mutableIntStateOf(0)
        var scale by mutableFloatStateOf(8f)
        var offset by mutableStateOf(Offset(40f, 20f))
        var writes = 0
        var measured: ViewerViewportGeometry? = null
        rule.setContent {
            Box(Modifier.size(parentSize.dp)) {
                ImageViewerViewport(
                    sourceKey = "restored",
                    imageWidth = 1000,
                    imageHeight = 1000,
                    scale = scale,
                    offset = offset,
                    onScaleChange = {
                        writes++
                        scale = it
                    },
                    onOffsetChange = {
                        writes++
                        offset = it
                    },
                    onChromeToggle = {},
                    onViewportChange = { measured = it },
                ) { imageModifier -> Box(imageModifier) }
            }
        }
        rule.runOnIdle {
            assertEquals(0, writes)
            assertEquals(8f, scale, 0f)
            assertEquals(Offset(40f, 20f), offset)
            assertEquals(0, checkNotNull(measured).width)
            parentSize = 300
        }
        rule.waitForIdle()
        rule.runOnIdle {
            val geometry = checkNotNull(measured)
            assertTrue(writes > 0)
            assertEquals(300, geometry.width)
            assertEquals(300, geometry.height)
            assertEquals(8f, scale, 0f)
            assertEquals(Offset(40f, 20f), offset)
            assertEquals(8f, geometry.scale, 0f)
            assertEquals(Offset(40f, 20f), geometry.offset)
            assertTrue(geometry.sourcePixelScale > 0f)
        }
    }

    /**
     * Replaces the image source while keeping parent measurements, so the new source can use the existing viewport
     * geometry.
     */
    @Test
    fun sourceKeyChangeRetainsTheMeasuredParentViewport() {
        var sourceKey by mutableStateOf("first")
        var scale by mutableFloatStateOf(8f)
        var offset by mutableStateOf(Offset(40f, 20f))
        val dimensions = mutableListOf<IntSize>()
        rule.setContent {
            Box(Modifier.size(300.dp)) {
                ImageViewerViewport(
                    sourceKey = sourceKey,
                    imageWidth = 1000,
                    imageHeight = 1000,
                    scale = scale,
                    offset = offset,
                    onScaleChange = { scale = it },
                    onOffsetChange = { offset = it },
                    onChromeToggle = {},
                    onViewportChange = { dimensions += IntSize(it.width, it.height) },
                ) { imageModifier -> Box(imageModifier) }
            }
        }
        rule.runOnIdle {
            assertEquals(IntSize(300, 300), dimensions.last())
            scale = 8f
            offset = Offset(40f, 20f)
            dimensions.clear()
            sourceKey = "second"
        }
        rule.waitForIdle()
        rule.runOnIdle {
            assertTrue(dimensions.isNotEmpty())
            assertTrue(dimensions.all { it == IntSize(300, 300) })
            assertEquals(8f, scale, 0f)
            assertEquals(Offset(40f, 20f), offset)
        }
    }

    /**
     * Queues pinch moves before owner recomposition and checks that each sample contributes to the resulting
     * scale.
     */
    @Test
    fun batchedPinchAccumulatesEachMoveWithoutAnOwnerRecomposition() {
        var scale by mutableFloatStateOf(1f)
        var offset by mutableStateOf(Offset.Zero)
        val ownerCompositions = AtomicInteger()
        rule.setContent {
            val ownerScale = scale
            val ownerOffset = offset
            SideEffect { ownerCompositions.incrementAndGet() }
            Box(Modifier.size(300.dp)) {
                ImageViewerViewport(
                    sourceKey = "batched-pinch",
                    imageWidth = 1000,
                    imageHeight = 1000,
                    scale = ownerScale,
                    offset = ownerOffset,
                    onScaleChange = { scale = it },
                    onOffsetChange = { offset = it },
                    onChromeToggle = {},
                ) { imageModifier -> Box(imageModifier) }
            }
        }
        rule.waitForIdle()
        val composedBeforeBatch = ownerCompositions.get()
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).performTouchInput {
                injectBatchedPinch(listOf(20f, 30f, 40f, 60f))
            }
            assertEquals(composedBeforeBatch, ownerCompositions.get())
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        rule.runOnIdle {
            assertEquals(6f, scale, 0.001f)
            assertEquals(-150f, offset.x, 0.01f)
            assertEquals(-75f, offset.y, 0.01f)
            assertEquals(180f, 30f * scale + 150f + offset.x, 0.01f)
            assertEquals(165f, 15f * scale + 150f + offset.y, 0.01f)
        }
    }

    /**
     * Injects the initial pointer-down event and checks that it cannot overwrite an already zoomed owner
     * transform.
     */
    @Test
    fun initialDownPreservesZoomedOwnerUntilAPreviousPointerSampleExists() {
        var scale by mutableFloatStateOf(8f)
        var offset by mutableStateOf(Offset(40f, 20f))
        var writes = 0
        rule.setContent {
            Box(Modifier.size(300.dp)) {
                ImageViewerViewport(
                    sourceKey = "zoomed-down",
                    imageWidth = 1000,
                    imageHeight = 1000,
                    scale = scale,
                    offset = offset,
                    onScaleChange = {
                        writes++
                        scale = it
                    },
                    onOffsetChange = {
                        writes++
                        offset = it
                    },
                    onChromeToggle = {},
                ) { imageModifier -> Box(imageModifier) }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { writes = 0 }
        rule.mainClock.autoAdvance = false
        try {
            val node = rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG)
            node.performTouchInput { down(Offset(150f, 150f)) }
            assertEquals(0, writes)
            assertEquals(8f, scale, 0f)
            assertEquals(Offset(40f, 20f), offset)
            node.performTouchInput {
                updatePointerTo(0, Offset(160f, 155f))
                move(delayMillis = 0L)
                up()
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.runOnIdle {
            assertTrue(writes > 0)
            assertEquals(8f, scale, 0f)
            assertEquals(50f, offset.x, 0.01f)
            assertEquals(25f, offset.y, 0.01f)
        }
    }

    @Test
    fun repeatedBatchedPinchesRetainTheOwnerTransformAcrossIdleBoundaries() {
        var scale by mutableFloatStateOf(1f)
        var offset by mutableStateOf(Offset.Zero)
        var geometry: ViewerViewportGeometry? = null
        rule.setContent {
            Box(Modifier.size(300.dp)) {
                ImageViewerViewport(
                    sourceKey = "repeated-batched-pinch",
                    imageWidth = 1000,
                    imageHeight = 1000,
                    scale = scale,
                    offset = offset,
                    onScaleChange = { scale = it },
                    onOffsetChange = { offset = it },
                    onChromeToggle = {},
                    onViewportChange = { geometry = it },
                ) { imageModifier -> Box(imageModifier) }
            }
        }
        rule.waitForIdle()
        for (expected in listOf(4f, 16f, 64f)) {
            rule.mainClock.autoAdvance = false
            try {
                rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).performTouchInput {
                    injectBatchedPinch(listOf(20f, 30f, 40f))
                }
            } finally {
                rule.mainClock.autoAdvance = true
            }
            rule.waitForIdle()
            rule.runOnIdle {
                assertEquals(expected, scale, 0.001f)
                assertEquals(scale, requireNotNull(geometry).scale, 0.001f)
                assertEquals(180f, 30f * scale + 150f + offset.x, 0.01f)
                assertEquals(165f, 15f * scale + 150f + offset.y, 0.01f)
            }
        }
    }

    /** Real double taps preserve their source point, advance to the shared ceiling, and leave Fit available. */
    @Test
    fun doubleTapsZoomFurtherAroundTheirPointWithoutTogglingChrome() {
        var scale by mutableFloatStateOf(1f)
        var offset by mutableStateOf(Offset.Zero)
        var chromeToggles = 0
        rule.setContent {
            Box(Modifier.size(300.dp)) {
                ImageViewerViewport(
                    sourceKey = "double-tap",
                    imageWidth = 1000,
                    imageHeight = 1000,
                    scale = scale,
                    offset = offset,
                    onScaleChange = { scale = it },
                    onOffsetChange = { offset = it },
                    onChromeToggle = { chromeToggles++ },
                ) { imageModifier -> Box(imageModifier) }
            }
        }
        rule.waitForIdle()
        val node = rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG)
        for (expected in listOf(2f, 4f, 8f, 16f, 32f, 64f, 128f, 256f, 512f, 1024f, 1024f)) {
            node.performTouchInput { doubleClick(Offset(225f, 150f)) }
            rule.waitForIdle()
            rule.runOnIdle {
                assertEquals(expected, scale, 0f)
                assertEquals(225f, 75f * scale + 150f + offset.x, 0.1f)
                assertEquals(0f, offset.y, 0.01f)
                assertEquals(0, chromeToggles)
            }
        }
        val label = ApplicationProvider.getApplicationContext<Context>().getString(R.string.media_viewer_fit_image)
        val fit = node.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
        rule.runOnIdle { assertTrue(fit.action()) }
        rule.runOnIdle {
            assertEquals(1f, scale, 0f)
            assertEquals(Offset.Zero, offset)
        }
    }

    /** Double-tap animates smoothly around the tapped point when animations are enabled. */
    @Test
    fun doubleTapAnimatesSmoothlyAroundFocalPointWhenAnimationsEnabled() {
        var scale by mutableFloatStateOf(1f)
        var offset by mutableStateOf(Offset.Zero)
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                Box(Modifier.size(300.dp)) {
                    ImageViewerViewport(
                        sourceKey = "double-tap-animated",
                        imageWidth = 1000,
                        imageHeight = 1000,
                        scale = scale,
                        offset = offset,
                        onScaleChange = { scale = it },
                        onOffsetChange = { offset = it },
                        onChromeToggle = {},
                    ) { imageModifier -> Box(imageModifier) }
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).performTouchInput {
                doubleClick(Offset(225f, 150f))
            }
            rule.mainClock.advanceTimeBy(64)
            rule.runOnIdle {
                assertTrue("mid-animation scale should be intermediate: $scale", scale in 1.05f..1.95f)
                assertEquals("focal point stays anchored mid-zoom", 225f, 75f * scale + 150f + offset.x, 0.25f)
                assertEquals(0f, offset.y, 0.01f)
            }
            rule.mainClock.advanceTimeBy(360)
            rule.runOnIdle {
                assertEquals(2f, scale, 0f)
                assertEquals(225f, 75f * scale + 150f + offset.x, 0.1f)
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Reduced motion snaps double-tap zoom immediately without intermediate frames. */
    @Test
    fun doubleTapSnapsImmediatelyWhenSystemAnimationsDisabled() {
        var scale by mutableFloatStateOf(1f)
        var offset by mutableStateOf(Offset.Zero)
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                Box(Modifier.size(300.dp)) {
                    ImageViewerViewport(
                        sourceKey = "double-tap-reduced-motion",
                        imageWidth = 1000,
                        imageHeight = 1000,
                        scale = scale,
                        offset = offset,
                        onScaleChange = { scale = it },
                        onOffsetChange = { offset = it },
                        onChromeToggle = {},
                    ) { imageModifier -> Box(imageModifier) }
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG).performTouchInput {
                doubleClick(Offset(225f, 150f))
            }
            rule.runOnIdle {
                assertEquals(2f, scale, 0f)
                assertEquals(225f, 75f * scale + 150f + offset.x, 0.1f)
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Starting a pinch mid-double-tap cancels the zoom animation and continues from the live scale. */
    @Test
    fun pinchInterruptsInFlightDoubleTapZoomFromLiveScale() {
        var scale by mutableFloatStateOf(1f)
        var offset by mutableStateOf(Offset.Zero)
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                Box(Modifier.size(300.dp)) {
                    ImageViewerViewport(
                        sourceKey = "double-tap-interrupt",
                        imageWidth = 1000,
                        imageHeight = 1000,
                        scale = scale,
                        offset = offset,
                        onScaleChange = { scale = it },
                        onOffsetChange = { offset = it },
                        onChromeToggle = {},
                    ) { imageModifier -> Box(imageModifier) }
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        try {
            val node = rule.onNodeWithTag(MEDIA_VIEWER_PAGE_GESTURE_TAG)
            node.performTouchInput { doubleClick(Offset(150f, 150f)) }
            rule.mainClock.advanceTimeBy(64)
            val scaleAtInterrupt = rule.runOnIdle { scale }
            assertTrue("expected intermediate scale before pinch: $scaleAtInterrupt", scaleAtInterrupt in 1.05f..1.95f)
            node.performTouchInput { injectBatchedPinch(listOf(20f, 30f)) }
            val expectedAfterPinch = scaleAtInterrupt * 3f
            rule.mainClock.advanceTimeBy(400)
            rule.runOnIdle {
                assertEquals(
                    "cancelled double-tap animation must not overwrite interrupted pinch scale",
                    expectedAfterPinch,
                    scale,
                    0.05f,
                )
            }
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }
}

/** Queues multiple two-pointer moves with no inter-frame delay, then releases both pointers. */
private fun TouchInjectionScope.injectBatchedPinch(spans: List<Float>) {
    down(0, Offset(170f, 165f))
    down(1, Offset(190f, 165f))
    for (span in spans) {
        updatePointerTo(0, Offset(180f - span, 165f))
        updatePointerTo(1, Offset(180f + span, 165f))
        move(delayMillis = 0L)
    }
    up(0)
    up(1)
}
