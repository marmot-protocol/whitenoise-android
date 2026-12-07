package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.LayerOutsets
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * The strip mask and the backdrop scrim must paint the same image as the full-viewport offscreen mask they replace.
 *
 * Each case renders identical content three times over one opaque background, varying only the fade, and compares
 * every pixel of the whole frame, including the gutters beside the viewport that the scroll shadow outset reaches.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w320dp-h480dp-mdpi")
class VerticalEdgeFadeEquivalenceTest {
    @get:Rule val rule = createComposeRule()
    private val fade = mutableStateOf<Fade?>(null)

    @Test
    fun lightBothEdges() = assertEquivalent(Color.White, top = 28.dp, bottom = 28.dp)

    @Test
    fun darkTopOnly() = assertEquivalent(Color(0xFF121316), top = 28.dp, bottom = 0.dp)

    @Test
    fun amoledBottomOnly() = assertEquivalent(Color.Black, top = 0.dp, bottom = 28.dp)

    @Test
    fun fractionalBandsMidAnimation() = assertEquivalent(Color(0xFFF7F3EE), top = 13.37.dp, bottom = 7.6.dp)

    @Test
    fun composerOverlapBand() = assertEquivalent(Color.White, top = 28.dp, bottom = 96.dp, maxBandFraction = 1f)

    @Test
    fun bottomInsetUnderChrome() = assertEquivalent(Color(0xFF1B1B1F), top = 28.dp, bottom = 40.dp, inset = 72.dp)

    @Test
    fun cappedBandsOnShortViewport() =
        assertEquivalent(Color.White, top = 90.dp, bottom = 90.dp, maxBandFraction = MAX_VIEWPORT_FADE_FRACTION)

    @Test
    fun overlappingBandsShareTheHeight() = assertEquivalent(Color.Black, top = 300.dp, bottom = 300.dp)

    // 12dp is 29.25px here and the gutter lays out as 29px; the bands must stop there, short of the neighbouring pane.
    @Test
    @Config(qualifiers = "w320dp-h480dp-390dpi")
    fun scrimStopsAtTheRoundedGutterBesideAPane() =
        assertEquivalent(Color.White, top = 28.dp, bottom = 28.dp, besidePane = true)

    private fun assertEquivalent(
        background: Color,
        top: Dp,
        bottom: Dp,
        inset: Dp = 0.dp,
        maxBandFraction: Float = MAX_VIEWPORT_FADE_FRACTION,
        besidePane: Boolean = false,
    ) {
        rule.setContent {
            Row(Modifier.fillMaxSize().background(background).testTag(FRAME)) {
                if (besidePane) Box(Modifier.fillMaxHeight().width(1.dp).background(Color.Black))
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    val current = fade.value ?: return@Box
                    Content(
                        Modifier
                            .padding(horizontal = GUTTER, vertical = 40.dp)
                            .fillMaxSize()
                            .then(current.modifier(top, bottom, inset, maxBandFraction, background)),
                    )
                }
            }
        }
        val legacy = capture(Fade.Legacy)
        val failures =
            listOf(Fade.Strip, Fade.Scrim).mapNotNull { candidate ->
                worstDifference(legacy, capture(candidate))
                    .takeIf { it.delta > TOLERANCE }
                    ?.let { "$candidate differs from the full-viewport mask by $it" }
            }
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    private fun capture(variant: Fade): PixelMap {
        rule.runOnIdle { fade.value = variant }
        rule.waitForIdle()
        return rule.onNodeWithTag(FRAME).captureToImage().toPixelMap()
    }

    private fun worstDifference(
        expected: PixelMap,
        actual: PixelMap,
    ): Difference {
        var worst = Difference(0, 0, 0, Color.Unspecified, Color.Unspecified)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                val a = expected[x, y]
                val b = actual[x, y]
                val delta = maxOf(channel(a.red, b.red), channel(a.green, b.green), channel(a.blue, b.blue))
                if (delta > worst.delta) worst = Difference(delta, x, y, a, b)
            }
        }
        return worst
    }

    private data class Difference(
        val delta: Int,
        val x: Int,
        val y: Int,
        val expected: Color,
        val actual: Color,
    ) {
        override fun toString() = "$delta/255 at ($x, $y): expected $expected, got $actual"
    }

    private fun channel(
        a: Float,
        b: Float,
    ): Int = (abs(a - b) * 255f + 0.5f).toInt()

    /** Opaque and translucent rows, shapes and a full-bleed stripe, some reaching into the side gutters. */
    @androidx.compose.runtime.Composable
    private fun Content(modifier: Modifier) {
        Column(modifier) {
            repeat(ROWS) { index ->
                Box(Modifier.fillMaxWidth().height(36.dp)) {
                    Box(
                        Modifier
                            .offset(x = if (index % 5 == 0) (-GUTTER) else 0.dp)
                            .size(width = (120 + index * 9 % 140).dp, height = 30.dp)
                            .background(ROW_COLORS[index % ROW_COLORS.size], RoundedCornerShape(12.dp)),
                    )
                    if (index % 3 == 0) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .background(Brush.horizontalGradient(listOf(Color.Magenta, Color.Cyan))),
                        )
                    }
                }
            }
        }
    }

    private enum class Fade {
        Legacy,
        Strip,
        Scrim,
        ;

        fun modifier(
            top: Dp,
            bottom: Dp,
            inset: Dp,
            maxBandFraction: Float,
            background: Color,
        ): Modifier =
            when (this) {
                Legacy -> Modifier.legacyEdgeFade(top, bottom, inset, maxBandFraction)
                Strip -> Modifier.verticalEdgeFade({ top }, { bottom }, { inset }, maxBandFraction)
                Scrim ->
                    Modifier.verticalEdgeFade(
                        topFade = { top },
                        bottomFade = { bottom },
                        bottomInset = { inset },
                        maxBandFraction = maxBandFraction,
                        backdrop = { background },
                        backdropReach = GUTTER,
                    )
            }
    }

    private companion object {
        const val FRAME = "edge_fade_frame"
        const val ROWS = 14

        // Gradient rounding differs by one step between masking and painting over; anything larger is a real change.
        const val TOLERANCE = 2
        val GUTTER = 12.dp
        val ROW_COLORS =
            listOf(Color(0xFF3F51B5), Color(0x99E91E63), Color(0xFF4CAF50), Color(0x66000000), Color(0xFFFFC107))
    }
}

/** The full-viewport offscreen mask that shipped before the strip mask, the reference the new paths must match. */
private fun Modifier.legacyEdgeFade(
    top: Dp,
    bottom: Dp,
    inset: Dp,
    maxBandFraction: Float,
): Modifier =
    graphicsLayer {
        outsets = LayerOutsets(left = 30.dp, right = 30.dp)
        compositingStrategy = CompositingStrategy.Offscreen
    }.drawWithCache {
        val stops = verticalEdgeFadeStops(size.height, top.toPx(), bottom.toPx(), inset.toPx(), maxBandFraction)
        val brush = stops?.let { Brush.verticalGradient(colorStops = it.toTypedArray()) }
        onDrawWithContent {
            drawContent()
            brush?.let {
                val outset = 30.dp.toPx()
                val area = Size(size.width + 2 * outset, size.height)
                drawRect(it, Offset(-outset, 0f), area, blendMode = BlendMode.DstIn)
            }
        }
    }
