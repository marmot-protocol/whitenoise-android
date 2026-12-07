package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.theme.connectedRowBorderPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Retargets and body reveals of the real morph host keep the drawn frame continuous. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SettingsPageMorphRetargetTest {
    @get:Rule val rule = createComposeRule()

    @Test fun backDuringExitPreservesNativePixelsAtReplacementClockZero() =
        assertRetargetContinuous(
            0.2f,
            reverse = true,
        )

    @Test fun backDuringEntryPreservesNativePixelsAtReplacementClockZero() =
        assertRetargetContinuous(
            0.65f,
            reverse = true,
        )

    @Test fun forwardDuringExitPreservesNativePixelsAtReplacementClockZero() =
        assertRetargetContinuous(
            0.2f,
            reverse = false,
        )

    @Test fun forwardDuringEntryPreservesNativePixelsAtReplacementClockZero() {
        assertRetargetContinuous(0.65f, reverse = false)
    }

    @Test fun backAtDockPreservesMeasuredCellsAtReplacementZero() = assertRetargetContinuous(0.4f, reverse = true)

    @Test fun forwardAtDockPreservesMeasuredCellsAtReplacementZero() = assertRetargetContinuous(0.4f, reverse = false)

    @Test fun backBeforeDockPreservesMeasuredCellsAtReplacementZero() = assertRetargetContinuous(0.39f, reverse = true)

    @Test fun forwardAfterDockPreservesMeasuredCellsAtReplacementZero() =
        assertRetargetContinuous(
            0.41f,
            reverse = false,
        )

    @Test fun backLatePreservesMeasuredCellsAtReplacementZero() = assertRetargetContinuous(0.9f, reverse = true)

    @Test fun forwardLatePreservesMeasuredCellsAtReplacementZero() = assertRetargetContinuous(0.9f, reverse = false)

    private fun assertRetargetPixelCoverage(
        before: PixelMap,
        after: PixelMap,
    ) {
        for (y in 0 until before.height) {
            for (x in 0 until before.width) {
                val old = before[x, y]
                val new = after[x, y]
                assertEquals(
                    "opaque contour coverage at replacement ($x,$y)",
                    minOf(old.red, old.green, old.blue),
                    minOf(new.red, new.green, new.blue),
                    0.01f,
                )
            }
        }
    }

    // The real native draw fixture and retarget action share local measured state; pixel comparison is separate.
    @Suppress("LongMethod")
    private fun assertRetargetContinuous(
        interruptedTime: Float,
        reverse: Boolean,
    ) {
        val page = SettingsPageMorph()
        val time = mutableStateOf(1f)
        val route = mutableStateOf("parent")
        lateinit var host: Rect
        val blocks = listOf(Rect(20f, 100f, 340f, 260f), Rect(20f, 300f, 340f, 500f))
        val groups = listOf(Any(), Any())
        val rows = List(2) { List(2) { Any() } }

        fun bounds(): List<Rect> =
            when (route.value) {
                "parent" -> blocks
                "child" -> listOf(Rect(20f, 140f, 340f, 440f))
                else -> listOf(Rect(20f, 80f, 340f, 200f), Rect(20f, 240f, 340f, 560f))
            }

        fun endpoint(
            index: Int,
            rect: Rect,
        ) = SettingsRouteEndpoint(
            groups[index],
            route.value,
            rect,
            RoundRect(rect, 20f, 20f),
            Color.Black,
            Color.White,
            true,
            true,
        )

        fun report() {
            groups.forEach(page::removeDestination)
            bounds().forEachIndexed { index, rect ->
                page.reportDestination(groups[index], endpoint(index, rect))
                page.reportRow(
                    groups[index],
                    rows[index][0],
                    endpoint(index, Rect(rect.left, rect.top, rect.right, rect.center.y)).copy(last = false),
                )
                page.reportRow(
                    groups[index],
                    rows[index][1],
                    endpoint(index, Rect(rect.left, rect.center.y, rect.right, rect.bottom)).copy(first = false),
                )
            }
        }
        rule.setContent {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        host = Rect(0f, 0f, size.width, size.height)
                        report()
                        with(page) { draw(host, time.value, recording = true, backplate = Color.Black) }
                    }.drawWithContent {
                        drawRect(Color.Black)
                        bounds().forEachIndexed { index, rect ->
                            drawPath(
                                connectedRowBorderPath(rect, endpoint(index, rect).corners, true, true, 1f),
                                Color.White,
                                style =
                                    Stroke(1f),
                            )
                            drawLine(
                                Color.White,
                                Offset(rect.left + 0.5f, rect.center.y - 0.5f),
                                Offset(rect.right - 0.5f, rect.center.y - 0.5f),
                                strokeWidth = 1f,
                            )
                            val ink =
                                when (route.value) {
                                    "parent" -> Color.Red
                                    "child" -> Color.Green
                                    else -> Color.Blue
                                }
                            // Distinct opaque marks in both cells expose crop/translation discontinuities.
                            for (y in listOf(rect.top + 28f, rect.center.y + 28f)) {
                                drawRect(
                                    ink,
                                    Offset(70f, y),
                                    Size(37f, 9f),
                                )
                                drawRect(
                                    ink,
                                    Offset(70f, y + 14f),
                                    Size(61f, 7f),
                                )
                            }
                        }
                    },
            )
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            page.begin("parent", true, false, host)
            time.value = 0.99f
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            page.pendingOrigin = blocks.first()
            assertTrue(page.begin("child", true, true, host))
            route.value = "child"
            report()
            assertTrue(page.admitDestination())
            time.value = interruptedTime
        }
        val before = rule.onRoot().captureToImage().toPixelMap()
        assertTrue(
            "fixture must exercise measured connected rows",
            page.renderedContours(interruptedTime).any {
                it.seams.isNotEmpty()
            },
        )
        val beforeGeometry = page.renderedContours(interruptedTime)
        rule.runOnIdle {
            page.pendingOrigin = if (reverse) null else blocks.last()
            val next = if (reverse) "parent" else "other"
            assertTrue(page.begin(next, !reverse, true, host, interruptedTime))
            route.value = next
            report()
            assertTrue(page.admitDestination())
            time.value = 0f
        }
        val after = rule.onRoot().captureToImage().toPixelMap()
        assertEquals("replacement retains the exact drawn geometry", beforeGeometry, page.renderedContours(0f))
        assertRetargetPixelCoverage(before, after)
        rule.runOnIdle { time.value = 1f }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            page.finish()
            assertFalse(page.active)
            assertEquals(0, page.keptPictures)
        }
    }

    @Test fun destinationBodyUsesOnePresenceScheduleAndHeaderStaysFixed() {
        val page = SettingsPageMorph()
        val time = mutableStateOf(1f)
        val child = mutableStateOf(false)
        val body = Rect(16f, 100f, 344f, 300f)
        val viewport = Any()
        val group = Any()
        lateinit var host: Rect
        rule.setContent {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        host = Rect(0f, 0f, size.width, size.height)
                        page.reportViewport(viewport, Rect(0f, body.top, host.right, host.bottom))
                        reportUnoutlinedBody(page, viewport, group, body)
                        with(page) { draw(host, time.value, true, Color.Black) }
                    }.drawWithContent { drawRect(if (child.value) Color.Blue else Color.Red) },
            )
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            page.pendingOrigin = body
            assertTrue(page.begin(true, true, true, host))
            child.value = true
            time.value = 0.4f
        }
        for (fraction in listOf(0.05f, 0.1f, 0.39f, 0.4f, 0.6f, 0.84f, 0.86f)) {
            rule.runOnIdle { time.value = fraction }
            val pixels = rule.onRoot().captureToImage().toPixelMap()
            assertEquals(
                "one incoming body schedule at $fraction",
                if (AppMotionOpenEasing.transform(fraction) >= 0.5f) 1f else 0f,
                pixels[100, 150].blue,
                0.02f,
            )
            assertEquals("fixed live header at $fraction", 1f, pixels[100, 50].blue, 0.01f)
        }
    }

    @Test fun visibleIncomingBodyRevealsOnReverseAtPointSix() = assertInterruptedBodyReveals(0.6f, false, true)

    @Test fun visibleIncomingBodyRevealsOnReverseAtPointEightFour() = assertInterruptedBodyReveals(0.84f, false, true)

    @Test fun visibleIncomingBodyRevealsOnForwardAtPointSix() = assertInterruptedBodyReveals(0.6f, true, true)

    @Test fun visibleIncomingBodyRevealsOnForwardAtPointEightFour() = assertInterruptedBodyReveals(0.84f, true, true)

    @Test fun uncapturedIncomingBodyRevealsOnReverse() = assertInterruptedBodyReveals(0.6f, false, false)

    @Test fun uncapturedIncomingBodyRevealsOnForward() = assertInterruptedBodyReveals(0.84f, true, false)

    private fun assertInterruptedBodyReveals(
        interruption: Float,
        forward: Boolean,
        capture: Boolean,
    ) {
        val page = SettingsPageMorph()
        val time = mutableStateOf(1f)
        val color = mutableStateOf(Color.Red)
        val body = Rect(16f, 100f, 344f, 300f)
        val viewport = Any()
        val group = Any()
        lateinit var host: Rect
        rule.setContent {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        host = Rect(0f, 0f, size.width, size.height)
                        page.reportViewport(viewport, Rect(0f, body.top, host.right, host.bottom))
                        reportUnoutlinedBody(page, viewport, group, body)
                        with(page) { draw(host, time.value, capture, Color.Black) }
                    }.drawWithContent { drawRect(color.value) },
            )
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            page.pendingOrigin = body
            assertTrue(page.begin("child", true, true, host))
            color.value = Color.Blue
            time.value = interruption
        }
        val before = rule.onRoot().captureToImage().toPixelMap()
        assertTrue("incoming body is visible before interruption", before[100, 150].blue > 0.3f)
        rule.runOnIdle {
            page.pendingOrigin = body
            assertTrue(
                "missing outgoing body must not cancel the outline clock",
                page.begin(if (forward) "grandchild" else null, forward, true, host, interruption),
            )
            assertTrue(page.active)
            assertEquals(0, page.keptPictures)
            color.value = Color.Green
            time.value = 0f
        }
        for (fraction in listOf(0f, 0.2f, 0.4f)) {
            rule.runOnIdle { time.value = fraction }
            val pixels = rule.onRoot().captureToImage().toPixelMap()
            assertEquals("live destination body at $fraction", 1f, pixels[100, 150].green, 0.01f)
            assertEquals("fixed header at $fraction", 1f, pixels[100, 50].green, 0.01f)
        }
        if (!capture) rule.runOnIdle { assertFalse(page.hasSettledPicture) }
    }

    @Test fun navigationBeforeNextDrawFreezesPictureAndContoursFromSameFrame() = assertPresentedFrame(false)

    @Test fun changedCaptureInputsDiscardPictureAndUseCurrentNativeGeometry() = assertPresentedFrame(true)

    private fun assertPresentedFrame(changeInputs: Boolean) {
        val page = SettingsPageMorph()
        var inputs = 0
        page.captureInputs = { inputs }
        // No host collector here: the page is at rest on these inputs from the first draw.
        page.restingCaptureInputs = inputs
        val time = mutableStateOf(1f)
        val source = Rect(16f, 100f, 344f, 300f)
        val group = Any()
        lateinit var host: Rect

        fun report(bounds: Rect) {
            page.reportDestination(
                group,
                SettingsRouteEndpoint(
                    group,
                    "parent",
                    bounds,
                    RoundRect(Rect(0f, 0f, bounds.width, bounds.height), 20f, 20f),
                    Color.Black,
                    Color.White,
                    true,
                    true,
                ),
            )
        }
        rule.setContent {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        host = Rect(0f, 0f, size.width, size.height)
                        if (!page.active) report(source)
                        with(page) { draw(host, time.value, true, Color.Black) }
                    }.background(Color.Red),
            )
        }
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            val moved =
                source.translate(
                    Offset(0f, -60f),
                )
            report(moved)
            if (changeInputs) inputs++
            page.pendingOrigin = source
            assertTrue(page.begin("child", true, true, host))
            assertEquals(
                "source outline matches recorded pixels or the uncaptured native fallback",
                if (changeInputs) moved else source,
                page.renderedContours(0f).single().bounds,
            )
            assertEquals(if (changeInputs) 0 else 1, page.keptPictures)
            page.cancel()
            assertEquals(0, page.keptPictures)
            assertFalse(page.hasSettledPicture)
        }
    }
}
