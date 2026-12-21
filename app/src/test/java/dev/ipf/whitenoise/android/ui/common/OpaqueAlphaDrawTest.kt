package dev.ipf.whitenoise.android.ui.common

import android.graphics.Picture
import android.graphics.RectF
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.ui.settings.PresentedFrame
import dev.ipf.whitenoise.android.ui.settings.SettingsContainerColors
import dev.ipf.whitenoise.android.ui.settings.drawContainer
import dev.ipf.whitenoise.android.ui.settings.drawFrozenSettingsBody
import dev.ipf.whitenoise.android.ui.settings.drawSettingsMorphPicture
import dev.ipf.whitenoise.android.ui.settings.outgoingSettingsBodyBackdrop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import android.graphics.Paint as AndroidPaint

/** Proves opaque-backdrop fades skip offscreen saveLayer buffers while keeping rounded-clip edges exact. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class OpaqueAlphaDrawTest {
    /** Verifies pure-black and solid-color opaque fades match saveLayer pixels with zero saveLayer calls. */
    @Test fun drawAtAlphaOverOpaqueMatchesSaveLayerWithoutAllocatingOffscreenLayer() {
        val bounds = Rect(0f, 0f, 120f, 120f)
        val body: DrawScope.() -> Unit = {
            drawRect(Color(0xFF2E7D32), Offset(10f, 10f), Size(70f, 70f))
            drawRect(Color(0x88FF6D00), Offset(40f, 40f), Size(70f, 70f))
            drawCircle(Color(0xCCFFFFFF), radius = 24f, center = Offset(60f, 60f))
        }
        listOf(Color.Black, Color(0xFF171717)).forEach { backdrop ->
            val (referenceBitmap, referenceLayers) =
                render(120, 120) {
                    drawRect(backdrop)
                    drawAtAlpha(bounds, 0.5f, body)
                }
            val (optimizedBitmap, optimizedLayers) =
                render(120, 120) {
                    drawRect(backdrop)
                    drawAtAlphaOverOpaque(bounds, 0.5f, backdrop, body)
                }
            assertEquals(1, referenceLayers)
            assertEquals(0, optimizedLayers)
            assertPixelsMatch(referenceBitmap, optimizedBitmap)
        }
    }

    /** Verifies unspecified, translucent, and zero-alpha inputs keep safe saveLayer or no-op behavior. */
    @Test fun drawAtAlphaOverOpaqueHandlesNonOpaqueAndZeroAlphaSafely() {
        val bounds = Rect(0f, 0f, 64f, 64f)
        val (_, unspecifiedLayers) =
            render(64, 64) {
                drawAtAlphaOverOpaque(bounds, 0.5f, Color.Unspecified) {
                    drawRect(Color.Red, Offset(8f, 8f), Size(32f, 32f))
                }
            }
        val (_, translucentLayers) =
            render(64, 64) {
                drawAtAlphaOverOpaque(bounds, 0.5f, Color(0x80000000)) {
                    drawRect(Color.Red, Offset(8f, 8f), Size(32f, 32f))
                }
            }
        var invoked = false
        val (zeroBitmap, zeroLayers) =
            render(32, 32) {
                drawRect(Color.White)
                drawAtAlphaOverOpaque(Rect(0f, 0f, 32f, 32f), 0f, Color.Black) {
                    invoked = true
                    drawRect(Color.Red)
                }
            }
        assertEquals(1, unspecifiedLayers)
        assertEquals(1, translucentLayers)
        assertFalse(invoked)
        assertEquals(0, zeroLayers)
        assertEquals(Color.White, zeroBitmap.toPixelMap()[16, 16])
    }

    /** Verifies borderless rounded containers keep saveLayer so contrasting edges never double-blend. */
    @Test fun drawContainerMatchesSaveLayerAtContrastingRoundedClipEdge() {
        val shape = RoundRect(Rect(10f, 20f, 110f, 110f), CornerRadius(24f))
        val colors = SettingsContainerColors(backplate = Color(0xFFF3F3F3), fill = Color.White)
        val content: DrawScope.() -> Unit = {
            drawRect(Color.Black, Offset(0f, 10f), Size(120f, 110f))
        }
        val (referenceBitmap, referenceLayers) =
            render(120, 120) {
                drawRect(colors.backplate)
                val clip = Path().apply { addRoundRect(shape) }
                drawPath(clip, colors.fill, alpha = 1f)
                clipPath(clip) { drawAtAlpha(Rect(10f, 20f, 110f, 110f), 0.5f, content) }
            }
        val (actualBitmap, actualLayers) =
            render(120, 120) {
                drawRect(colors.backplate)
                drawContainer(shape, shapeAlpha = 1f, bodyAlpha = 0.5f, colors = colors, content = content)
            }
        assertEquals(1, referenceLayers)
        assertEquals(1, actualLayers)
        assertPixelsMatch(referenceBitmap, actualBitmap, tolerance = 0f)
    }

    /** Verifies card-morph picture replay skips saveLayer at full opacity and keeps it for partial alpha. */
    @Test fun drawSettingsMorphPictureSkipsSaveLayerOnlyAtFullAlpha() {
        val picture =
            Picture().apply {
                val canvas = beginRecording(80, 40)
                canvas.drawColor(android.graphics.Color.BLUE)
                endRecording()
            }
        val card = Rect(0f, 0f, 80f, 40f)
        val bubble = Rect(10f, 10f, 110f, 60f)

        val (_, fullAlphaLayers) =
            render(120, 80) {
                drawSettingsMorphPicture(picture, card, bubble, alpha = 1f)
            }
        val (_, partialAlphaLayers) =
            render(120, 80) {
                drawRect(Color.White)
                drawSettingsMorphPicture(picture, card, bubble, alpha = 0.5f)
            }
        assertEquals(0, fullAlphaLayers)
        assertEquals(1, partialAlphaLayers)
    }

    /** Verifies native page body draws skip saveLayer at full opacity even under a narrow viewport clip. */
    @Test fun drawNativePageSkipsSaveLayerWhenBodyIsFullOpacityUnderNarrowViewport() {
        val body = Rect(0f, 20f, 120f, 120f)
        val narrowLimit = Rect(0f, 20f, 60f, 120f)
        val (_, layers) =
            renderContent(
                width = 120,
                height = 120,
                content = { drawRect(Color.Red) },
            ) {
                drawNativePage(body = body, chrome = true, bodyPresence = 1f, bodyLimit = narrowLimit)
            }
        assertEquals(0, layers)
    }

    /** Verifies outgoingSettingsBodyBackdrop falls back whenever live header or empty bodyCoverage overlaps. */
    @Test fun outgoingSettingsBodyBackdropGuardsLiveHeaderAndBodyOverlap() {
        val hostSize = Size(120f, 120f)
        val bodyCoverage = Path().apply { addRect(Rect(0f, 20f, 120f, 100f)) }
        val headerWithBottomBar =
            Path().apply {
                addRect(Rect(0f, 0f, 120f, 20f))
                addRect(Rect(0f, 100f, 120f, 120f))
            }
        val disjoint = Path().apply { addRect(Rect(10f, 20f, 110f, 95f)) }
        val overlapsBottom = Path().apply { addRect(Rect(10f, 20f, 110f, 115f)) }
        val fullHost = Path().apply { addRect(Rect(0f, 0f, 120f, 120f)) }

        assertEquals(
            Color.Black,
            outgoingSettingsBodyBackdrop(
                false,
                disjoint,
                headerWithBottomBar,
                bodyCoverage,
                20f,
                hostSize,
                Color.Black,
            ),
        )
        assertEquals(
            Color.Unspecified,
            outgoingSettingsBodyBackdrop(
                false,
                overlapsBottom,
                headerWithBottomBar,
                bodyCoverage,
                20f,
                hostSize,
                Color.Black,
            ),
        )
        assertEquals(
            Color.Unspecified,
            outgoingSettingsBodyBackdrop(false, disjoint, fullHost, Path(), 20f, hostSize, Color.Black),
        )
        assertEquals(
            Color.Unspecified,
            outgoingSettingsBodyBackdrop(
                true,
                disjoint,
                headerWithBottomBar,
                bodyCoverage,
                20f,
                hostSize,
                Color.Black,
            ),
        )
    }

    /** Verifies disjoint outgoing fades skip saveLayer while overlapping live content keeps grouped alpha. */
    @Test fun drawFrozenSettingsBodyPreservesOverlappingLiveContentAndSkipsDisjointSaveLayer() {
        val frame = sampleFrozenBodyFrame()
        val (disjointFast, fastLayers) =
            render(120, 120) {
                drawRect(Color.Black)
                drawRect(Color.White, Offset(0f, 0f), Size(120f, 20f))
                drawFrozenSettingsBody(frame, Path(), alpha = 0.5f, clipTop = 20f, opaqueBackplate = Color.Black)
            }
        val (disjointRef, refLayers) =
            render(120, 120) {
                drawRect(Color.Black)
                drawRect(Color.White, Offset(0f, 0f), Size(120f, 20f))
                drawFrozenSettingsBody(frame, Path(), alpha = 0.5f, clipTop = 20f, opaqueBackplate = Color.Unspecified)
            }
        assertEquals(0, fastLayers)
        assertEquals(1, refLayers)
        assertPixelsMatch(disjointRef, disjointFast)
        assertEquals(Color.White, disjointFast.toPixelMap()[60, 10])

        // Overlapping live content inside the outgoing clip keeps live-first order and saveLayer compositing.
        val (overlap, overlapLayers) =
            render(120, 120) {
                drawRect(Color.Black)
                drawRect(Color.Red, Offset(10f, 30f), Size(80f, 60f))
                drawFrozenSettingsBody(frame, Path(), alpha = 0.5f, clipTop = 20f, opaqueBackplate = Color.Unspecified)
            }
        assertEquals(1, overlapLayers)
        // Inside the live red region outside cyan picture ink, saveLayer leaves live red untouched.
        assertEquals(Color.Red, overlap.toPixelMap()[70, 50])
        // Inside the overlap of live red and cyan picture ink at alpha 0.5, both blend cleanly.
        assertTrue(overlap.toPixelMap()[30, 50].red > 0.4f && overlap.toPixelMap()[30, 50].green > 0.4f)
    }

    /** Builds a simple frozen settings body frame with one cyan block inside the body clip. */
    private fun sampleFrozenBodyFrame(): PresentedFrame {
        val bodyPath = Path().apply { addRect(Rect(0f, 20f, 120f, 120f)) }
        val picture =
            Picture().apply {
                val canvas = beginRecording(120, 120)
                val paint = AndroidPaint().apply { color = android.graphics.Color.CYAN }
                canvas.drawRect(10f, 30f, 50f, 70f, paint)
                endRecording()
            }
        return PresentedFrame(
            picture = picture,
            contours = emptyList(),
            body = bodyPath,
            bodyTop = 20f,
            host = Rect(0f, 0f, 120f, 120f),
            inputs = null,
        )
    }

    /** Renders [block] into an offscreen bitmap while counting native Canvas.saveLayer calls. */
    private fun render(
        width: Int,
        height: Int,
        block: DrawScope.() -> Unit,
    ): Pair<ImageBitmap, Int> {
        val bitmap = ImageBitmap(width, height)
        val counting = CountingAndroidCanvas(bitmap.asAndroidBitmap())
        CanvasDrawScope().draw(
            Density(1f),
            LayoutDirection.Ltr,
            Canvas(counting),
            Size(width.toFloat(), height.toFloat()),
            block,
        )
        return bitmap to counting.saveLayerCount
    }

    /** Renders [block] inside a ContentDrawScope while counting native Canvas.saveLayer calls. */
    private fun renderContent(
        width: Int,
        height: Int,
        content: DrawScope.() -> Unit,
        block: ContentDrawScope.() -> Unit,
    ): Pair<ImageBitmap, Int> {
        val bitmap = ImageBitmap(width, height)
        val counting = CountingAndroidCanvas(bitmap.asAndroidBitmap())
        CanvasDrawScope().draw(
            Density(1f),
            LayoutDirection.Ltr,
            Canvas(counting),
            Size(width.toFloat(), height.toFloat()),
        ) {
            val scope =
                object : ContentDrawScope, DrawScope by this {
                    override fun drawContent() = content()
                }
            scope.block()
        }
        return bitmap to counting.saveLayerCount
    }

    /** Asserts every pixel of [actual] matches [expected] within per-channel [tolerance]. */
    private fun assertPixelsMatch(
        expected: ImageBitmap,
        actual: ImageBitmap,
        tolerance: Float = CHANNEL_TOLERANCE,
    ) {
        val e = expected.toPixelMap()
        val a = actual.toPixelMap()
        assertEquals(e.width, a.width)
        assertEquals(e.height, a.height)
        for (y in 0 until e.height) {
            for (x in 0 until e.width) {
                val ep = e[x, y]
                val ap = a[x, y]
                assertTrue(
                    "Pixel ($x,$y) mismatch: expected=$ep actual=$ap",
                    abs(ep.red - ap.red) <= tolerance &&
                        abs(ep.green - ap.green) <= tolerance &&
                        abs(ep.blue - ap.blue) <= tolerance &&
                        abs(ep.alpha - ap.alpha) <= tolerance,
                )
            }
        }
    }

    private class CountingAndroidCanvas(
        bitmap: android.graphics.Bitmap,
    ) : android.graphics.Canvas(bitmap) {
        var saveLayerCount = 0
        private var countingDepth = 0

        private inline fun trackSaveLayer(call: () -> Int): Int {
            if (countingDepth == 0) saveLayerCount++
            countingDepth++
            return try {
                call()
            } finally {
                countingDepth--
            }
        }

        override fun saveLayer(
            bounds: RectF?,
            paint: AndroidPaint?,
        ): Int = trackSaveLayer { super.saveLayer(bounds, paint) }

        @Suppress("DEPRECATION")
        override fun saveLayer(
            bounds: RectF?,
            paint: AndroidPaint?,
            saveFlags: Int,
        ): Int = trackSaveLayer { super.saveLayer(bounds, paint, saveFlags) }

        override fun saveLayer(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            paint: AndroidPaint?,
        ): Int = trackSaveLayer { super.saveLayer(left, top, right, bottom, paint) }

        @Suppress("DEPRECATION", "LongParameterList")
        override fun saveLayer(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            paint: AndroidPaint?,
            saveFlags: Int,
        ): Int = trackSaveLayer { super.saveLayer(left, top, right, bottom, paint, saveFlags) }
    }

    private companion object {
        // 8-bit sRGB rounding across stacked translucent shapes and direct scrim compositing differs by at most 2/255.
        const val CHANNEL_TOLERANCE = 2f / 255f + 0.001f
    }
}
