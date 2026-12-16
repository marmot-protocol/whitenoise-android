package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Guards #5354 performance invariants for [MessageSenderNameHeader]:
 * - short single-line names never run wrapped-height intrinsic probes,
 * - dropped photos stay uncomposed even inside reply bubbles using `IntrinsicSize.Max`,
 * - flipping placement neither recomposes the surrounding bubble nor changes header height.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class MessageSenderNameHeaderPerfTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun shortNameFastPathSkipsWrappedHeightIntrinsicProbes() {
        val photo = RecordingMeasurable(maxWidthPx = 16, lineHeightPx = 16, wrappedLinesAt = { 1 })
        val name = RecordingMeasurable(maxWidthPx = 80, lineHeightPx = 16, wrappedLinesAt = { 1 })
        var placement: Boolean? = null
        val policy =
            senderNameWithInlinePhotoMeasurePolicy(
                photoSize = 16.dp,
                singleLineCandidate = true,
                onPhotoPlacement = { placement = it },
            )
        val scope = FakeMeasureScope()
        val result = with(policy) { scope.measure(listOf(photo, name), Constraints(maxWidth = 240)) }
        result.placeChildren()

        assertEquals(true, placement)
        assertEquals("short single-line names must skip minIntrinsicHeight probes", 0, name.minIntrinsicHeightCalls)
        assertEquals(1, name.maxIntrinsicWidthCalls)
        assertEquals(1, name.measureCalls)
        assertEquals(1, photo.measureCalls)
    }

    @Test
    fun wrappingNameDroppingPhotoSkipsPhotoMeasureAndReusesFullWidthMeasure() {
        val photo = RecordingMeasurable(maxWidthPx = 16, lineHeightPx = 16, wrappedLinesAt = { 1 })
        // Fits on 1 line at 200px, wraps to 2 lines at 180px (when photo inset is subtracted).
        val name =
            RecordingMeasurable(
                maxWidthPx = 195,
                lineHeightPx = 16,
                wrappedLinesAt = { width -> if (width >= 195) 1 else 2 },
            )
        var placement: Boolean? = null
        val policy =
            senderNameWithInlinePhotoMeasurePolicy(
                photoSize = 16.dp,
                singleLineCandidate = true,
                onPhotoPlacement = { placement = it },
            )
        val scope = FakeMeasureScope()
        val result = with(policy) { scope.measure(listOf(photo, name), Constraints(maxWidth = 200)) }
        result.placeChildren()

        assertEquals(false, placement)
        assertEquals("dropped photo must not be measured", 0, photo.measureCalls)
        assertEquals("dropped wrapping name must be measured once", 1, name.measureCalls)
        assertEquals(16, result.height)
    }

    @Test
    fun wrappedNameWithSameHeightMeasuresNameOnceAndKeepsPhotoVisible() {
        val photo = RecordingMeasurable(maxWidthPx = 16, lineHeightPx = 16, wrappedLinesAt = { 1 })
        // Wraps to 2 lines both at full width (140px) and with photo inset (120px).
        val name =
            RecordingMeasurable(
                maxWidthPx = 180,
                lineHeightPx = 16,
                wrappedLinesAt = { width -> if (width >= 180) 1 else 2 },
            )
        var placement: Boolean? = null
        val policy =
            senderNameWithInlinePhotoMeasurePolicy(
                photoSize = 16.dp,
                singleLineCandidate = true,
                onPhotoPlacement = { placement = it },
            )
        val scope = FakeMeasureScope()
        val result = with(policy) { scope.measure(listOf(photo, name), Constraints(maxWidth = 140)) }
        result.placeChildren()

        assertEquals(true, placement)
        assertEquals("wrapped name fitting beside photo must be measured exactly once", 1, name.measureCalls)
        assertEquals(1, photo.measureCalls)
        assertEquals(32, result.height)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wrappedNameWithSameHeightKeepsPhotoVisibleInRealComposeLayout() {
        val wrappedName = "Alexandra-Montgomery III"
        val constrainedWidth = mutableStateOf(0.dp)
        var photoCompositions = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    Box(Modifier.testTag("single_line_ref")) {
                        TestSenderHeader(displayName = wrappedName, leadingPhoto = null)
                    }
                    if (constrainedWidth.value > 0.dp) {
                        Box(Modifier.width(constrainedWidth.value).testTag("wrapped_ref")) {
                            TestSenderHeader(displayName = wrappedName, leadingPhoto = null)
                        }
                        Box(Modifier.width(constrainedWidth.value).testTag("wrapped_with_photo")) {
                            TestSenderHeader(
                                displayName = wrappedName,
                                leadingPhoto = { size ->
                                    photoCompositions += 1
                                    Avatar(title = wrappedName, seed = SENDER_HEX, size = size)
                                },
                            )
                        }
                    }
                }
            }
        }
        val singleBounds = composeRule.onNodeWithTag("single_line_ref").getUnclippedBoundsInRoot()
        // At ~75% of single-line width, the long first token + short suffix wraps to 2 lines both with and without
        // the inline photo, exercising the fallback branch in real Compose without double-measuring.
        composeRule.runOnIdle { constrainedWidth.value = (singleBounds.width.value * 0.75f).dp }
        composeRule.waitForIdle()

        val wrappedRefHeight = nodeHeight("wrapped_ref")
        assertTrue(
            "reference name must wrap to multiple lines (wrapped=$wrappedRefHeight vs single=${singleBounds.height})",
            wrappedRefHeight > singleBounds.height.value * 1.5f,
        )
        assertEquals(
            "inline photo must not increase wrapped header height",
            wrappedRefHeight,
            nodeHeight("wrapped_with_photo"),
            0.5f,
        )
        assertTrue("photo must compose beside wrapped name with equal height", photoCompositions >= 1)
        composeRule
            .onNode(
                hasTestTag(SENDER_INLINE_PHOTO_TEST_TAG) and hasAnyAncestor(hasTestTag("wrapped_with_photo")),
                useUnmergedTree = true,
            ).assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun droppedPhotoStaysUncomposedInsideIntrinsicReplyBubbleAndFlipDoesNotRecomposeBubble() {
        val boxWidth = mutableStateOf(0.dp)
        var photoCompositions = 0
        var bubbleCompositions = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    Box(Modifier.testTag("ref")) { TestSenderHeader(leadingPhoto = null) }
                    if (boxWidth.value > 0.dp) {
                        Box(Modifier.width(boxWidth.value)) {
                            // Mirrors MessageBubble reply bubbles, which query IntrinsicSize.Max on the column.
                            Column(Modifier.boundedIntrinsicWidth(IntrinsicSize.Max).testTag("bubble")) {
                                bubbleCompositions += 1
                                TestSenderHeader(
                                    leadingPhoto = { size ->
                                        photoCompositions += 1
                                        Avatar(title = SENDER_NAME, seed = SENDER_HEX, size = size)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        val refBounds = composeRule.onNodeWithTag("ref").getUnclippedBoundsInRoot()
        composeRule.runOnIdle { boxWidth.value = refBounds.width + 1.dp }
        composeRule.waitForIdle()
        assertEquals("dropped photo must never compose even under IntrinsicSize.Max", 0, photoCompositions)
        assertEquals(refBounds.height.value, nodeHeight("bubble"), 0.5f)
        val compositionsWhileTight = bubbleCompositions

        composeRule.runOnIdle { boxWidth.value = refBounds.width + 64.dp }
        composeRule.waitForIdle()
        assertTrue("photo must compose once widened", photoCompositions >= 1)
        composeRule
            .onNode(
                hasTestTag(SENDER_INLINE_PHOTO_TEST_TAG) and hasAnyAncestor(hasTestTag("bubble")),
                useUnmergedTree = true,
            ).assertIsDisplayed()
        assertEquals(refBounds.height.value, nodeHeight("bubble"), 0.5f)
        assertFalse(
            "placement flip must not trigger extra bubble recompositions " +
                "(was $bubbleCompositions vs $compositionsWhileTight)",
            bubbleCompositions > compositionsWhileTight + 1,
        )
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun TestSenderHeader(
        leadingPhoto: (@Composable (Dp) -> Unit)?,
        displayName: String = SENDER_NAME,
    ) {
        MessageSenderNameHeader(
            displayName = displayName,
            senderAccountIdHex = SENDER_HEX,
            insideBubble = true,
            bubbleContentColor = Color.Black,
            rowMerged = false,
            clickableEnabled = true,
            onClick = {},
            onLongClick = {},
            leadingPhoto = leadingPhoto,
        )
    }

    private fun nodeHeight(tag: String): Float =
        composeRule
            .onNodeWithTag(tag)
            .getUnclippedBoundsInRoot()
            .height
            .value

    private class RecordingMeasurable(
        private val maxWidthPx: Int,
        private val lineHeightPx: Int,
        private val wrappedLinesAt: (Int) -> Int,
    ) : Measurable {
        override val parentData: Any? = null
        var minIntrinsicHeightCalls = 0
        var maxIntrinsicWidthCalls = 0
        var measureCalls = 0

        override fun minIntrinsicWidth(height: Int): Int = maxWidthPx

        override fun maxIntrinsicWidth(height: Int): Int {
            maxIntrinsicWidthCalls += 1
            return maxWidthPx
        }

        override fun minIntrinsicHeight(width: Int): Int {
            minIntrinsicHeightCalls += 1
            return lineHeightPx * wrappedLinesAt(width)
        }

        override fun maxIntrinsicHeight(width: Int): Int = minIntrinsicHeight(width)

        override fun measure(constraints: Constraints): Placeable {
            check(measureCalls == 0) { "measure() may not be called multiple times on the same Measurable" }
            measureCalls += 1
            val lines = if (constraints.hasBoundedWidth) wrappedLinesAt(constraints.maxWidth) else 1
            val w =
                if (constraints.hasBoundedWidth) {
                    minOf(maxWidthPx, constraints.maxWidth).coerceAtLeast(constraints.minWidth)
                } else {
                    maxWidthPx.coerceAtLeast(constraints.minWidth)
                }
            val h = (lineHeightPx * lines).coerceIn(constraints.minHeight, constraints.maxHeight)
            return FixedPlaceable(w, h)
        }
    }

    private class FixedPlaceable(
        width: Int,
        height: Int,
    ) : Placeable() {
        init {
            measuredSize = IntSize(width, height)
        }

        override fun get(alignmentLine: AlignmentLine): Int = AlignmentLine.Unspecified

        override fun placeAt(
            position: IntOffset,
            zIndex: Float,
            layerBlock: (GraphicsLayerScope.() -> Unit)?,
        ) = Unit
    }

    private class FakeMeasureScope : MeasureScope {
        override val density: Float = 1f
        override val fontScale: Float = 1f
        override val layoutDirection: LayoutDirection = LayoutDirection.Ltr

        override fun layout(
            width: Int,
            height: Int,
            alignmentLines: Map<AlignmentLine, Int>,
            rulers: (androidx.compose.ui.layout.RulerScope.() -> Unit)?,
            placementBlock: Placeable.PlacementScope.() -> Unit,
        ): MeasureResult =
            object : MeasureResult {
                override val width: Int = width
                override val height: Int = height
                override val alignmentLines: Map<AlignmentLine, Int> = alignmentLines

                override fun placeChildren() {
                    object : Placeable.PlacementScope() {
                        override val parentWidth: Int = width
                        override val parentLayoutDirection: LayoutDirection = layoutDirection
                    }.placementBlock()
                }
            }
    }

    private companion object {
        const val SENDER_NAME = "Alice Anderson"
        const val SENDER_HEX = "1111111111111111111111111111111111111111111111111111111111111111"
    }
}
