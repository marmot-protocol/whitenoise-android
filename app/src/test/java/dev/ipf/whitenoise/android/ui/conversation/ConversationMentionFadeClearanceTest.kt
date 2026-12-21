package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Unit coverage for unread-mention top-fade clearance, boundary clamping, and production wiring (#5436). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationMentionFadeClearanceTest {
    /** Fade clearance shifts both the direct placement and the measured reading-start acceptance together. */
    @Test
    fun topFadeClearanceAppliesToApproachAndMeasuredCheck() =
        runTest {
            val writer = RecordingWriter()
            var offsetPx = 420
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = 80,
                            itemOffsetPx = offsetPx,
                            topClearancePx = 36,
                            activeTopFadePx = 28,
                        )
                    },
                    awaitLayout = {
                        // First check simulates a row still at y = 0; after correction it lands at y = 36.
                        if (writer.writes.size >= 2) offsetPx = 384
                    },
                )
            assertTrue(reached)
            assertEquals(listOf(Write(false, 5, -384), Write(false, 5, -384)), writer.writes)
        }

    /** Approaching from older history targets the older neighbour past the fade-cleared reading top. */
    @Test
    fun olderNeighbourApproachIncludesTopFadeClearance() =
        runTest {
            val writer = RecordingWriter().apply { firstVisibleItemIndex = 12 }
            var landed = false
            assertTrue(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = 720,
                            // 500 - 36 - 720 = -256 places top edge at y = 36.
                            itemOffsetPx = if (landed) -256 else null,
                            itemSpacingPx = 2,
                            topClearancePx = 36,
                            activeTopFadePx = 28,
                        )
                    },
                    awaitLayout = { landed = true },
                ),
            )
            assertEquals(listOf(Write(false, 6, -466)), writer.writes)
        }

    /** An unmeasured fade-cleared target approached from the newest side also uses its older neighbour. */
    @Test
    fun unmeasuredTargetFromNewestEdgeUsesOlderNeighbourWithTopFadeClearance() =
        runTest {
            var landed = false
            val writer =
                RecordingWriter().apply {
                    firstVisibleItemIndex = 0
                    onSnap = { landed = true }
                }
            assertTrue(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 8 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = if (landed) 80 else null,
                            estimatedItemHeightPx = 240,
                            // 500 - 36 - 80 = 384 places top edge at y = 36.
                            itemOffsetPx = if (landed) 384 else null,
                            itemSpacingPx = 2,
                            topClearancePx = 36,
                            activeTopFadePx = 28,
                        )
                    },
                    awaitLayout = {},
                ),
            )
            assertEquals(listOf(Write(false, 9, -466)), writer.writes)
        }

    /** In a cramped viewport where clearance exceeds viewportEndOffsetPx, readingStartOffset stays signed and exact. */
    @Test
    fun topFadeClearanceBeyondViewportEndOffsetComputesSignedOffset() {
        val layout =
            ConversationMentionJumpLayout(
                viewportEndOffsetPx = 16,
                viewportStartOffsetPx = -24,
                itemHeightPx = 80,
                topClearancePx = 28,
                activeTopFadePx = 28,
            )
        // targetReadingEndOffsetPx = 16 - 28 = -12, so offset = 80 - (-12) = 92.
        assertEquals(92, layout.readingStartOffset)
        assertEquals(10, layout.copy(itemSpacingPx = 2).olderNeighbourReadingStartOffset)
    }

    /** A natural-tail row whose top sits under the active fade is not accepted as fully visible. */
    @Test
    fun naturalTailClampRequiresClearingActiveTopFade() {
        val underFade =
            ConversationMentionJumpLayout(
                viewportEndOffsetPx = 156,
                viewportStartOffsetPx = -32,
                itemHeightPx = 80,
                itemOffsetPx = 60,
                isAtNaturalTail = true,
                topClearancePx = 36,
                activeTopFadePx = 28,
            )
        assertFalse("top at y = 16 is under the 28px fade", underFade.isFullyVisibleAtNaturalTail)
        assertTrue(
            "top at y = 28 clears the 28px fade",
            underFade.copy(itemOffsetPx = 48).isFullyVisibleAtNaturalTail,
        )
    }

    /**
     * Both natural-tail checks exclude the decorative leading sender gap when checking bubble top clearance
     * against the top fade while keeping the composer clearance check on the row's bottom edge.
     */
    @Test
    fun naturalTailChecksUseMeasuredSenderGapForBubbleTopAndKeepRowBottomForComposer() {
        val atTailWithSenderGap =
            ConversationMentionJumpLayout(
                viewportEndOffsetPx = 186,
                viewportStartOffsetPx = -32,
                itemHeightPx = 88,
                itemOffsetPx = 74,
                isAtNaturalTail = true,
                topClearancePx = 36,
                activeTopFadePx = 28,
                leadingSenderGapPx = 12,
            )
        // Row top sits at y = 24 (< 28px fade), but bubble top after 12px sender gap sits at y = 36 (>= 28px).
        assertTrue(atTailWithSenderGap.isFullyVisibleAtNaturalTail)
        assertFalse(
            "without the sender gap, a row top at y = 24 sits under the 28px fade",
            atTailWithSenderGap.copy(leadingSenderGapPx = 0).isFullyVisibleAtNaturalTail,
        )
        assertFalse(
            "row bottom behind composer is still rejected even with a leading sender gap",
            atTailWithSenderGap.copy(itemOffsetPx = -33).isFullyVisibleAtNaturalTail,
        )

        val approachingFromHistory =
            atTailWithSenderGap.copy(
                itemOffsetPx = 62,
                isAtNaturalTail = false,
                tailDistancePx = 12,
            )
        assertTrue(approachingFromHistory.canSettleAtNaturalTail)
        assertFalse(
            "without the sender gap, moving 12px to tail would place top at y = 24 under the fade",
            approachingFromHistory.copy(leadingSenderGapPx = 0).canSettleAtNaturalTail,
        )
        assertFalse(
            "row bottom behind composer after tail move is still rejected",
            approachingFromHistory.copy(itemOffsetPx = -45).canSettleAtNaturalTail,
        )
    }

    /** Stopping inside the extra fade gap just short of the newest edge settles onto the natural tail. */
    @Test
    fun nearTailStoppedInExtraGapSettlesToNaturalTailWhenBubbleClearsFade() =
        runTest {
            val writer = RecordingWriter().apply { firstVisibleItemIndex = 8 }
            var settledAtTail = false
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "near-tail",
                    resolveTargetIndex = { 1 },
                    readLayout = {
                        if (settledAtTail) {
                            ConversationMentionJumpLayout(
                                viewportEndOffsetPx = 186,
                                viewportStartOffsetPx = -32,
                                itemHeightPx = 80,
                                itemOffsetPx = 74,
                                isAtNaturalTail = true,
                                topClearancePx = 36,
                                activeTopFadePx = 28,
                                tailDistancePx = 0,
                            )
                        } else {
                            ConversationMentionJumpLayout(
                                viewportEndOffsetPx = 186,
                                viewportStartOffsetPx = -32,
                                itemHeightPx = 80,
                                itemOffsetPx = 70,
                                isAtNaturalTail = false,
                                itemSpacingPx = 2,
                                topClearancePx = 36,
                                activeTopFadePx = 28,
                                tailDistancePx = 4,
                            )
                        }
                    },
                    awaitLayout = {
                        if (writer.writes.lastOrNull() == Write(false, 0, 0)) settledAtTail = true
                    },
                )
            assertTrue(reached)
            assertTrue(settledAtTail)
            assertEquals(listOf(Write(false, 2, -152), Write(false, 0, 0)), writer.writes)
        }

    /** When moving to the natural tail would put the bubble under the fade, it stays at the cleared top. */
    @Test
    fun nearTailDoesNotPullToNaturalTailWhenBubbleWouldEnterFade() {
        val wouldEnterFade =
            ConversationMentionJumpLayout(
                viewportEndOffsetPx = 156,
                viewportStartOffsetPx = -32,
                itemHeightPx = 80,
                itemOffsetPx = 40,
                isAtNaturalTail = false,
                topClearancePx = 36,
                activeTopFadePx = 28,
                tailDistancePx = 34,
            )
        assertFalse(wouldEnterFade.canSettleAtNaturalTail)
    }

    /**
     * At the oldest edge the pre-move top fade is 0, but moving to the natural tail would push older
     * history above the top and activate the destination fade over the bubble. Reject that tail move.
     */
    @Test
    fun oldestEdgeWithInactivePreMoveFadeRejectsNaturalTailMoveThatDestinationFadeCovers() {
        val wouldTriggerDestinationFade =
            ConversationMentionJumpLayout(
                viewportEndOffsetPx = 166,
                viewportStartOffsetPx = -32,
                itemHeightPx = 80,
                itemOffsetPx = 46,
                isAtNaturalTail = false,
                isAtOldestEdge = true,
                topClearancePx = 36,
                activeTopFadePx = 0,
                destinationTopFadePx = 28,
                tailDistancePx = 28,
            )
        assertFalse(
            "moving 28px to natural tail lands top at y = 12, under the 28px destination fade",
            wouldTriggerDestinationFade.canSettleAtNaturalTail,
        )
        assertTrue(
            "moving 12px to natural tail keeps top at y = 28, clearing the 28px destination fade",
            wouldTriggerDestinationFade.copy(tailDistancePx = 12).canSettleAtNaturalTail,
        )
    }

    /** An oldest-edge clamp with inactive fade settles without oscillating back up into the fade. */
    @Test
    fun oldestEdgeClampWithinTopClearanceSettlesWithoutCorrection() =
        runTest {
            val writer = RecordingWriter()
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "near-oldest",
                    resolveTargetIndex = { 10 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = 80,
                            itemOffsetPx = 402,
                            topClearancePx = 36,
                            activeTopFadePx = 0,
                            isAtOldestEdge = true,
                        )
                    },
                    awaitLayout = {},
                )
            assertTrue(reached)
            assertTrue("already clamped cleanly at the oldest boundary", writer.writes.isEmpty())
        }

    /** Pure fade-clearance math adds the gap when room remains and degrades smoothly in cramped viewports. */
    @Test
    fun mentionFadeTopClearanceDegradesSmoothlyAsViewportShrinks() {
        fun clearance(
            opaque: ClosedFloatingPointRange<Float>?,
            clearHeight: Int,
        ) = mentionFadeTopClearancePx(opaque, clearHeight, fadeGapPx = 8, minReadableBelowTopPx = 32)

        assertEquals(36, clearance(28f..400f, 400))
        assertEquals(32, clearance(28f..64f, 64))
        assertEquals(28, clearance(28f..60f, 60))
        assertEquals(20, clearance(28f..52f, 52))
        assertEquals(0, clearance(28f..30f, 30))
        assertEquals(0, clearance(null, 20))
        assertEquals(0, clearance(0f..400f, 400))
        assertEquals(28, activeTopFadePx(27.2f..400f, clearViewportHeightPx = 400))
        assertEquals(0, activeTopFadePx(null, clearViewportHeightPx = 20))
    }

    /** Production unread-mention jumps apply fade clearance using the live screen density. */
    @Test
    fun unreadMentionJumpAppliesFadeClearanceToLayoutReads() {
        val source =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationUnreadMentionJump.kt")
        val approach = source.substringAfter("private suspend fun approachMention(").substringBefore("\n\n")
        val remembered = source.functionBody("rememberConversationUnreadMentionJump")

        val expectedFadeCall =
            "timelineViewport.withMentionFadeClearance(mentionJumpLayout(targetMessageId, index), density())"
        assertTrue(
            "approachMention wraps the screen layout with mention fade clearance",
            expectedFadeCall in approach,
        )
        assertTrue(
            "rememberConversationUnreadMentionJump supplies the live LocalDensity",
            "val latestDensity = rememberUpdatedState(LocalDensity.current)" in remembered &&
                "density = { latestDensity.value }" in remembered,
        )
    }

    private data class Write(
        val animated: Boolean,
        val index: Int,
        val offset: Int,
    )

    private class RecordingWriter : ConversationScrollWriter {
        override var firstVisibleItemIndex = 0
        val writes = mutableListOf<Write>()
        var onSnap: (() -> Unit)? = null

        /** Records the immediate placement and exposes its measured geometry. */
        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            firstVisibleItemIndex = index
            writes += Write(false, index, scrollOffset)
            onSnap?.invoke()
        }

        /** Records an animation so tests can reject accidental travel. */
        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            firstVisibleItemIndex = index
            writes += Write(true, index, scrollOffset)
        }
    }
}
