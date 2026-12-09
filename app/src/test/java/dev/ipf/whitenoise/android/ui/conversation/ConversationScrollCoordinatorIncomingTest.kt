package dev.ipf.whitenoise.android.ui.conversation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // Scenarios share one coordinator fixture; split by topic from a larger suite.
class ConversationScrollCoordinatorIncomingTest : ConversationScrollCoordinatorTestSupport() {
    @Test
    fun userGestureCancelsNewestPreparationBeforeItCanJump() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = readingCoordinator(writer, "reader", 14)
            val preparationStarted = CompletableDeferred<Unit>()
            val releasePreparation = CompletableDeferred<Unit>()
            var outcome: ConversationJumpToNewestOutcome? = null
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    outcome =
                        coordinator.jumpToUnreadOrNewest(
                            pendingUnreadMessageId = null,
                            resolveUnreadIndex = { null },
                            isUnreadTopAligned = { false },
                            readUnreadLayout = shortUnreadRowLayout,
                            awaitLayout = {},
                            prepareTail = {
                                preparationStarted.complete(Unit)
                                releasePreparation.await()
                                true
                            },
                            resolveTailIndex = { 88 },
                        )
                }
            preparationStarted.await()
            coordinator.onUserGestureStarted(anchor(messageId = "gesture", listIndex = 12, pixelOffset = 7))
            jump.join()
            assertEquals(ConversationJumpToNewestOutcome.Cancelled, outcome)
            assertEquals(emptyList<ScrollWrite>(), writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("gesture", 7), coordinator.mode)
        }

    @Test
    fun jumpToUnreadOrNewest_alreadyAlignedOrMissingTargetFallsThroughToTail() =
        runTest {
            listOf(true, false).forEach { targetIsAligned ->
                val writer = RecordingScrollWriter()
                val coordinator = ConversationScrollCoordinator(writer)
                val outcome =
                    coordinator.jumpToUnreadOrNewest(
                        pendingUnreadMessageId = "unread",
                        resolveUnreadIndex = { if (targetIsAligned) 40 else null },
                        isUnreadTopAligned = { targetIsAligned },
                        readUnreadLayout = shortUnreadRowLayout,
                        awaitLayout = {},
                        resolveTailIndex = { 88 },
                    )
                assertEquals(ConversationJumpToNewestOutcome.Tail, outcome)
                assertEquals(listOf(ScrollWrite.Snap(88, 0)), writer.writes)
                assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
            }
        }

    @Test
    fun jumpToUnreadOrNewest_completedButUnalignedTargetFallsThroughToTail() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = readingCoordinator(writer, "reader", 14)
            val outcome =
                coordinator.jumpToUnreadOrNewest(
                    pendingUnreadMessageId = "unread",
                    resolveUnreadIndex = { 40 },
                    isUnreadTopAligned = { false },
                    readUnreadLayout = shortUnreadRowLayout,
                    awaitLayout = {},
                    resolveTailIndex = { 88 },
                )
            assertEquals(ConversationJumpToNewestOutcome.Tail, outcome)
            assertEquals(
                listOf(
                    ScrollWrite.Snap(30, 0),
                    ScrollWrite.Animate(40, SHORT_UNREAD_READING_START),
                    ScrollWrite.Snap(88, 0),
                ),
                writer.writes,
            )
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
        }

    @Test
    fun explicitNavigationRetiresUnreadStackButLayoutReanchorsDoNot() =
        runTest {
            var retireCount = 0
            val coordinator =
                ConversationScrollCoordinator(
                    writer = RecordingScrollWriter(),
                    onExplicitNavigation = { retireCount++ },
                )
            coordinator.programmaticJump(targetMessageId = null, reason = ConversationScrollReason.ViewportChange) {
                animateScrollToItem(1)
            }
            coordinator.programmaticJump(targetMessageId = null, reason = ConversationScrollReason.Search) {
                animateScrollToItem(2)
            }
            coordinator.programmaticJump(targetMessageId = null, reason = ConversationScrollReason.Send) {
                animateScrollToItem(3)
            }
            assertEquals(2, retireCount)
        }

    @Test
    fun userDragCancelsUnreadJumpWithoutReportingItConsumed() =
        runTest {
            val writer = BlockingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var outcome: ConversationJumpToNewestOutcome? = null
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    outcome =
                        coordinator.jumpToUnreadOrNewest(
                            pendingUnreadMessageId = "unread",
                            resolveUnreadIndex = { 40 },
                            isUnreadTopAligned = { false },
                            readUnreadLayout = shortUnreadRowLayout,
                            awaitLayout = {},
                            resolveTailIndex = { 88 },
                        )
                }
            writer.writeStarted.await()
            coordinator.onUserGestureStarted(anchor(messageId = "reader", listIndex = 12, pixelOffset = 24))
            jump.join()
            assertFalse(jump.isCancelled)
            assertEquals(ConversationJumpToNewestOutcome.Cancelled, outcome)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 24), coordinator.mode)
        }

    @Test
    fun userDragCancelsAlignedUnreadTailJumpWithoutReportingItConsumed() =
        runTest {
            val writer = BlockingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var outcome: ConversationJumpToNewestOutcome? = null
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    outcome =
                        coordinator.jumpToUnreadOrNewest(
                            pendingUnreadMessageId = "unread",
                            resolveUnreadIndex = { 40 },
                            isUnreadTopAligned = { true },
                            readUnreadLayout = shortUnreadRowLayout,
                            awaitLayout = {},
                            resolveTailIndex = { 88 },
                        )
                }
            writer.writeStarted.await()
            coordinator.onUserGestureStarted(anchor(messageId = "unread", listIndex = 40))
            jump.join()
            assertFalse(jump.isCancelled)
            assertEquals(ConversationJumpToNewestOutcome.Cancelled, outcome)
            assertEquals(ConversationScrollMode.ReadingHistory("unread", 0), coordinator.mode)
        }

    @Test
    fun newerExplicitCommandCancelsUnreadJumpAndRetiresItsIntent() =
        runTest {
            val writer = BlockingScrollWriter()
            var retireCount = 0
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 14),
                    onExplicitNavigation = { retireCount++ },
                )
            var unreadOutcome: ConversationJumpToNewestOutcome? = null
            val unreadJump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    unreadOutcome =
                        coordinator.jumpToUnreadOrNewest(
                            pendingUnreadMessageId = "unread",
                            resolveUnreadIndex = { 40 },
                            isUnreadTopAligned = { false },
                            readUnreadLayout = shortUnreadRowLayout,
                            awaitLayout = {},
                            resolveTailIndex = { 88 },
                        )
                }
            writer.writeStarted.await()
            var searchCompleted = false
            val searchJump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    searchCompleted =
                        coordinator.programmaticJump(
                            targetMessageId = "search-result",
                            reason = ConversationScrollReason.Search,
                        ) {
                            scrollToItem(12)
                        }
                }
            writer.releaseWrite.complete(Unit)
            unreadJump.join()
            searchJump.join()
            assertEquals(ConversationJumpToNewestOutcome.Cancelled, unreadOutcome)
            assertTrue(searchCompleted)
            assertEquals(1, retireCount)
        }

    @Test
    fun delayedSearchRestoreCannotOverrideANewerUserGesture() =
        runTest {
            val writer = RecordingScrollWriter()
            val prior = anchor(messageId = "prior", listIndex = 12, pixelOffset = 48)
            val coordinator = readingCoordinator(writer, "prior", 48)
            coordinator.settleReadingAt(prior)
            val bookmark = coordinator.bookmark(prior)
            coordinator.settleReadingAt(anchor(messageId = "search-match", listIndex = 40, pixelOffset = 120))
            val closeSearchIntent = coordinator.intentToken
            val releasePaging = CompletableDeferred<Unit>()
            var restored = true
            val delayedRestore =
                launch {
                    releasePaging.await()
                    restored =
                        coordinator.restoreBookmark(
                            bookmark = bookmark,
                            expectedIntent = closeSearchIntent,
                            resolveAnchorIndex = { 27 },
                        )
                }
            val newerAnchor = anchor(messageId = "newer", listIndex = 55, pixelOffset = 6)
            coordinator.onUserGestureStarted(newerAnchor)
            coordinator.onUserGestureSettled(newerAnchor, nearBottom = false)
            releasePaging.complete(Unit)
            delayedRestore.join()
            assertFalse(restored)
            assertTrue(writer.writes.isEmpty())
            assertEquals(ConversationScrollMode.ReadingHistory("newer", 6), coordinator.mode)
        }

    @Test
    fun tailFollowCannotSupersedeAnExplicitProgrammaticJump() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val releaseJump = CompletableDeferred<Unit>()
            val jump =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    coordinator.programmaticJump(
                        targetMessageId = "history",
                        reason = ConversationScrollReason.Reply,
                    ) {
                        releaseJump.await()
                        animateScrollToItem(20, 60)
                    }
                }
            val followed =
                coordinator.followTailIfAllowed(
                    resolveTailIndex = { 99 },
                    reason = ConversationScrollReason.NewMessage,
                    awaitFrame = {},
                )
            releaseJump.complete(Unit)
            jump.join()
            assertFalse(followed)
            assertEquals(listOf(ScrollWrite.Snap(10, 0), ScrollWrite.Animate(20, 60)), writer.writes)
        }

    @Test
    fun activeUserGestureBlocksHydrationReanchor() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            coordinator.onUserGestureStarted(anchor(messageId = "reader", listIndex = 14, pixelOffset = 5))
            val restored = coordinator.reanchorReadingHistory { 30 }
            assertFalse(restored)
            assertTrue(writer.writes.isEmpty())
        }

    @Test
    fun laterPauseCancelsPendingResumeRestore() =
        runTest {
            val coordinator = ResumeScrollRestoreCoordinator()
            val started = CompletableDeferred<Unit>()
            val releaseRestore = CompletableDeferred<Unit>()
            var restored = false
            coordinator.launchResumeWork(this) {
                started.complete(Unit)
                releaseRestore.await()
                restored = true
            }
            started.await()
            coordinator.cancel()
            releaseRestore.complete(Unit)
            runCurrent()
            assertFalse(restored)
        }

    @Test
    fun replacementResumeCancelsPriorRestore() =
        runTest {
            val coordinator = ResumeScrollRestoreCoordinator()
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            var firstRestored = false
            var replacementRestored = false
            coordinator.launchResumeWork(this) {
                firstStarted.complete(Unit)
                releaseFirst.await()
                firstRestored = true
            }
            firstStarted.await()
            coordinator.launchResumeWork(this) {
                replacementRestored = true
            }
            releaseFirst.complete(Unit)
            runCurrent()
            assertFalse(firstRestored)
            assertTrue(replacementRestored)
        }

    /** An oversized incoming landing is retained: later follows, settles and appends leave its beginning in place. */
    @Test
    fun incomingReadingStartLandingSurvivesLaterTailCorrections() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(900, 80, 80))
            list.settle(index = 1)
            val coordinator = ConversationScrollCoordinator(list)
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("long")),
                    probeFor = { list.probe { 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                )
            val revealed = outcome as ConversationIncomingAppendOutcome.RevealedReadingStart
            assertEquals(ConversationReadingStartPlacement(0, 300), revealed.placement)
            assertEquals(ConversationScrollMode.ReadingHistory("long", 300), coordinator.mode)
            assertEquals(listOf(0 to 0, 0 to 300), list.writes)
            assertFalse(coordinator.followTailIfAllowed({ 0 }, ConversationScrollReason.NewMessage, frameCount = 0))
            assertFalse(
                coordinator.settleTailAfterLayoutChange(
                    resolveTailIndex = { 0 },
                    captureLayout = { ConversationTailLayout(900, 0, 900, 600) },
                    awaitFrame = list::frame,
                ),
            )
            assertEquals(
                ConversationIncomingAppendOutcome.NotFollowing,
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("later")),
                    probeFor = { list.probe { 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                ),
            )
            assertEquals(listOf(0 to 0, 0 to 300), list.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("long", 300), coordinator.mode)
        }

    /** An in-flight passive tail correction does not make a tall arrival's landing look like history reading. */
    @Test
    fun anIncomingLandingDuringAPassiveTailCorrectionStillRevealsTheBeginning() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(900, 80, 80))
            list.settle(index = 1)
            val coordinator = ConversationScrollCoordinator(list)
            val correctionFrame = CompletableDeferred<Unit>()
            val correction =
                async {
                    coordinator.followTailIfAllowed(
                        resolveTailIndex = { 0 },
                        reason = ConversationScrollReason.NewMessage,
                        awaitFrame = { correctionFrame.await() },
                    )
                }
            runCurrent()
            assertEquals(
                ConversationScrollMode.ProgrammaticJump(null, ConversationScrollReason.NewMessage),
                coordinator.mode,
            )
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("long")),
                    probeFor = { list.probe { 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                )
            val revealed = outcome as ConversationIncomingAppendOutcome.RevealedReadingStart
            assertEquals(ConversationReadingStartPlacement(0, 300), revealed.placement)
            assertFalse("the superseded correction reports no settle", correction.await())
            assertEquals(ConversationScrollMode.ReadingHistory("long", 300), coordinator.mode)
        }

    /** An explicit jump in flight, such as a mention, keeps refusing an incoming landing that would override it. */
    @Test
    fun anIncomingLandingDuringExplicitNavigationIsNotTaken() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(900, 80, 80))
            list.settle(index = 1)
            val coordinator = ConversationScrollCoordinator(list)
            val jumpFrame = CompletableDeferred<Unit>()
            val jump =
                async {
                    coordinator.programmaticJump(
                        targetMessageId = "mention",
                        reason = ConversationScrollReason.Mention,
                    ) { jumpFrame.await() }
                }
            runCurrent()
            assertEquals(
                ConversationIncomingAppendOutcome.NotFollowing,
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("long")),
                    probeFor = { list.probe { 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                ),
            )
            jumpFrame.complete(Unit)
            assertTrue(jump.await())
        }

    /** A drag while the appended row is still being measured supersedes the landing before any reading-start write. */
    @Test
    fun dragDuringIncomingMeasurementSupersedesTheLanding() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(900, 80))
            list.settle(index = 1)
            val coordinator = ConversationScrollCoordinator(list)
            var frames = 0
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("long")),
                    probeFor = { list.probe { 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = {
                        frames++
                        if (frames == 2) coordinator.onUserGestureStarted(anchor("older", listIndex = 1))
                        list.frame()
                    },
                )
            assertEquals(ConversationIncomingAppendOutcome.Superseded, outcome)
            assertEquals(listOf(0 to 0), list.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("older", 0), coordinator.mode)
        }

    /** A reader above the newest edge is never moved by an incoming append, however tall it is. */
    @Test
    fun historyReaderIsNotMovedByAnOversizedIncomingAppend() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(900, 80, 80))
            val coordinator =
                ConversationScrollCoordinator(list, ConversationScrollMode.ReadingHistory("older", 0))
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("long")),
                    probeFor = { list.probe { 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                )
            assertEquals(ConversationIncomingAppendOutcome.NotFollowing, outcome)
            assertTrue(list.writes.isEmpty())
        }

    /** A burst lands on its first oversized incoming row, so newer rows below it stay readable downward. */
    @Test
    fun burstLandsOnItsFirstOversizedIncomingRow() =
        runTest {
            // Newest first: a short newer row at 0, the oversized older arrival at 1, earlier history above.
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(100, 700, 80))
            list.settle(index = 2)
            val coordinator = ConversationScrollCoordinator(list)
            val ids = listOf("first", "second")
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = ids.map(::incoming),
                    probeFor = { candidate -> list.probe { if (candidate.messageId == "first") 1 else 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                )
            val revealed = outcome as ConversationIncomingAppendOutcome.RevealedReadingStart
            assertEquals("first", revealed.anchor.messageId)
            assertEquals(listOf(0 to 0, 1 to 100), list.writes)
        }

    /** A later tall arrival pushing the first tall row offscreen still lands at that first row's beginning. */
    @Test
    fun burstLandsOnItsFirstRowWhenALaterTallRowPushesItOffScreen() =
        runTest {
            assertBurstLandsOnFirstRow(
                heightsPx = listOf(700, 900, 80),
                expectedWrites = listOf(0 to 0, 1 to 0, 1 to 300),
            )
        }

    /** Known limit: a tall first row hidden behind a viewport-filling newer row keeps the single tail write. */
    @Test
    fun oversizedRowHiddenBehindAFittingNewestRowKeepsTheTail() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(600, 900, 80))
            list.settle(index = 2)
            val coordinator = ConversationScrollCoordinator(list)
            val outcome = appendBurst(coordinator, list, listOf("first", "second"))
            assertEquals(ConversationIncomingAppendOutcome.FollowedTail, outcome)
            assertEquals(listOf(0 to 0), list.writes)
            assertTrue(coordinator.isFollowingTail)
        }

    /** A burst of rows that each fit keeps the tail even when the first row's top is clipped. */
    @Test
    fun burstOfShortRowsKeepsFollowingTheTail() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(400, 300, 80))
            list.settle(index = 2)
            val outcome = appendBurst(ConversationScrollCoordinator(list), list, listOf("first", "second"))
            assertEquals(ConversationIncomingAppendOutcome.FollowedTail, outcome)
            assertEquals(listOf(0 to 0), list.writes)
        }

    /** A short first row pushed offscreen by a later oversized row is where the burst lands. */
    @Test
    fun burstLandsOnAShortFirstRowPushedAboveByALaterOversizedRow() =
        runTest {
            assertBurstLandsOnFirstRow(
                heightsPx = listOf(900, 300, 80),
                expectedWrites = listOf(0 to 0, 1 to 0, 1 to -300),
            )
        }

    /** A short burst overflowing the viewport keeps the single tail write, with no measuring scroll. */
    @Test
    fun overflowingShortBurstMakesOnlyTheTailWrite() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(300, 300, 300, 80))
            list.settle(index = 3)
            val coordinator = ConversationScrollCoordinator(list)
            val outcome = appendBurst(coordinator, list, listOf("first", "second", "third"))
            assertEquals(ConversationIncomingAppendOutcome.FollowedTail, outcome)
            assertEquals(listOf(0 to 0), list.writes)
            assertTrue(coordinator.isFollowingTail)
        }

    /** A burst of short rows that fits together keeps the single physical-tail write. */
    @Test
    fun fittingBurstKeepsFollowingTheTail() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(200, 200, 80))
            list.settle(index = 2)
            val coordinator = ConversationScrollCoordinator(list)
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("first"), incoming("second")),
                    probeFor = { candidate -> list.probe { if (candidate.messageId == "first") 1 else 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                )
            assertEquals(ConversationIncomingAppendOutcome.FollowedTail, outcome)
            assertEquals(listOf(0 to 0), list.writes)
        }

    /** An append with no incoming rows, such as an accepted own send, keeps the single physical-tail write. */
    @Test
    fun appendWithoutIncomingRowsKeepsTheTailFollow() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(900, 80))
            list.settle(index = 1)
            val coordinator = ConversationScrollCoordinator(list)
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = emptyList(),
                    probeFor = { list.probe { 0 } },
                    resolveTailIndex = { 0 },
                    awaitFrame = list::frame,
                )
            assertEquals(ConversationIncomingAppendOutcome.FollowedTail, outcome)
            assertEquals(listOf(0 to 0), list.writes)
            assertTrue(coordinator.isFollowingTail)
        }

    /** A row that is never measured within the bounded wait keeps ordinary tail following. */
    @Test
    fun unmeasuredIncomingRowFallsBackToTheTailWithinItsFrameBudget() =
        runTest {
            val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = listOf(900, 80))
            val coordinator = ConversationScrollCoordinator(list)
            var frames = 0
            val outcome =
                coordinator.followAppendOrRevealIncomingStart(
                    candidates = listOf(incoming("long")),
                    probeFor = { ConversationReadingStartProbe({ 0 }, { ConversationMentionJumpLayout(600, null) }) },
                    resolveTailIndex = { 0 },
                    maxMeasureFrames = 3,
                    awaitFrame = { frames++ },
                )
            assertEquals(ConversationIncomingAppendOutcome.FollowedTail, outcome)
            assertEquals(4, frames)
            assertEquals(listOf(0 to 0), list.writes)
        }

    @Test
    fun distantGlobalSearchResultSnapsNearThenAnimatesOnlyTheLastRows() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(writer = writer, initialMode = ConversationScrollMode.FollowingTail)
            val landed =
                coordinator.programmaticJump(
                    targetMessageId = "result",
                    reason = ConversationScrollReason.FocusMessage,
                ) {
                    animateScrollToItem(900, 64)
                }
            assertTrue(landed)
            assertEquals(listOf(ScrollWrite.Snap(890, 0), ScrollWrite.Animate(900, 64)), writer.writes)
        }

    /** A newer result tap supersedes a landing still in flight; only the newest landing writes or settles. */
    @Test
    fun newerGlobalSearchResultSupersedesTheLandingInFlight() =
        runTest {
            val blocking = BlockingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(writer = blocking, initialMode = ConversationScrollMode.FollowingTail)
            val first =
                async {
                    coordinator.programmaticJump("first", ConversationScrollReason.FocusMessage) {
                        animateScrollToItem(5)
                    }
                }
            blocking.writeStarted.await()
            val second =
                async {
                    coordinator.programmaticJump("second", ConversationScrollReason.FocusMessage) { Unit }
                }
            runCurrent()
            blocking.releaseWrite.complete(Unit)
            assertFalse("the superseded landing never settles", first.await())
            assertTrue(second.await())
        }

    /** After a landing moved the window onto a gone target, the reader's anchor is no longer in the window. */
    @Test
    fun restoreAfterAMovedWindowReloadsTheAnchorInsteadOfUsingItsOldIndex() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = readingCoordinator(writer, "reader", 48)
            val bookmark = coordinator.bookmark(anchor(messageId = "reader", listIndex = 12, pixelOffset = 48))
            // The landing's window jump replaced the window around the dead target: "reader" is no longer in it.
            val window = mutableMapOf("dead" to 3)
            var reloads = 0
            val restored =
                coordinator.restoreReaderAfterLanding(
                    bookmark = bookmark,
                    ownsNavigation = { true },
                    resolveAnchorIndex = { saved -> saved.messageId?.let(window::get) },
                    rematerialize = { id ->
                        reloads++
                        window.clear()
                        window[id] = 31
                        true
                    },
                    returnToNewest = { error("a reader in history does not return to the newest rows") },
                )
            assertTrue(restored)
            assertEquals(1, reloads)
            assertEquals(listOf(ScrollWrite.Snap(31, 48)), writer.writes)
        }

    /** When the anchor cannot be loaded back, the reader stays put rather than landing on an arbitrary row. */
    @Test
    fun restoreThatCannotReloadTheAnchorWritesNothing() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = readingCoordinator(writer, "reader", 48)
            val bookmark = coordinator.bookmark(anchor(messageId = "reader", listIndex = 12, pixelOffset = 48))
            val restored =
                coordinator.restoreReaderAfterLanding(
                    bookmark = bookmark,
                    ownsNavigation = { true },
                    resolveAnchorIndex = { null },
                    rematerialize = { false },
                    returnToNewest = { error("not following the tail") },
                )
            assertFalse(restored)
            assertTrue(writer.writes.isEmpty())
        }

    /** A reader who was following the newest rows returns to them through the newest window, not an old index. */
    @Test
    fun restoreForATailFollowingReaderReturnsToTheNewestRows() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(writer = writer, initialMode = ConversationScrollMode.FollowingTail)
            val bookmark = coordinator.bookmark(anchor(messageId = "newest", listIndex = 0))
            var returnedToNewest = false
            val restored =
                coordinator.restoreReaderAfterLanding(
                    bookmark = bookmark,
                    ownsNavigation = { true },
                    resolveAnchorIndex = { null },
                    rematerialize = { error("the tail is restored through the newest window") },
                    returnToNewest = {
                        returnedToNewest = true
                        40
                    },
                )
            assertTrue(restored)
            assertTrue(returnedToNewest)
            assertTrue(coordinator.isFollowingTail)
            val indexes =
                writer.writes.map { write ->
                    when (write) {
                        is ScrollWrite.Snap -> write.index
                        is ScrollWrite.Animate -> write.index
                    }
                }
            assertEquals(setOf(40), indexes.toSet())
        }

    /** A drag while the anchor message is being loaded back wins: the restore scrolls nothing over it. */
    @Test
    fun aGestureDuringTheAnchorReloadCancelsTheRestore() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = readingCoordinator(writer, "reader", 48)
            val bookmark = coordinator.bookmark(anchor(messageId = "reader", listIndex = 12, pixelOffset = 48))
            val window = mutableMapOf<String, Int>()
            var owned = true
            val restored =
                coordinator.restoreReaderAfterLanding(
                    bookmark = bookmark,
                    ownsNavigation = { owned },
                    resolveAnchorIndex = { saved -> saved.messageId?.let(window::get) },
                    rematerialize = { id ->
                        window[id] = 31
                        // The reader drags while the window is reloading.
                        owned = false
                        true
                    },
                    returnToNewest = { error("not following the tail") },
                )
            assertFalse(restored)
            assertTrue(writer.writes.isEmpty())
        }

    /** A newer jump while the newest window is being reloaded wins: the tail restore scrolls nothing over it. */
    @Test
    fun aGestureDuringTheNewestReloadCancelsTheTailRestore() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(writer = writer, initialMode = ConversationScrollMode.FollowingTail)
            val bookmark = coordinator.bookmark(anchor(messageId = "newest", listIndex = 0))
            var owned = true
            val restored =
                coordinator.restoreReaderAfterLanding(
                    bookmark = bookmark,
                    ownsNavigation = { owned },
                    resolveAnchorIndex = { null },
                    rematerialize = { error("the tail is restored through the newest window") },
                    returnToNewest = {
                        owned = false
                        40
                    },
                )
            assertFalse(restored)
            assertTrue(writer.writes.isEmpty())
        }
}
