package dev.ipf.whitenoise.android.ui.conversation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationMentionNavigationTest {
    /** A fully visible near-tail target succeeds without adding synthetic reading room. */
    @Test
    fun fullyVisibleNearTailMentionUsesTheNaturalClamp() =
        runTest {
            val writer = RecordingWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var completions = 0
            val reached =
                coordinator.jumpToMentionReadingStart(
                    targetMessageId = "near-tail-mention",
                    resolveTargetIndex = { 1 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = 80,
                            itemOffsetPx = 74,
                            isAtNaturalTail = true,
                        )
                    },
                    awaitLayout = {},
                    onCompleted = { completions++ },
                )
            assertTrue(reached)
            assertEquals(1, completions)
            assertEquals(listOf(Write(true, 1, -420)), writer.writes)
        }

    /** An unachieved reading start gives up after bounded corrections and still settles the command. */
    @Test
    fun unsettledReadingStartStopsAfterBoundedCorrections() =
        runTest {
            val writer = RecordingWriter()
            var completions = 0
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "clamped-mention",
                    resolveTargetIndex = { 0 },
                    readLayout = { ConversationMentionJumpLayout(500, 80, itemOffsetPx = 0) },
                    awaitLayout = {},
                    onCompleted = { completions++ },
                )
            assertFalse(reached)
            assertEquals(1, completions)
            // One animated approach, then exactly the three bounded corrections.
            assertEquals(
                listOf(Write(true, 0, -420), Write(false, 0, -420), Write(false, 0, -420), Write(false, 0, -420)),
                writer.writes,
            )
        }

    /** A new window may shift the target while its row is measured, so the obsolete index is never corrected. */
    @Test
    fun newestMentionReResolvesIndexAfterItsApproachIsMeasured() =
        runTest {
            val writer = RecordingWriter()
            var index = 0
            var height = 80
            var layoutPass = 0
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "newest-mention",
                    resolveTargetIndex = { index },
                    readLayout = { ConversationMentionJumpLayout(500, height) },
                    awaitLayout = {
                        layoutPass++
                        if (layoutPass == 1) {
                            height = 160
                            index = 1
                        }
                    },
                )
            assertTrue(reached)
            assertEquals(listOf(Write(true, 0, -420), Write(false, 1, -340)), writer.writes)
        }

    @Test
    fun measuredShortMentionUsesNegativeReadingStartOffset() =
        runTest {
            val writer = RecordingWriter()
            var completions = 0
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = { ConversationMentionJumpLayout(500, 80) },
                    awaitLayout = {},
                    onCompleted = { completions++ },
                )
            assertTrue(reached)
            assertEquals(1, completions)
            assertEquals(listOf(Write(true, 5, -420)), writer.writes)
        }

    @Test
    fun unmeasuredTallMentionCorrectsFreshHeightAndShiftedIndex() =
        runTest {
            val writer = RecordingWriter()
            var index = 5
            var measured = false
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { index },
                    readLayout = { ConversationMentionJumpLayout(500, if (measured) 800 else null) },
                    awaitLayout = {
                        index = 6
                        measured = true
                    },
                )
            assertTrue(reached)
            assertEquals(listOf(Write(true, 5, 0), Write(false, 6, 300)), writer.writes)
        }

    /** A distant approach must use geometry measured after its bounded preposition, without a stale bounce. */
    @Test
    fun distantMentionUsesFreshViewportAndHeightBeforeTheFinalAnimation() =
        runTest {
            val writer = RecordingWriter()
            var viewport = 500
            var height = 80
            writer.afterSnap = {
                viewport = 280
                height = 700
            }
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention-at-end-of-unread-window",
                    resolveTargetIndex = { 60 },
                    readLayout = { ConversationMentionJumpLayout(viewport, height) },
                    awaitLayout = {},
                )
            assertTrue(reached)
            assertEquals(
                "one bounded preposition and a final animation; no stale-offset correction",
                listOf(Write(false, 50, 0), Write(true, 60, 420)),
                writer.writes,
            )
        }

    @Test
    fun cachedEstimateCannotReportSuccessWithoutLiveMeasurement() =
        runTest {
            val writer = RecordingWriter()
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = { ConversationMentionJumpLayout(500, null, estimatedItemHeightPx = 800) },
                    awaitLayout = {},
                )
            assertFalse(reached)
            assertEquals(listOf(Write(true, 5, 300), Write(false, 5, 0)), writer.writes)
        }

    @Test
    fun oversizedStaleEstimateRecoversTheCollapsedRowOnce() =
        runTest {
            val writer = RecordingWriter()
            var layoutPass = 0
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = if (layoutPass >= 2) 80 else null,
                            estimatedItemHeightPx = if (layoutPass == 0) 2000 else null,
                        )
                    },
                    awaitLayout = { layoutPass++ },
                )
            assertTrue(reached)
            assertEquals(3, layoutPass)
            assertEquals(
                listOf(Write(true, 5, 1500), Write(false, 5, 0), Write(false, 5, -420)),
                writer.writes,
            )
        }

    @Test
    fun missingTargetDoesNotWriteOrReportSuccess() =
        runTest {
            val writer = RecordingWriter()
            var completions = 0
            assertFalse(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "missing",
                    resolveTargetIndex = { null },
                    readLayout = { error("no target geometry should be read") },
                    awaitLayout = {},
                    onCompleted = { completions++ },
                ),
            )
            assertTrue(writer.writes.isEmpty())
            assertEquals(1, completions)
        }

    @Test
    fun completedButUnpositionedJumpReplacesTheOldRestoreBookmark() =
        runTest {
            val writer = RecordingWriter()
            val coordinator =
                ConversationScrollCoordinator(writer, ConversationScrollMode.ReadingHistory("old-reader", 12))
            val oldAnchor = ConversationScrollAnchor(1, 12, "msg:old-reader", "old-reader")
            val currentAnchor = ConversationScrollAnchor(5, 0, "msg:visible", "visible")
            coordinator.settleReadingAt(oldAnchor)
            val reached =
                coordinator.jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = { ConversationMentionJumpLayout(500, null) },
                    awaitLayout = {},
                    onCompleted = { coordinator.settleReadingAt(currentAnchor) },
                )
            assertFalse(reached)
            assertEquals(currentAnchor, coordinator.bookmark(currentAnchor).anchor)
            assertEquals(ConversationScrollMode.ReadingHistory("visible", 0), coordinator.mode)
            assertEquals(listOf(Write(true, 5, 0)), writer.writes)
        }

    @Test
    fun disappearingTargetAfterApproachDoesNotCorrectOrReportSuccess() =
        runTest {
            val writer = RecordingWriter()
            var index: Int? = 5
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { index },
                    readLayout = { ConversationMentionJumpLayout(500, null) },
                    awaitLayout = { index = null },
                )
            assertFalse(reached)
            assertEquals(listOf(Write(true, 5, 0)), writer.writes)
        }

    @Test
    fun farMentionUsesTheExistingBoundedApproach() =
        runTest {
            val writer = RecordingWriter()
            assertTrue(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 200 },
                    readLayout = { ConversationMentionJumpLayout(500, 800) },
                    awaitLayout = {},
                ),
            )
            assertEquals(listOf(Write(false, 190, 0), Write(true, 200, 300)), writer.writes)
        }

    /** From older history the approach lands on the mention's reading start once, without a second settle (#3150). */
    @Test
    fun farMentionTowardNewestReResolvesAfterHeaderChange() =
        runTest {
            val writer = RecordingWriter().apply { firstVisibleItemIndex = 90 }
            var index = 1
            writer.afterSnap = { index = 2 }
            assertTrue(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "end-mention",
                    resolveTargetIndex = { index },
                    readLayout = { ConversationMentionJumpLayout(500, 800) },
                    awaitLayout = {},
                ),
            )
            assertEquals(listOf(Write(false, 11, 0), Write(true, 3, -500)), writer.writes)
        }

    /** The oldest loaded row has no older neighbour to stop at, so it keeps its own measured approach. */
    @Test
    fun oldestRowMentionFromHistoryTargetsItselfWithoutANeighbour() =
        runTest {
            val writer = RecordingWriter().apply { firstVisibleItemIndex = 6 }
            assertTrue(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "oldest-mention",
                    resolveTargetIndex = { 2 },
                    readLayout = { ConversationMentionJumpLayout(500, 800, hasOlderNeighbour = false) },
                    awaitLayout = {},
                ),
            )
            assertEquals(listOf(Write(true, 2, 300)), writer.writes)
        }

    @Test
    fun continuouslyChangingHeightStopsAtTheCorrectionBudgetWithoutSuccess() =
        runTest {
            val writer = RecordingWriter()
            var height = 800
            assertFalse(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "late-media",
                    resolveTargetIndex = { 5 },
                    readLayout = { ConversationMentionJumpLayout(500, height) },
                    awaitLayout = { height += 100 },
                ),
            )
            assertEquals(3, writer.writes.count { !it.animated })
            assertEquals(4, writer.writes.size)
        }

    @Test
    fun userDragCancelsThePendingMeasurementCorrection() =
        runTest {
            val writer = RecordingWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val waiting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reached = true
            var completions = 0
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    reached =
                        coordinator.jumpToMentionReadingStart(
                            targetMessageId = "mention",
                            resolveTargetIndex = { 5 },
                            readLayout = { ConversationMentionJumpLayout(500, null) },
                            awaitLayout = {
                                waiting.complete(Unit)
                                release.await()
                            },
                            onCompleted = { completions++ },
                        )
                }
            waiting.await()
            coordinator.onUserGestureStarted(ConversationScrollAnchor(5, 0, "msg:mention", "mention"))
            release.complete(Unit)
            jump.join()
            assertFalse(reached)
            assertEquals(0, completions)
            assertEquals(listOf(Write(true, 5, 0)), writer.writes)
        }

    @Test
    fun replacementNavigationCancelsThePendingMeasurementCorrection() =
        runTest {
            val writer = RecordingWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val waiting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reached = true
            var completions = 0
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    reached =
                        coordinator.jumpToMentionReadingStart(
                            targetMessageId = "mention",
                            resolveTargetIndex = { 5 },
                            readLayout = { ConversationMentionJumpLayout(500, null) },
                            awaitLayout = {
                                waiting.complete(Unit)
                                release.await()
                            },
                            onCompleted = { completions++ },
                        )
                }
            waiting.await()
            assertTrue(
                coordinator.programmaticJump("search", ConversationScrollReason.Search) {
                    scrollToItem(3, -20)
                },
            )
            release.complete(Unit)
            jump.join()
            assertFalse(reached)
            assertEquals(0, completions)
            assertEquals(listOf(Write(true, 5, 0), Write(false, 3, -20)), writer.writes)
        }

    @Test
    fun invalidViewportAfterApproachDoesNotReportSuccess() =
        runTest {
            val writer = RecordingWriter()
            assertFalse(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = { ConversationMentionJumpLayout(0, 800) },
                    awaitLayout = {},
                ),
            )
            assertEquals(listOf(Write(true, 5, 0)), writer.writes)
        }

    /** Fade clearance shifts both the animated approach and the measured reading-start acceptance together. */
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
            assertEquals(
                listOf(Write(true, 5, -384), Write(false, 5, -384)),
                writer.writes,
            )
        }

    /** Approaching from older history targets the older neighbour past the fade-cleared reading top. */
    @Test
    fun olderNeighbourApproachIncludesTopFadeClearance() =
        runTest {
            val writer = RecordingWriter().apply { firstVisibleItemIndex = 12 }
            assertTrue(
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = 720,
                            itemSpacingPx = 2,
                            topClearancePx = 36,
                            activeTopFadePx = 28,
                        )
                    },
                    awaitLayout = {},
                ),
            )
            assertEquals(listOf(Write(true, 6, -466)), writer.writes)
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

    /** Pure fade-clearance math adds the gap when room remains and degrades cleanly in cramped viewports. */
    @Test
    fun mentionFadeTopClearanceDegradesCleanlyAsViewportShrinks() {
        assertEquals(
            36,
            mentionFadeTopClearancePx(
                opaqueRangePx = 28f..400f,
                clearViewportHeightPx = 400,
                fadeGapPx = 8,
                minReadableBelowTopPx = 32,
            ),
        )
        assertEquals(
            32,
            mentionFadeTopClearancePx(
                opaqueRangePx = 28f..64f,
                clearViewportHeightPx = 64,
                fadeGapPx = 8,
                minReadableBelowTopPx = 32,
            ),
        )
        assertEquals(
            28,
            mentionFadeTopClearancePx(
                opaqueRangePx = 28f..56f,
                clearViewportHeightPx = 56,
                fadeGapPx = 8,
                minReadableBelowTopPx = 32,
            ),
        )
        assertEquals(
            0,
            mentionFadeTopClearancePx(
                opaqueRangePx = null,
                clearViewportHeightPx = 20,
                fadeGapPx = 8,
                minReadableBelowTopPx = 32,
            ),
        )
        assertEquals(
            0,
            mentionFadeTopClearancePx(
                opaqueRangePx = 0f..400f,
                clearViewportHeightPx = 400,
                fadeGapPx = 8,
                minReadableBelowTopPx = 32,
            ),
        )
        assertEquals(28, activeTopFadePx(27.2f..400f, clearViewportHeightPx = 400))
        assertEquals(0, activeTopFadePx(null, clearViewportHeightPx = 20))
    }

    private data class Write(
        val animated: Boolean,
        val index: Int,
        val offset: Int,
    )

    private class RecordingWriter : ConversationScrollWriter {
        override var firstVisibleItemIndex = 0
        val writes = mutableListOf<Write>()
        var afterSnap: (() -> Unit)? = null

        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            firstVisibleItemIndex = index
            writes += Write(false, index, scrollOffset)
            afterSnap?.invoke()
        }

        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            firstVisibleItemIndex = index
            writes += Write(true, index, scrollOffset)
        }
    }
}
