package dev.ipf.whitenoise.android.ui.conversation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // Scenarios share one coordinator fixture; split by topic from a larger suite.
class ConversationScrollCoordinatorNavigationTest : ConversationScrollCoordinatorTestSupport() {
    /** Resolves a sent row only after an old-date bounded window has returned to newest. */
    @Test
    fun sendFromHistoryRestoresNewestWindowBeforeResolvingTail() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("friday-message", 0),
                )
            var newestWindowReady = false
            var awaitedFrames = 0

            val revealed =
                coordinator.revealSentAtLiveTail(
                    prepareLatest = {
                        newestWindowReady = true
                        true
                    },
                    resolveTailIndex = { if (newestWindowReady) 0 else 48 },
                    awaitFrame = { awaitedFrames += 1 },
                )

            assertTrue(revealed)
            assertEquals(1, awaitedFrames)
            assertEquals(listOf(ScrollWrite.Snap(0, 0)), writer.writes)
            assertTrue(coordinator.isFollowingTail)
        }

    /** History sends use the same bounded geometry chase and resolve a replaced live tail each frame. */
    @Test
    fun historySendSettlesTheChangingTailAboveTheComposerWithoutAnimating() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer,
                    initialMode = ConversationScrollMode.ReadingHistory("old-date", 40),
                )
            var frame = 0
            var prepared = false
            val resolvedIndexes = mutableListOf<Int>()
            val revealed =
                coordinator.revealSentAtLiveTail(
                    prepareLatest = {
                        prepared = true
                        true
                    },
                    resolveTailIndex = {
                        check(prepared)
                        // A pending/canonical replacement or a concurrent arrival changes the rendered tail.
                        if (frame < 5) 2 else 0
                    },
                    captureLayout = { index ->
                        resolvedIndexes += index
                        SentTailGeometry(
                            tailOffset = if (frame < 11) -8 else 0,
                            viewportEnd = if (frame < 10) 424 else 432,
                            padding = if (frame < 10) 72 else 64,
                            viewportSize = 496,
                        ).asTailLayout()
                    },
                    awaitFrame = { frame++ },
                )

            assertTrue(revealed)
            assertEquals(13, frame)
            assertTrue(writer.writes.all { it is ScrollWrite.Snap })
            assertEquals(ScrollWrite.Snap(0, 0), writer.writes.last())
            assertTrue(resolvedIndexes.contains(2))
            assertTrue(resolvedIndexes.contains(0))
            assertTrue(coordinator.isFollowingTail)
        }

    /** No stale-window snap is allowed when authoritative newest preparation fails. */
    @Test
    fun historySendWaitsForDelayedNewestPublicationBeforeResolvingTail() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer, ConversationScrollMode.ReadingHistory("old", 20))
            val releaseNewest = CompletableDeferred<Unit>()
            var newestPublished = false
            val reveal =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    assertTrue(
                        coordinator.revealSentAtLiveTail(
                            prepareLatest = {
                                releaseNewest.await()
                                newestPublished = true
                                true
                            },
                            resolveTailIndex = {
                                check(newestPublished)
                                0
                            },
                            awaitFrame = {},
                        ),
                    )
                }
            assertTrue(writer.writes.isEmpty())
            releaseNewest.complete(Unit)
            reveal.join()
            assertEquals(listOf(ScrollWrite.Snap(0, 0)), writer.writes)
        }

    /** The latest accepted send owns the snap; a suspended earlier preparation cannot scroll later. */
    @Test
    fun rapidAcceptedSendsCancelTheOlderDelayedHistoryReveal() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer, ConversationScrollMode.ReadingHistory("old", 20))
            val firstPrepared = CompletableDeferred<Unit>()
            var firstResult = true
            val first =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    firstResult =
                        coordinator.revealSentAtLiveTail(
                            prepareLatest = {
                                firstPrepared.await()
                                true
                            },
                            resolveTailIndex = { 7 },
                            awaitFrame = {},
                        )
                }
            assertTrue(coordinator.revealSentAtLiveTail(resolveTailIndex = { 0 }, awaitFrame = {}))
            firstPrepared.complete(Unit)
            first.join()
            assertFalse(firstResult)
            assertEquals(listOf(ScrollWrite.Snap(0, 0)), writer.writes)
            assertTrue(coordinator.isFollowingTail)
        }

    /** Reply/search navigation retires a suspended send rather than allowing a late return to newest. */
    @Test
    fun newerNavigationCancelsHistorySendPreparation() =
        runTest {
            for (reason in listOf(ConversationScrollReason.Reply, ConversationScrollReason.Search)) {
                val writer = RecordingScrollWriter()
                val coordinator = ConversationScrollCoordinator(writer)
                val prepared = CompletableDeferred<Unit>()
                var revealed = true
                val send =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        revealed =
                            coordinator.revealSentAtLiveTail(
                                prepareLatest = {
                                    prepared.await()
                                    true
                                },
                                resolveTailIndex = { 0 },
                                awaitFrame = {},
                            )
                    }
                assertTrue(coordinator.programmaticJump("target", reason) { scrollToItem(18, 12) })
                prepared.complete(Unit)
                send.join()
                assertFalse(revealed)
                assertEquals(listOf(ScrollWrite.Snap(18, 12)), writer.writes)
            }
        }

    /** No stale-window snap is allowed when authoritative newest preparation fails. */
    @Test
    fun unavailableNewestWindowPreservesHistoryWithoutWriting() =
        runTest {
            val writer = RecordingScrollWriter()
            val history = ConversationScrollMode.ReadingHistory("old-date", 40)
            val coordinator = ConversationScrollCoordinator(writer, initialMode = history)

            assertFalse(
                coordinator.revealSentAtLiveTail(
                    prepareLatest = { false },
                    resolveTailIndex = { error("an unavailable newest window has no valid tail") },
                    awaitFrame = { error("no layout should be awaited") },
                ),
            )
            assertTrue(writer.writes.isEmpty())
            assertEquals(history, coordinator.mode)
        }

    /** A reader can cancel the send while the newest window is still being prepared. */
    @Test
    fun newerGestureCancelsHistorySendDuringNewestPreparation() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val preparing = CompletableDeferred<Unit>()
            val prepared = CompletableDeferred<Unit>()
            var result = true
            val reveal =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    result =
                        coordinator.revealSentAtLiveTail(
                            prepareLatest = {
                                preparing.complete(Unit)
                                prepared.await()
                                true
                            },
                            resolveTailIndex = { 0 },
                            awaitFrame = {},
                        )
                }
            preparing.await()
            coordinator.onUserGestureStarted(anchor(messageId = "reader", listIndex = 10, pixelOffset = 24))
            prepared.complete(Unit)
            reveal.join()

            assertFalse(result)
            assertTrue(writer.writes.isEmpty())
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 24), coordinator.mode)
        }

    @Test
    fun unmeasuredViewportIsNotReadyEvenWithBeforeContentPadding() {
        val layout =
            ConversationTailLayout(
                lastRowHeightPx = 64,
                tailOffsetPx = 0,
                tailSizePx = 64,
                viewportStartOffsetPx = -72,
                viewportEndOffsetPx = 0,
                beforeContentPaddingPx = 72,
                viewportSizePx = 72,
            )

        assertFalse(layout.isReady)
    }

    @Test
    fun userGestureCancelsSentTailSettleWithoutChangingTheSuccessfulRevealResult() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val frames = Channel<Unit>(Channel.UNLIMITED)
            val settleAwaitingFrame = CompletableDeferred<Unit>()
            var awaitedFrames = 0
            var revealResult = false
            val reveal =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    revealResult =
                        coordinator.revealSentAtLiveTail(
                            resolveTailIndex = { 0 },
                            captureLayout = {
                                SentTailGeometry(
                                    tailOffset = 0,
                                    viewportEnd = 424,
                                    padding = 72,
                                    viewportSize = 496,
                                ).asTailLayout()
                            },
                            awaitFrame = {
                                awaitedFrames++
                                if (awaitedFrames == 2) settleAwaitingFrame.complete(Unit)
                                frames.receive()
                            },
                        )
                }

            frames.send(Unit)
            settleAwaitingFrame.await()
            assertEquals(listOf(ScrollWrite.Snap(0, 0), ScrollWrite.Snap(0, 0)), writer.writes)

            coordinator.onUserGestureStarted(anchor(messageId = "reader", listIndex = 10, pixelOffset = 24))
            repeat(24) { frames.trySend(Unit) }
            reveal.join()

            assertTrue("the optimistic row was revealed before the reader cancelled settling", revealResult)
            assertEquals(listOf(ScrollWrite.Snap(0, 0), ScrollWrite.Snap(0, 0)), writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 24), coordinator.mode)
        }

    @Test
    fun userGestureCancelsReactionTailSettleBeforeAnotherCorrection() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val frames = Channel<Unit>(Channel.UNLIMITED)
            val started = CompletableDeferred<Unit>()
            var settleResult = true
            val settle =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    settleResult =
                        coordinator.settleTailAfterLayoutChange(
                            resolveTailIndex = { 50 },
                            captureLayout = {
                                ConversationTailLayout(
                                    lastRowHeightPx = 76,
                                    tailOffsetPx = 420,
                                    tailSizePx = 4,
                                    viewportEndOffsetPx = 424,
                                )
                            },
                            awaitFrame = {
                                started.complete(Unit)
                                frames.receive()
                            },
                        )
                }
            started.await()
            assertEquals(listOf(ScrollWrite.Snap(50, 0)), writer.writes)

            coordinator.onUserGestureStarted(anchor(messageId = "reader", listIndex = 10, pixelOffset = 24))
            repeat(8) { frames.trySend(Unit) }
            settle.join()

            assertFalse(settleResult)
            assertEquals(listOf(ScrollWrite.Snap(50, 0)), writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 24), coordinator.mode)
        }

    @Test
    fun userGestureCancelsOnlyTheInFlightCommandAndLeavesItsCallerAlive() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val frames = Channel<Unit>(Channel.UNLIMITED)
            val started = CompletableDeferred<Unit>()
            var chaseResult = true
            val chase =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    chaseResult =
                        coordinator.followTailIfAllowed(
                            resolveTailIndex = { 50 },
                            reason = ConversationScrollReason.ImeTransition,
                            frameCount = 24,
                            awaitFrame = {
                                started.complete(Unit)
                                frames.receive()
                            },
                        )
                }
            started.await()
            frames.send(Unit)
            runCurrent()
            assertEquals(listOf(ScrollWrite.Snap(50, 0)), writer.writes)

            coordinator.onUserGestureStarted(anchor(messageId = "reader", listIndex = 10, pixelOffset = 24))
            repeat(24) { frames.trySend(Unit) }
            chase.join()

            assertFalse(chase.isCancelled)
            assertFalse(chaseResult)
            assertEquals(listOf(ScrollWrite.Snap(50, 0)), writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 24), coordinator.mode)
        }

    /**
     * A gesture settles only once its fling rests, so a command the reader started while the list
     * was still coasting owns the settle: it is neither cancelled nor overruled by the stale gesture
     * intent, and it commits its own resulting mode (#2727).
     */
    @Test
    fun gestureSettlingAfterACommandTookOwnershipLeavesTheCommandAlive() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val engineAnswered = CompletableDeferred<Unit>()
            var jumpResult = false
            coordinator.onUserGestureStarted(anchor(messageId = "reader", listIndex = 10, pixelOffset = 24))
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    jumpResult =
                        coordinator.programmaticJump(
                            targetMessageId = null,
                            reason = ConversationScrollReason.Send,
                            resultingMode = ConversationScrollMode.FollowingTail,
                        ) {
                            engineAnswered.await()
                            scrollToTail(0)
                        }
                }
            runCurrent()

            val released = anchor(messageId = "reader", listIndex = 8, pixelOffset = 0)
            coordinator.onUserGestureSettled(released, nearBottom = false)
            engineAnswered.complete(Unit)
            jump.join()

            assertTrue(jumpResult)
            assertEquals(listOf(ScrollWrite.Snap(0, 0)), writer.writes)
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
            assertTrue(coordinator.isFollowingTail)
        }

    /**
     * When the command that owned the settle then fails, the fallback is where the gesture ended,
     * not the anchor captured when the finger first landed (#2727).
     */
    @Test
    fun failedCommandFallsBackToWhereTheGestureEnded() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val engineAnswered = CompletableDeferred<Unit>()
            var jumpResult = true
            coordinator.onUserGestureStarted(anchor(messageId = "pressed", listIndex = 10, pixelOffset = 24))
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    jumpResult =
                        coordinator.programmaticJump(
                            targetMessageId = null,
                            reason = ConversationScrollReason.UnreadTail,
                            resultingMode = ConversationScrollMode.FollowingTail,
                        ) {
                            engineAnswered.await()
                            throw CancellationException("newest edge was not available")
                        }
                }
            runCurrent()
            val released = anchor(messageId = "released", listIndex = 3, pixelOffset = 8)
            coordinator.onUserGestureSettled(released, nearBottom = false)
            assertTrue(
                "the owning command keeps its transient mode",
                coordinator.mode is ConversationScrollMode.ProgrammaticJump,
            )

            engineAnswered.complete(Unit)
            jump.join()

            assertFalse(jumpResult)
            assertTrue(writer.writes.isEmpty())
            assertEquals(ConversationScrollMode.ReadingHistory("released", 8), coordinator.mode)
            assertEquals("released", coordinator.bookmark(released).anchor.messageId)
        }

    /**
     * A command that finishes before the delayed settle keeps its result, the settle only confirms
     * the live geometry.
     */
    @Test
    fun commandFinishingBeforeTheDelayedSettleKeepsItsResult() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            coordinator.onUserGestureStarted(anchor(messageId = "pressed", listIndex = 10, pixelOffset = 24))
            val completed =
                coordinator.programmaticJump(
                    targetMessageId = null,
                    reason = ConversationScrollReason.JumpToNewest,
                    resultingMode = ConversationScrollMode.FollowingTail,
                ) { scrollToTail(0) }
            assertTrue(completed)
            assertTrue(coordinator.isFollowingTail)

            coordinator.onUserGestureSettled(
                anchor(messageId = "newest", listIndex = 0, pixelOffset = 0),
                nearBottom = true,
            )

            assertEquals(listOf(ScrollWrite.Snap(0, 0)), writer.writes)
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
            assertTrue(coordinator.isFollowingTail)
        }

    @Test
    fun paginationAndHeaderInsertionResolveTheSameMessageIdAndOffset() =
        runTest {
            val writer = RecordingScrollWriter()
            val anchor = anchor(messageId = "reader", itemId = "msg:reader", listIndex = 8, pixelOffset = 33)
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 33),
                )
            coordinator.settleReadingAt(anchor)

            coordinator.reanchorReadingHistory(resolveAnchorIndex = { saved ->
                assertEquals("reader", saved.messageId)
                assertEquals("msg:reader", saved.itemId)
                23
            })

            assertEquals(listOf(ScrollWrite.Snap(23, 33)), writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 33), coordinator.mode)
        }

    @Test
    fun initialHistoryAnchorCommitsAgainOnlyAfterTargetGeometryIsStable() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 33),
                )
            val layouts =
                listOf(
                    ConversationInitialAnchorLayout(viewportHeight = 0, targetItemSize = null),
                    ConversationInitialAnchorLayout(viewportHeight = 600, targetItemSize = 240),
                    ConversationInitialAnchorLayout(viewportHeight = 600, targetItemSize = 240),
                )
            var frame = -1

            val committed =
                coordinator.commitInitialAnchor(
                    targetMessageId = "reader",
                    reason = ConversationScrollReason.SavedRestore,
                    resultingMode = ConversationScrollMode.ReadingHistory("reader", 33),
                    targetIndex = 18,
                    pixelOffset = 33,
                    captureLayout = { layouts[frame.coerceAtLeast(0)] },
                    maxSettleFrames = layouts.size,
                    awaitFrame = { frame++ },
                )

            assertTrue(committed)
            assertEquals(
                listOf(
                    ScrollWrite.Snap(18, 33),
                    ScrollWrite.Snap(18, 33),
                ),
                writer.writes,
            )
        }

    @Test
    fun initialAnchorDoesNotCommitWhenLayoutNeverStabilizes() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var targetSize = 100

            val committed =
                coordinator.commitInitialAnchor(
                    targetMessageId = null,
                    reason = ConversationScrollReason.InitialAnchor,
                    resultingMode = ConversationScrollMode.FollowingTail,
                    targetIndex = 24,
                    captureLayout = {
                        ConversationInitialAnchorLayout(
                            viewportHeight = 600,
                            targetItemSize = targetSize++,
                        )
                    },
                    maxSettleFrames = 3,
                    awaitFrame = {},
                )

            assertFalse(committed)
            assertEquals(listOf(ScrollWrite.Snap(24, 0)), writer.writes)
        }

    @Test
    fun initialTailAnchorCommitsAfterTheFirstMeasuredFrame() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var frames = 0

            val committed =
                coordinator.commitInitialTailAnchor(
                    targetIndex = 5,
                    captureLayout = {
                        ConversationInitialAnchorLayout(
                            viewportHeight = 720,
                            targetItemSize = 4,
                        )
                    },
                    awaitFrame = { frames++ },
                )

            assertTrue(committed)
            assertEquals(1, frames)
            assertEquals(listOf(ScrollWrite.Snap(5, 0)), writer.writes)
        }

    @Test
    fun postInitialReanchorGateIgnoresCommittedStartupBaseline() {
        val gate = ConversationPostInitialReanchorGate()
        val initial =
            ConversationTimelineStructure(
                rowKeys = listOf("msg:1" to "1", "msg:2" to "2"),
                olderHeaderCount = 0,
            )

        assertFalse(gate.onStructure(initial))
        assertFalse(gate.onViewportHeight(600))

        gate.commit(initial, viewportHeight = 600)

        assertFalse(gate.onStructure(initial))
        assertFalse(gate.onViewportHeight(600))
        assertTrue(
            gate.onStructure(
                initial.copy(rowKeys = initial.rowKeys + ("msg:3" to "3")),
            ),
        )
        assertTrue(gate.onViewportHeight(540))
    }

    @Test
    fun newMessageArrivalDoesNotFollowTailWhileReadingHistory() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 12),
                )

            val followed =
                coordinator.followTailIfAllowed(
                    resolveTailIndex = { 101 },
                    reason = ConversationScrollReason.NewMessage,
                    frameCount = 1,
                    awaitFrame = {},
                )

            assertFalse(followed)
            assertTrue(writer.writes.isEmpty())
        }

    @Test
    fun searchJumpCanRestoreThePriorLogicalAnchorAfterRowsShift() =
        runTest {
            val writer = RecordingScrollWriter()
            val prior = anchor(messageId = "reader", itemId = "msg:reader", listIndex = 12, pixelOffset = 48)
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 48),
                )
            val bookmark = coordinator.bookmark(prior)

            coordinator.programmaticJump(
                targetMessageId = "match",
                reason = ConversationScrollReason.Search,
            ) {
                animateScrollToItem(40, 120)
            }
            coordinator.settleReadingAt(anchor(messageId = "match", listIndex = 40, pixelOffset = 120))
            assertEquals(ConversationScrollMode.ReadingHistory("match", 120), coordinator.mode)
            assertFalse(coordinator.isFollowingTail)
            val closeSearchIntent = coordinator.intentToken

            coordinator.restoreBookmark(bookmark, expectedIntent = closeSearchIntent) { saved ->
                assertEquals("reader", saved.messageId)
                27
            }

            assertEquals(
                listOf(
                    ScrollWrite.Snap(30, 0),
                    ScrollWrite.Animate(40, 120),
                    ScrollWrite.Snap(27, 48),
                ),
                writer.writes,
            )
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 48), coordinator.mode)
        }

    @Test
    fun jumpToNewestAlwaysAnimatesToThePhysicalBottomAndFollowsTail() =
        runTest {
            listOf(
                ConversationScrollMode.FollowingTail,
                ConversationScrollMode.ReadingHistory("read-anchor", 14),
                ConversationScrollMode.ReadingHistory("missing-anchor", 14),
                ConversationScrollMode.ReadingHistory(null, 14),
            ).forEach { initialMode ->
                val writer = RecordingScrollWriter()
                val coordinator =
                    ConversationScrollCoordinator(
                        writer = writer,
                        initialMode = initialMode,
                    )

                val jumped = coordinator.jumpToNewest(targetIndex = 88)

                assertTrue(jumped)
                assertEquals(
                    listOf(
                        ScrollWrite.Snap(88, 0),
                    ),
                    writer.writes,
                )
                assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
                assertTrue(coordinator.isFollowingTail)
            }
        }

    /** A far tail lands in one snap; a tail index that moved during the snap gets one corrective snap. */
    @Test
    fun farJumpToNewestSnapsOnceAndCorrectsAMovedTail() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var resolutions = 0

            val completed =
                coordinator.jumpToNewest(targetIndex = 88) {
                    resolutions += 1
                    if (resolutions == 1) 88 else 89
                }

            assertTrue(completed)
            assertEquals(listOf(ScrollWrite.Snap(88, 0), ScrollWrite.Snap(89, 0)), writer.writes)
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
        }

    /** A tail already within ten rows keeps its animation. */
    @Test
    fun nearJumpToNewestStillAnimates() =
        runTest {
            val writer = RecordingScrollWriter().apply { firstVisibleItemIndex = 6 }
            val coordinator = ConversationScrollCoordinator(writer)

            assertTrue(coordinator.jumpToNewest(targetIndex = 0))
            assertEquals(listOf(ScrollWrite.Animate(0, 0)), writer.writes)
        }

    @Test
    fun jumpToUnreadOrNewest_topAlignsUnreadThenSecondTapFollowsTail() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 14),
                )
            var prepareTailCalls = 0

            val firstOutcome =
                coordinator.jumpToUnreadOrNewest(
                    pendingUnreadMessageId = "unread",
                    resolveUnreadIndex = { 40 },
                    isUnreadTopAligned = { writer.firstVisibleItemIndex == 40 },
                    readUnreadLayout = shortUnreadRowLayout,
                    awaitLayout = {},
                    prepareTail = {
                        prepareTailCalls += 1
                        true
                    },
                    resolveTailIndex = { 88 },
                )

            val firstStage = listOf(ScrollWrite.Snap(30, 0), ScrollWrite.Animate(40, SHORT_UNREAD_READING_START))
            assertEquals(ConversationJumpToNewestOutcome.UnreadStart, firstOutcome)
            assertEquals(firstStage, writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("unread", 0), coordinator.mode)
            assertEquals(0, prepareTailCalls)
            val followedNewArrival =
                coordinator.followTailIfAllowed(
                    resolveTailIndex = { 89 },
                    reason = ConversationScrollReason.NewMessage,
                    awaitFrame = {},
                )
            assertFalse(followedNewArrival)

            val secondOutcome =
                coordinator.jumpToUnreadOrNewest(
                    pendingUnreadMessageId = null,
                    resolveUnreadIndex = { null },
                    isUnreadTopAligned = { false },
                    readUnreadLayout = shortUnreadRowLayout,
                    awaitLayout = {},
                    prepareTail = {
                        prepareTailCalls += 1
                        true
                    },
                    resolveTailIndex = { 88 },
                )

            assertEquals(ConversationJumpToNewestOutcome.Tail, secondOutcome)
            assertEquals(firstStage + ScrollWrite.Snap(88, 0), writer.writes)
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
            assertEquals(1, prepareTailCalls)
        }

    /** A tall row is scrolled by its overhang past the viewport, so its beginning still meets the top. */
    @Test
    fun jumpToUnreadOrNewest_placesATallUnreadRowAtItsBeginning() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 14),
                )

            val outcome =
                coordinator.jumpToUnreadOrNewest(
                    pendingUnreadMessageId = "unread",
                    resolveUnreadIndex = { 40 },
                    isUnreadTopAligned = { writer.firstVisibleItemIndex == 40 },
                    readUnreadLayout = { ConversationMentionJumpLayout(UNREAD_VIEWPORT_END, 800) },
                    awaitLayout = {},
                    resolveTailIndex = { 88 },
                )

            assertEquals(ConversationJumpToNewestOutcome.UnreadStart, outcome)
            assertEquals(
                listOf(ScrollWrite.Snap(30, 0), ScrollWrite.Animate(40, 800 - UNREAD_VIEWPORT_END)),
                writer.writes,
            )
        }

    /** An unread row that never becomes measurable cannot be top-aligned, so the same tap reaches the tail. */
    @Test
    fun jumpToUnreadOrNewest_unmeasurableUnreadRowFallsThroughToTail() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)

            val outcome =
                coordinator.jumpToUnreadOrNewest(
                    pendingUnreadMessageId = "unread",
                    resolveUnreadIndex = { 40 },
                    isUnreadTopAligned = { false },
                    readUnreadLayout = { ConversationMentionJumpLayout(UNREAD_VIEWPORT_END, null) },
                    awaitLayout = {},
                    resolveTailIndex = { 88 },
                )

            assertEquals(ConversationJumpToNewestOutcome.Tail, outcome)
            assertEquals(ScrollWrite.Snap(88, 0), writer.writes.last())
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
        }

    @Test
    fun jumpToUnreadOrNewest_doesNotClaimTailWhenNewestPageCannotLoad() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 14),
                )

            val outcome =
                coordinator.jumpToUnreadOrNewest(
                    pendingUnreadMessageId = null,
                    resolveUnreadIndex = { null },
                    isUnreadTopAligned = { false },
                    readUnreadLayout = shortUnreadRowLayout,
                    awaitLayout = {},
                    prepareTail = { false },
                    resolveTailIndex = { 88 },
                )

            assertEquals(ConversationJumpToNewestOutcome.Cancelled, outcome)
            assertEquals(emptyList<ScrollWrite>(), writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 14), coordinator.mode)
        }
}
