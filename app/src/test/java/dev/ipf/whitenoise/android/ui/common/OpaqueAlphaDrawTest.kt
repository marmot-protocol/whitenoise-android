package dev.ipf.whitenoise.android.ui.common

import android.graphics.Picture
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.ui.settings.SettingsContainerColors
import dev.ipf.whitenoise.android.ui.settings.drawContainer
import dev.ipf.whitenoise.android.ui.settings.drawSettingsMorphPicture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** Proves opaque-backdrop fade draws avoid offscreen saveLayer buffers while matching saveLayer pixels. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class OpaqueAlphaDrawTest {
    /** Verifies opaque-backdrop fades produce saveLayer-identical pixels with zero saveLayer calls. */
    @Test fun drawAtAlphaOverOpaqueMatchesSaveLayerWithoutAllocatingOffscreenLayer() {
        val backdrop = Color(0xFF171717)
        val bounds = Rect(0f, 0f, 120f, 120f)
        val body: DrawScope.() -> Unit = {
            drawRect(Color(0xFF2E7D32), Offset(10f, 10f), Size(70f, 70f))
            drawRect(Color(0x88FF6D00), Offset(40f, 40f), Size(70f, 70f))
            drawCircle(Color(0xCCFFFFFF), radius = 24f, center = Offset(60f, 60f))
        }

        val (referenceBitmap, referenceLayers) =
            render(120, 120) {
                drawRect(backdrop)
                drawAtAlpha(bounds, 0.45f, body)
            }
        val (optimizedBitmap, optimizedLayers) =
            render(120, 120) {
                drawRect(backdrop)
                drawAtAlphaOverOpaque(bounds, 0.45f, backdrop, body)
            }

        assertEquals(1, referenceLayers)
        assertEquals(0, optimizedLayers)
        assertPixelsMatch(referenceBitmap, optimizedBitmap)
    }

    /** Verifies unspecified and translucent backdrops retain the saveLayer fallback. */
    @Test fun drawAtAlphaOverOpaqueFallsBackToSaveLayerForNonOpaqueBackdrop() {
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
        assertEquals(1, unspecifiedLayers)
        assertEquals(1, translucentLayers)
    }

    /** Verifies borderless Settings containers avoid saveLayer when their fill is opaque. */
    @Test fun drawContainerSkipsSaveLayerWhenFillIsOpaque() {
        val shape = RoundRect(Rect(10f, 20f, 110f, 110f), CornerRadius(16f))
        val colors = SettingsContainerColors(backplate = Color(0xFFF3F3F3), fill = Color.White)
        val (_, layers) =
            render(120, 120) {
                drawRect(colors.backplate)
                drawContainer(shape, shapeAlpha = 1f, bodyAlpha = 0.5f, colors = colors) {
                    drawRect(Color.Blue, Offset(24f, 36f), Size(60f, 40f))
                }
            }
        assertEquals(0, layers)
    }

    /** Verifies top-level surface arrival skips saveLayer once the opaque backplate covers the underlay. */
    @Test fun drawSurfaceArrivalSkipsSaveLayerOnceBackplateCoversUnderlay() {
        val card =
            SurfaceMorphCard(
                bounds = Rect(16f, 60f, 104f, 112f),
                visibleBounds = Rect(16f, 60f, 104f, 112f),
                radius = 12f,
                fill = Color.White,
                outline = Color.Unspecified,
                stroke = 1f,
            )
        val control = ControlMorphSurface(Color.LightGray, Color.DarkGray, 12f, 1f, 1f)
        val geometry = SurfaceMorphGeometry(Rect(80f, 90f, 104f, 114f), card, control)
        val colors = SurfaceMorphColors(backplate = Color(0xFFF3F3F3), edge = Color.Gray)

        val (_, layers) =
            render(120, 120) {
                drawRect(colors.backplate)
                drawSurfaceArrival(
                    landing = geometry,
                    presence = 0.6f,
                    colors = colors,
                    ink = 1f,
                    opaqueBackplate = colors.backplate,
                ) {
                    drawRect(Color.Red, Offset(12f, 12f), Size(30f, 30f))
                    drawRect(Color.Green, Offset(24f, 70f), Size(40f, 24f))
                }
            }
        assertEquals(0, layers)
    }

    /** Verifies card-morph picture replay skips saveLayer at full opacity and over an opaque backdrop. */
    @Test fun drawSettingsMorphPictureSkipsSaveLayerWhenOpaqueOrFullAlpha() {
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
        val (_, opaqueBackdropLayers) =
            render(120, 80) {
                drawRect(Color.White)
                drawSettingsMorphPicture(picture, card, bubble, alpha = 0.5f, backdrop = Color.White)
            }
        assertEquals(0, fullAlphaLayers)
        assertEquals(0, opaqueBackdropLayers)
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

    private fun render(
        width: Int,
        height: Int,
        block: DrawScope.() -> Unit,
    ): Pair<ImageBitmap, Int> {
        val bitmap = ImageBitmap(width, height)
        val counting = CountingSaveLayerCanvas(Canvas(bitmap))
        CanvasDrawScope().draw(
            Density(1f),
            LayoutDirection.Ltr,
            counting,
            Size(width.toFloat(), height.toFloat()),
            block,
        )
        return bitmap to counting.saveLayerCount
    }

    private fun renderContent(
        width: Int,
        height: Int,
        content: DrawScope.() -> Unit,
        block: ContentDrawScope.() -> Unit,
    ): Pair<ImageBitmap, Int> {
        val bitmap = ImageBitmap(width, height)
        val counting = CountingSaveLayerCanvas(Canvas(bitmap))
        CanvasDrawScope().draw(
            Density(1f),
            LayoutDirection.Ltr,
            counting,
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

    private fun assertPixelsMatch(
        expected: ImageBitmap,
        actual: ImageBitmap,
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
                    abs(ep.red - ap.red) <= CHANNEL_TOLERANCE &&
                        abs(ep.green - ap.green) <= CHANNEL_TOLERANCE &&
                        abs(ep.blue - ap.blue) <= CHANNEL_TOLERANCE &&
                        abs(ep.alpha - ap.alpha) <= CHANNEL_TOLERANCE,
                )
            }
        }
    }

    private class CountingSaveLayerCanvas(
        private val delegate: Canvas,
    ) : Canvas by delegate {
        var saveLayerCount = 0

        override fun saveLayer(
            bounds: Rect,
            paint: Paint,
        ) {
            saveLayerCount++
            delegate.saveLayer(bounds, paint)
        }
    }

    private companion object {
        // 8-bit sRGB rounding between saveLayer compositing and direct scrim compositing differs by at most 1/255.
        const val CHANNEL_TOLERANCE = 1f / 255f + 0.001f
    }
}
