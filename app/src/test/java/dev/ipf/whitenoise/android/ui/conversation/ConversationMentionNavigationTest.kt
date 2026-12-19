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
            assertEquals(listOf(Write(false, 1, -420)), writer.writes)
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
            // One direct placement, then exactly the three bounded corrections.
            assertEquals(List(4) { Write(false, 0, -420) }, writer.writes)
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
            assertEquals(listOf(Write(false, 0, -420), Write(false, 1, -340)), writer.writes)
        }

    /** A measured short row uses a negative offset to reach the reading start. */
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
            assertEquals(listOf(Write(false, 5, -420)), writer.writes)
        }

    /** An offscreen tall row uses the current index and newly measured height for its correction. */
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
                    readLayout = {
                        ConversationMentionJumpLayout(500, if (measured) 800 else null, hasOlderNeighbour = false)
                    },
                    awaitLayout = {
                        index = 6
                        measured = true
                    },
                )
            assertTrue(reached)
            assertEquals(listOf(Write(false, 5, 0), Write(false, 6, 300)), writer.writes)
        }

    /** A viewport change during the snap must use fresh geometry for the correction. */
    @Test
    fun distantMentionCorrectsForAViewportChangeDuringPlacement() =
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
                listOf(Write(false, 60, -420), Write(false, 60, 420)),
                writer.writes,
            )
        }

    /** A cached height can guide placement, but success requires a measured row. */
    @Test
    fun cachedEstimateCannotReportSuccessWithoutLiveMeasurement() =
        runTest {
            val writer = RecordingWriter()
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = {
                        ConversationMentionJumpLayout(500, null, estimatedItemHeightPx = 800, hasOlderNeighbour = false)
                    },
                    awaitLayout = {},
                )
            assertFalse(reached)
            assertEquals(listOf(Write(false, 5, 300), Write(false, 5, 0)), writer.writes)
        }

    /** A collapsed row recovers once when an old height estimate puts it outside the viewport. */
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
                            hasOlderNeighbour = false,
                        )
                    },
                    awaitLayout = { layoutPass++ },
                )
            assertTrue(reached)
            assertEquals(3, layoutPass)
            assertEquals(
                listOf(Write(false, 5, 1500), Write(false, 5, 0), Write(false, 5, -420)),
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

    /** A completed approach updates the restore position even when it cannot prove the final landing. */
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
                    readLayout = { ConversationMentionJumpLayout(500, null, hasOlderNeighbour = false) },
                    awaitLayout = {},
                    onCompleted = { coordinator.settleReadingAt(currentAnchor) },
                )
            assertFalse(reached)
            assertEquals(currentAnchor, coordinator.bookmark(currentAnchor).anchor)
            assertEquals(ConversationScrollMode.ReadingHistory("visible", 0), coordinator.mode)
            assertEquals(listOf(Write(false, 5, 0)), writer.writes)
        }

    /** A row removed during the approach cannot be corrected or reported as reached. */
    @Test
    fun disappearingTargetAfterApproachDoesNotCorrectOrReportSuccess() =
        runTest {
            val writer = RecordingWriter()
            var index: Int? = 5
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { index },
                    readLayout = { ConversationMentionJumpLayout(500, null, hasOlderNeighbour = false) },
                    awaitLayout = { index = null },
                )
            assertFalse(reached)
            assertEquals(listOf(Write(false, 5, 0)), writer.writes)
        }

    /** An unmeasured target uses the older row's edge even when no top fade is present. */
    @Test
    fun unmeasuredMentionFromNewestEdgeUsesTheOlderNeighbourWithoutAFade() =
        runTest {
            var measured = false
            val writer = RecordingWriter().apply { afterSnap = { measured = true } }
            val reached =
                ConversationScrollCoordinator(writer).jumpToMentionReadingStart(
                    targetMessageId = "mention",
                    resolveTargetIndex = { 5 },
                    readLayout = {
                        ConversationMentionJumpLayout(
                            viewportEndOffsetPx = 500,
                            itemHeightPx = if (measured) 80 else null,
                            itemOffsetPx = if (measured) 420 else null,
                        )
                    },
                    awaitLayout = {},
                )
            assertTrue(reached)
            assertEquals(listOf(Write(false, 6, -500)), writer.writes)
        }

    /** A distant mention snaps without animating across the intervening list. */
    @Test
    fun farMentionSnapsDirectlyToTheTarget() =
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
            assertEquals(listOf(Write(false, 200, 300)), writer.writes)
        }

    /** If a structural row moves the mention during placement, correct only its current index. */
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
            assertEquals(listOf(Write(false, 2, -500), Write(false, 2, 300)), writer.writes)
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
            assertEquals(listOf(Write(false, 2, 300)), writer.writes)
        }

    /** An unstable row stops at the correction limit without reporting a landing. */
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
            assertEquals(4, writer.writes.size)
            assertTrue(writer.writes.none { it.animated })
        }

    /** A drag cancels the command while it waits for the measurement needed for correction. */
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
                            readLayout = { ConversationMentionJumpLayout(500, null, hasOlderNeighbour = false) },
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
            assertEquals(listOf(Write(false, 5, 0)), writer.writes)
        }

    /** A new navigation command takes over a pending mention correction. */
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
                            readLayout = { ConversationMentionJumpLayout(500, null, hasOlderNeighbour = false) },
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
            assertEquals(listOf(Write(false, 5, 0), Write(false, 3, -20)), writer.writes)
        }

    /** A viewport that disappears after the approach cannot validate a landing. */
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
            assertEquals(listOf(Write(false, 5, 0)), writer.writes)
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
