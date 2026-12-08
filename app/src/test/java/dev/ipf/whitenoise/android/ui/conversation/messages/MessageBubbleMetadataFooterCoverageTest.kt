package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The footer rules no rendered test fails on when they break. `MessageBubbleFooterPlacementTest`,
 * `MessageBubbleMetadataFooterScreenshotTest`, `MessageInlineFooterScreenshotTest` and
 * `RecipientConfirmedMessagePresentationTest` own the warning owner, recovery order, warning width and baselines,
 * and ordinary footer measurement and placement.
 */
class MessageBubbleMetadataFooterCoverageTest {
    /** Recovery calls the controller and sits outside a media clock; failed sends and both branches keep their rule. */
    @Test
    fun recoveryAndInlineEligibilityFollowTheBodyState() {
        val body = source("BubbleContentBlocks.kt").functionBody("ColumnScope.BubbleBodyFooterAndRetry")
        assertTrue(body.contains("val recoveryInFooter = showTimestamp && showOuterMetadata"))
        // Screenshot tests place these buttons without pressing them; a dropped call would leave a dead button.
        assertTrue(body.contains("controller.retryFailedSend(item)"))
        assertTrue(body.contains("controller.discardFailedSend(item)"))
        assertTrue(
            body.contains(
                "val allowInlineFooter = invalidationWarning == null && " +
                    "!(mine && item.status == MessageStatus.Failed)",
            ),
        )
        assertTrue(
            "both body branches prevent tall footers rising into text",
            Regex("allowInline = allowInlineFooter").findAll(body).count() == 2,
        )
    }

    /** The collapsed layout measures footer and Read more loosely and shares a row only with a one-line footer. */
    @Test
    fun collapsedFooterMeasurementRetainsTheParentWidthAndTheSingleBaselineRule() {
        val footer = source("MessageBubbleFooter.kt")
        assertTrue(footer.contains("measurables[2].measure(constraints.copy(minWidth = 0, minHeight = 0))"))
        val readMore = footer.substringAfter("val readMorePlaceable =").trimStart()
        assertTrue(readMore.startsWith("measurables[1].measure(constraints.copy(minWidth = 0, minHeight = 0))"))
        val collapsed = footer.functionBody("MeasureScope.layoutCollapsedBubbleFooter")
        assertTrue(collapsed.contains("footer.hasSingleFooterBaseline()"))
    }

    /** The warning footer publishes both baselines, stays within its height bounds and places metadata logically. */
    @Test
    fun warningFooterPublishesBothBaselinesWithinItsBounds() {
        val footer = source("MessageBubbleMetadataFooter.kt").functionBody("MessageBubbleMetadataFooter")
        // Reply previews measure intrinsically with an unbounded width, which no rendered test drives.
        assertTrue(footer.contains("constraints.hasBoundedWidth"))
        assertTrue(footer.contains("FirstBaseline to firstBaseline"))
        assertTrue(footer.contains("LastBaseline to baseline"))
        assertTrue(footer.contains(".coerceIn(constraints.minHeight, constraints.maxHeight)"))
        assertTrue(footer.contains("metadataPlaceable.placeRelative(width - metadataPlaceable.width, metadataY)"))
    }

    /** Both body footer callers pass the last line's extent in the current layout direction. */
    @Test
    fun allBodyFooterCallersUseTheCurrentLogicalLastLineExtent() {
        listOf("BubbleContentBlocks.kt", "FocusedMessagePreview.kt").forEach { name ->
            val body = source(name)
            assertTrue(
                "$name must use logical occupied extent",
                body.contains("bubbleFooterLastLineWidth(layoutDirection)"),
            )
            assertTrue("$name must observe current direction", body.contains("LocalLayoutDirection.current"))
            assertFalse("$name cannot pass a physical right edge to relative placement", body.contains("getLineRight("))
        }
    }

    /** Reads a message production source through the module-aware helper, failing when it moved. */
    private fun source(name: String): String = appModuleSource("$MESSAGES/$name")

    private companion object {
        const val MESSAGES = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages"
    }
}
