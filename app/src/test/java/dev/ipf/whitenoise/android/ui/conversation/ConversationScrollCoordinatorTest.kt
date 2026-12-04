package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.MessageAvailability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CancellationException

private const val UNREAD_VIEWPORT_END = 500
private const val SHORT_UNREAD_HEIGHT = 80

/** A short unread row's beginning meets the top of the clear viewport at its height less the viewport end. */
private const val SHORT_UNREAD_READING_START = SHORT_UNREAD_HEIGHT - UNREAD_VIEWPORT_END

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // Scroll state-machine invariants share one command/writer harness.
class ConversationScrollCoordinatorTest {
    @Test
    fun nextMeasureRequestDuringAnAcceptedSendKeepsItsSettleOwner() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val layoutReady = CompletableDeferred<Unit>()
            val reveal =
                async {
                    coordinator.revealSentAtLiveTail(
                        resolveTailIndex = { 0 },
                        awaitFrame = { layoutReady.await() },
                    )
                }
            runCurrent()
            assertEquals(ConversationScrollMode.ProgrammaticJump(null, ConversationScrollReason.Send), coordinator.mode)

            coordinator.requestAcceptedSendTailOnNextMeasure(0, replacesPlacedReadingStart = false)
            assertEquals(listOf(0), writer.nextMeasureRequests)
            assertFalse(reveal.isCompleted)

            layoutReady.complete(Unit)
            assertTrue(reveal.await())
            assertEquals(listOf(ScrollWrite.Snap(0, 0)), writer.writes)
        }

    @Test
    fun nextMeasureRequestSupersedesAPassiveCorrection() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val correction =
                async {
                    coordinator.followTailIfAllowed(
                        resolveTailIndex = { 2 },
                        reason = ConversationScrollReason.ViewportChange,
                        awaitFrame = { CompletableDeferred<Unit>().await() },
                    )
                }
            runCurrent()
            assertTrue(coordinator.isFollowingTailThroughPassiveCorrection)

            coordinator.requestAcceptedSendTailOnNextMeasure(0, replacesPlacedReadingStart = false)
            assertFalse(correction.await())
            assertEquals(listOf(0), writer.nextMeasureRequests)
            assertTrue(writer.writes.isEmpty())
        }

    @Test
    fun unmeasuredPublicationKeepsGateAndSafeAnchorUntilMeasurement() {
        val coordinator = ConversationScrollCoordinator(RecordingScrollWriter())
        val restore =
            ConversationForegroundRestoreBinding.begin(
                coordinator,
                ConversationForegroundSnapshot(
                    coordinator.bookmark(anchor(messageId = "reader", listIndex = 4)),
                    ConversationForegroundGeometry(720, 0, 96),
                ),
            )
        assertFalse(restore.releaseMeasuredFrame(true, false))
        assertTrue(coordinator.foregroundRestoreInProgress)
        assertTrue(coordinator.foregroundRestorePending)
        assertTrue(restore.releaseMeasuredFrame(true, true))
        assertFalse(coordinator.foregroundRestoreInProgress)
        assertTrue(coordinator.foregroundRestorePending)
    }

    @Test
    fun retainedPresentationRequiresSafeCurrentOwnerAndMeasurement() {
        val oldOwner = ConversationScrollCoordinator(RecordingScrollWriter())
        val currentOwner = ConversationScrollCoordinator(RecordingScrollWriter())
        val restore =
            ConversationForegroundRestoreBinding.begin(
                oldOwner,
                ConversationForegroundSnapshot(
                    oldOwner.bookmark(anchor(messageId = "reader", listIndex = 4)),
                    ConversationForegroundGeometry(720, 0, 96),
                ),
            )
        assertTrue(ConversationForegroundRestoreBinding.canPresentRetainedFrame(null, currentOwner, true))
        assertFalse(ConversationForegroundRestoreBinding.canPresentRetainedFrame(null, currentOwner, false))
        assertTrue(ConversationForegroundRestoreBinding.canPresentRetainedFrame(restore, oldOwner, true))
        assertFalse(ConversationForegroundRestoreBinding.canPresentRetainedFrame(restore, oldOwner, false))
        assertFalse(ConversationForegroundRestoreBinding.canPresentRetainedFrame(restore, currentOwner, true))
        assertFalse(restore.releaseMeasuredFrame(false, true))
        assertTrue(oldOwner.foregroundRestoreInProgress)
        assertTrue(oldOwner.foregroundRestorePending)
        assertTrue(restore.releaseMeasuredFrame(true, true))
        assertFalse(oldOwner.foregroundRestoreInProgress)
        assertTrue(oldOwner.foregroundRestorePending)
    }

    @Test
    fun replacementOwnerIsArmedAndOldOwnerCancellationCannotReleaseIt() {
        val oldOwner = ConversationScrollCoordinator(RecordingScrollWriter())
        val currentOwner = ConversationScrollCoordinator(RecordingScrollWriter())

        fun snapshot(owner: ConversationScrollCoordinator) =
            ConversationForegroundSnapshot(
                owner.bookmark(anchor(messageId = "reader", listIndex = 4)),
                ConversationForegroundGeometry(720, 0, 96),
            )
        val old = ConversationForegroundRestoreBinding.begin(oldOwner, snapshot(oldOwner))
        val current = old.resume(currentOwner) { snapshot(currentOwner) }
        old.cancel()
        assertFalse(oldOwner.foregroundRestorePending)
        assertTrue(currentOwner.foregroundRestoreInProgress)
        val newer = ConversationForegroundRestoreBinding.begin(currentOwner, snapshot(currentOwner))
        current.cancel()
        assertTrue(currentOwner.foregroundRestoreInProgress)
        newer.cancel()
        assertFalse(currentOwner.foregroundRestoreInProgress)
    }

    /** A late unsafe admission/deadline completion cannot retire a newer pause snapshot. */
    @Test
    fun tokenScopedCancellationCannotClearReplacementRestore() {
        val coordinator = ConversationScrollCoordinator(RecordingScrollWriter())
        val snapshot =
            ConversationForegroundSnapshot(
                coordinator.bookmark(anchor(messageId = "retained", listIndex = 4)),
                ConversationForegroundGeometry(720, 0, 96),
            )
        val old = coordinator.beginForegroundRestore(snapshot)
        val current = coordinator.beginForegroundRestore(snapshot)
        coordinator.cancelForegroundRestore(old)
        assertTrue(coordinator.foregroundRestoreInProgress)
        assertTrue(coordinator.foregroundRestorePending)
        coordinator.cancelForegroundRestore(current)
        assertFalse(coordinator.foregroundRestoreInProgress)
        assertFalse(coordinator.foregroundRestorePending)
    }

    @Test
    fun typingIntentCancelsAnAlreadyStartedForegroundCorrection() =
        runTest {
            val writer = BlockingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val geometry = ConversationForegroundGeometry(720, 0, 96)
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        coordinator.bookmark(anchor(messageId = "retained", listIndex = 4)),
                        geometry,
                    ),
                )
            coordinator.releaseForegroundRestoreGate(token)
            val correction =
                async {
                    coordinator.completeForegroundRestore(
                        token,
                        geometry.copy(viewportHeightPx = 500),
                        resolveAnchorIndex = { 4 },
                        resolveTailIndex = { 9 },
                    )
                }
            runCurrent()
            assertTrue(writer.writeStarted.isCompleted)
            coordinator.cancelForegroundRestoreForUserIntent()
            runCurrent()
            assertFalse(correction.await())
            assertFalse(coordinator.foregroundRestorePending)
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
        }

    @Test
    fun unchangedForegroundGeometryPerformsNoScrollWrite() =
        runTest {
            val writer = RecordingScrollWriter()
            val anchor = anchor(messageId = "reader", listIndex = 18, pixelOffset = 72)
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 72),
                )
            val geometry =
                ConversationForegroundGeometry(
                    viewportHeightPx = 720,
                    imeBottomPx = 0,
                    bottomChromeHeightPx = 96,
                )
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor),
                        geometry = geometry,
                        timelineStructure = timelineStructure("reader"),
                    ),
                )

            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = geometry,
                    resumedTimelineStructure = timelineStructure("reader"),
                    resolveAnchorIndex = { 31 },
                    resolveTailIndex = { 99 },
                )

            assertTrue(restored)
            assertTrue(writer.writes.isEmpty())
            assertFalse(coordinator.foregroundRestoreInProgress)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 72), coordinator.mode)
        }

    @Test
    fun changedForegroundGeometryPerformsOneTailCorrection() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val pausedGeometry =
                ConversationForegroundGeometry(
                    viewportHeightPx = 420,
                    imeBottomPx = 300,
                    bottomChromeHeightPx = 396,
                )
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "last", listIndex = 40)),
                        geometry = pausedGeometry,
                        timelineStructure = timelineStructure("last"),
                    ),
                )

            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = pausedGeometry.copy(viewportHeightPx = 720, imeBottomPx = 0),
                    resumedTimelineStructure = timelineStructure("last"),
                    resolveAnchorIndex = { 40 },
                    resolveTailIndex = { 42 },
                )

            assertTrue(restored)
            assertEquals(listOf(ScrollWrite.Snap(42, 0)), writer.writes)
            assertTrue(coordinator.isFollowingTail)
            assertFalse(coordinator.foregroundRestoreInProgress)
        }

    @Test
    fun changedForegroundGeometryKeepsThePresentationBlockedUntilCorrectionCompletes() =
        runTest {
            val writer = BlockingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val pausedGeometry = ConversationForegroundGeometry(720, 0, 96)
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "last", listIndex = 40)),
                        geometry = pausedGeometry,
                        timelineStructure = timelineStructure("last"),
                    ),
                )

            val completion =
                launch {
                    coordinator.completeForegroundRestore(
                        token = token,
                        resumedGeometry = pausedGeometry.copy(imeBottomPx = 280),
                        resumedTimelineStructure = timelineStructure("last"),
                        resolveAnchorIndex = { 40 },
                        resolveTailIndex = { 42 },
                    )
                }
            writer.writeStarted.await()

            assertTrue(
                "the root draw gate must remain closed while the one correction is suspended",
                coordinator.foregroundRestoreInProgress,
            )

            writer.releaseWrite.complete(Unit)
            completion.join()
            assertFalse(coordinator.foregroundRestoreInProgress)
        }

    @Test
    fun releasedGateKeepsTheDeferredCorrectionArmed() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val pausedGeometry = ConversationForegroundGeometry(420, 300, 396)
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "last", listIndex = 40)),
                        geometry = pausedGeometry,
                        timelineStructure = timelineStructure("last"),
                    ),
                )

            coordinator.releaseForegroundRestoreGate(token)

            assertFalse(coordinator.foregroundRestoreInProgress)
            assertTrue(coordinator.foregroundRestorePending)
            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = pausedGeometry.copy(viewportHeightPx = 720, imeBottomPx = 0),
                    resumedTimelineStructure = timelineStructure("last"),
                    resolveAnchorIndex = { 40 },
                    resolveTailIndex = { 42 },
                )

            assertTrue(restored)
            assertEquals(listOf(ScrollWrite.Snap(42, 0)), writer.writes)
        }

    @Test
    fun searchRetriesWhenForegroundRestoreFinishesBeforeTheCancelledCommandReturns() {
        assertSearchAfterFastForegroundRestore(userTookOver = false)
    }

    @Test
    fun searchYieldsToReadingIntentWhenForegroundRestoreFinishesFirst() {
        assertSearchAfterFastForegroundRestore(userTookOver = true)
    }

    private fun assertSearchAfterFastForegroundRestore(userTookOver: Boolean) =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val before = anchor(messageId = "paused", listIndex = 18)
            val geometry = ConversationForegroundGeometry(720, 0, 96)
            val originalIntent = coordinator.intentToken.revision
            var attempts = 0

            fun ownsSearch() = coordinator.intentToken.revision == originalIntent

            val search =
                async {
                    coordinator.placeSearchResultAcrossForegroundRestore(::ownsSearch) {
                        val completed =
                            coordinator.programmaticJump("hit", ConversationScrollReason.FocusMessage) {
                                if (++attempts == 1) CompletableDeferred<Unit>().await()
                                scrollToItem(30, 0)
                            }
                        if (completed) SearchResultPlacementOutcome.PLACED else SearchResultPlacementOutcome.SUPERSEDED
                    }
                }
            runCurrent()
            assertEquals(1, attempts)

            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(coordinator.bookmark(before), geometry),
                )
            assertTrue(
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = geometry,
                    resolveAnchorIndex = { 18 },
                    resolveTailIndex = { 0 },
                ),
            )
            assertFalse(coordinator.foregroundRestorePending)
            assertFalse(search.isCompleted)
            if (userTookOver) coordinator.onUserGestureStarted(before)

            if (userTookOver) {
                assertEquals(SearchResultPlacementOutcome.SUPERSEDED, search.await())
                assertEquals(1, attempts)
                assertTrue(writer.writes.isEmpty())
            } else {
                assertEquals(SearchResultPlacementOutcome.PLACED, search.await())
                assertEquals(2, attempts)
                assertEquals(listOf(ScrollWrite.Snap(30, 0)), writer.writes)
            }
        }

    @Test
    fun searchWaitsForResumeWhenAPauseWithoutSnapshotTimesOutPlacement() =
        runTest {
            val coordinator = ConversationScrollCoordinator(RecordingScrollWriter())
            val originalIntent = coordinator.intentToken.revision
            val settleTimedOut = CompletableDeferred<Unit>()
            var attempts = 0

            fun ownsSearch() = coordinator.intentToken.revision == originalIntent

            val search =
                async {
                    coordinator.placeSearchResultAcrossForegroundRestore(::ownsSearch) {
                        if (++attempts == 1) {
                            settleTimedOut.await()
                            SearchResultPlacementOutcome.RETRY
                        } else {
                            SearchResultPlacementOutcome.PLACED
                        }
                    }
                }
            runCurrent()

            // Before the first anchor a pause captures no snapshot, and the settle timeout runs out without frames.
            coordinator.hostInterruptions.pause()
            settleTimedOut.complete(Unit)
            runCurrent()
            assertEquals(1, attempts)
            assertFalse(search.isCompleted)

            coordinator.hostInterruptions.resume()
            Snapshot.sendApplyNotifications()
            assertEquals(SearchResultPlacementOutcome.PLACED, search.await())
            assertEquals(2, attempts)
        }

    @Test
    fun searchLoadsTheWindowAgainWhenAPauseLeftItNotReady() =
        runTest {
            val coordinator = ConversationScrollCoordinator(RecordingScrollWriter())
            val jumpGaveUp = CompletableDeferred<Unit>()
            var loads = 0

            val load =
                async {
                    coordinator.retryAcrossHostInterruptions(
                        ownsNavigation = { true },
                        interruptible = { it == MessageAvailability.RETRYABLE },
                        superseded = MessageAvailability.RETRYABLE,
                    ) {
                        if (++loads == 1) {
                            jumpGaveUp.await()
                            MessageAvailability.RETRYABLE
                        } else {
                            MessageAvailability.AVAILABLE
                        }
                    }
                }
            runCurrent()

            // The window jump runs out of ready attempts while the app is in the background.
            coordinator.hostInterruptions.pause()
            jumpGaveUp.complete(Unit)
            runCurrent()
            assertEquals(1, loads)
            assertFalse(load.isCompleted)

            coordinator.hostInterruptions.resume()
            Snapshot.sendApplyNotifications()
            assertEquals(MessageAvailability.AVAILABLE, load.await())
            assertEquals(2, loads)
        }

    @Test
    fun searchReportsAWindowThatFailsWithoutAPause() =
        runTest {
            val coordinator = ConversationScrollCoordinator(RecordingScrollWriter())
            var loads = 0

            val availability =
                coordinator.retryAcrossHostInterruptions(
                    ownsNavigation = { true },
                    interruptible = { it == MessageAvailability.RETRYABLE },
                    superseded = MessageAvailability.RETRYABLE,
                ) {
                    loads++
                    MessageAvailability.RETRYABLE
                }

            assertEquals(MessageAvailability.RETRYABLE, availability)
            assertEquals(1, loads)
        }

    @Test
    fun searchReportsRetryWhenPlacementFailsWithoutAPause() =
        runTest {
            val coordinator = ConversationScrollCoordinator(RecordingScrollWriter())
            var attempts = 0

            val outcome =
                coordinator.placeSearchResultAcrossForegroundRestore({ true }) {
                    attempts++
                    SearchResultPlacementOutcome.RETRY
                }

            assertEquals(SearchResultPlacementOutcome.RETRY, outcome)
            assertEquals(1, attempts)
        }

    @Test
    fun userGestureDiscardsAReleasedDeferredCorrection() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val geometry = ConversationForegroundGeometry(720, 0, 96)
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "paused", listIndex = 18)),
                        geometry = geometry,
                        timelineStructure = timelineStructure("paused"),
                    ),
                )

            coordinator.releaseForegroundRestoreGate(token)
            coordinator.onUserGestureStarted(anchor(messageId = "gesture", listIndex = 12, pixelOffset = 24))
            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = geometry.copy(viewportHeightPx = 700),
                    resumedTimelineStructure = timelineStructure("paused"),
                    resolveAnchorIndex = { 18 },
                    resolveTailIndex = { 99 },
                )

            assertFalse(restored)
            assertTrue(writer.writes.isEmpty())
        }

    @Test
    fun userGestureCancelsPendingForegroundRestore() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val geometry =
                ConversationForegroundGeometry(
                    viewportHeightPx = 720,
                    imeBottomPx = 0,
                    bottomChromeHeightPx = 96,
                )
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "paused", listIndex = 18)),
                        geometry = geometry,
                    ),
                )

            val gestureAnchor = anchor(messageId = "gesture", listIndex = 12, pixelOffset = 24)
            coordinator.onUserGestureStarted(gestureAnchor)
            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = geometry.copy(viewportHeightPx = 700),
                    resolveAnchorIndex = { 31 },
                    resolveTailIndex = { 99 },
                )

            assertFalse(restored)
            assertTrue(writer.writes.isEmpty())
            assertFalse(coordinator.foregroundRestoreInProgress)
            assertEquals(ConversationScrollMode.ReadingHistory("gesture", 24), coordinator.mode)
        }

    @Test
    fun newerProgrammaticNavigationCancelsPendingForegroundRestore() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val geometry =
                ConversationForegroundGeometry(
                    viewportHeightPx = 720,
                    imeBottomPx = 0,
                    bottomChromeHeightPx = 96,
                )
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "paused", listIndex = 18)),
                        geometry = geometry,
                    ),
                )

            coordinator.programmaticJump(
                targetMessageId = "newer",
                reason = ConversationScrollReason.Reply,
                resultingMode = ConversationScrollMode.ReadingHistory("newer", 12),
            ) {
                scrollToItem(44, 12)
            }
            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = geometry.copy(viewportHeightPx = 700),
                    resolveAnchorIndex = { 31 },
                    resolveTailIndex = { 99 },
                )

            assertFalse(restored)
            assertEquals(listOf(ScrollWrite.Snap(44, 12)), writer.writes)
            assertFalse(coordinator.foregroundRestoreInProgress)
            assertEquals(ConversationScrollMode.ReadingHistory("newer", 12), coordinator.mode)
        }

    @Test
    fun backgroundAppendDefersPassiveTailWriteAndCommitsOnceOnResume() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val geometry =
                ConversationForegroundGeometry(
                    viewportHeightPx = 720,
                    imeBottomPx = 0,
                    bottomChromeHeightPx = 96,
                )
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "last", listIndex = 40)),
                        geometry = geometry,
                        timelineStructure = timelineStructure("last"),
                    ),
                )

            val followedWhilePaused =
                coordinator.followTailIfAllowed(
                    resolveTailIndex = { 41 },
                    reason = ConversationScrollReason.NewMessage,
                    awaitFrame = {},
                )

            assertFalse(followedWhilePaused)
            assertTrue(writer.writes.isEmpty())
            assertTrue(coordinator.foregroundRestoreInProgress)

            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = geometry,
                    resumedTimelineStructure = timelineStructure("last", "new"),
                    resolveAnchorIndex = { 40 },
                    resolveTailIndex = { 41 },
                )

            assertTrue(restored)
            assertEquals(listOf(ScrollWrite.Snap(41, 0)), writer.writes)
            assertFalse(coordinator.foregroundRestoreInProgress)
        }

    @Test
    fun backgroundStructureChangeDefersHistoryReanchorUntilForegroundCommit() =
        runTest {
            val writer = RecordingScrollWriter()
            val anchor = anchor(messageId = "reader", listIndex = 18, pixelOffset = 72)
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 72),
                )
            coordinator.settleReadingAt(anchor)
            val geometry =
                ConversationForegroundGeometry(
                    viewportHeightPx = 720,
                    imeBottomPx = 0,
                    bottomChromeHeightPx = 96,
                )
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor),
                        geometry = geometry,
                        timelineStructure = timelineStructure("reader"),
                    ),
                )

            val reanchoredWhilePaused = coordinator.reanchorReadingHistory { 31 }

            assertFalse(reanchoredWhilePaused)
            assertTrue(writer.writes.isEmpty())
            assertTrue(coordinator.foregroundRestoreInProgress)

            val restored =
                coordinator.completeForegroundRestore(
                    token = token,
                    resumedGeometry = geometry,
                    resumedTimelineStructure = timelineStructure("older", "reader"),
                    resolveAnchorIndex = { 31 },
                    resolveTailIndex = { 99 },
                )

            assertTrue(restored)
            assertEquals(listOf(ScrollWrite.Snap(31, 72)), writer.writes)
            assertFalse(coordinator.foregroundRestoreInProgress)
        }

    @Test
    fun pausingCancelsAnInFlightPassiveScrollBeforeItCanWrite() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val frameRequested = CompletableDeferred<Unit>()
            val releaseFrame = CompletableDeferred<Unit>()
            var passiveResult = true
            val passiveScroll =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    passiveResult =
                        coordinator.followTailIfAllowed(
                            resolveTailIndex = { 41 },
                            reason = ConversationScrollReason.NewMessage,
                            awaitFrame = {
                                frameRequested.complete(Unit)
                                releaseFrame.await()
                            },
                        )
                }
            frameRequested.await()

            coordinator.beginForegroundRestore(
                ConversationForegroundSnapshot(
                    scrollBookmark = coordinator.bookmark(anchor(messageId = "last", listIndex = 40)),
                    geometry = ConversationForegroundGeometry(720, 0, 96),
                    timelineStructure = timelineStructure("last"),
                ),
            )
            releaseFrame.complete(Unit)
            passiveScroll.join()

            assertFalse(passiveResult)
            assertTrue(writer.writes.isEmpty())
            assertTrue(coordinator.foregroundRestoreInProgress)
            assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
        }

    @Test
    fun readingHistoryResumeRestoresLogicalAnchorInsteadOfFollowingTransientBottomGeometry() =
        runTest {
            val writer = RecordingScrollWriter()
            val anchor = anchor(messageId = "reader", listIndex = 18, pixelOffset = 72)
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 72),
                )
            val pausedGeometry = ConversationForegroundGeometry(720, 0, 96)
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor),
                        geometry = pausedGeometry,
                        timelineStructure = timelineStructure("reader"),
                    ),
                )

            coordinator.completeForegroundRestore(
                token = token,
                resumedGeometry = pausedGeometry.copy(viewportHeightPx = 540),
                resumedTimelineStructure = timelineStructure("reader"),
                resolveAnchorIndex = { 31 },
                resolveTailIndex = { 99 },
            )

            assertEquals(listOf(ScrollWrite.Snap(31, 72)), writer.writes)
            assertEquals(ConversationScrollMode.ReadingHistory("reader", 72), coordinator.mode)
            assertFalse(coordinator.isFollowingTail)
        }

    @Test
    fun transitionSnapshotUsesTheDurableHistoryAnchorInsteadOfTransientGeometry() {
        val writer = RecordingScrollWriter()
        val coordinator =
            ConversationScrollCoordinator(
                writer = writer,
                initialMode = ConversationScrollMode.ReadingHistory("reader", 72),
            )
        val durable = anchor(messageId = "reader", listIndex = 18, pixelOffset = 72)
        coordinator.settleReadingAt(durable)

        val snapshot =
            coordinator.bookmark(
                anchor(messageId = "transient", listIndex = 42, pixelOffset = 0),
            )

        assertEquals(durable, snapshot.anchor)
        assertEquals(ConversationScrollMode.ReadingHistory("reader", 72), snapshot.settledMode)
    }

    /** The Show less landing at the native newest edge must still follow the next incoming message. */
    @Test fun bodyCollapseAtNaturalTailKeepsIncomingFollowing() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val landing = anchor(messageId = "collapsing-newest", listIndex = 0)
            coordinator.settleLandingAt(
                landing,
                atNewestEdge =
                    coordinator.isFollowingTail &&
                        conversationLandingAtNewestEdge(
                            atNaturalTail = true,
                            hasMoreAfter = false,
                        ),
            )
            assertTrue(coordinator.isFollowingTail)
            assertTrue(coordinator.followTailIfAllowed({ 0 }, ConversationScrollReason.NewMessage, frameCount = 0))
        }

    /** Collapsing history preserves its logical row instead of joining a new arrival or a clipped newer page. */
    @Test fun bodyCollapseInHistoryKeepsItsReadingAnchorAndDoesNotFollowIncoming() =
        runTest {
            val coordinator =
                ConversationScrollCoordinator(
                    RecordingScrollWriter(),
                    ConversationScrollMode.ReadingHistory("history", 12),
                )
            val landing = anchor(messageId = "history", listIndex = 8, pixelOffset = 12)
            coordinator.settleLandingAt(
                landing,
                atNewestEdge =
                    coordinator.isFollowingTail &&
                        conversationLandingAtNewestEdge(
                            atNaturalTail = true,
                            hasMoreAfter = false,
                        ),
            )
            assertEquals(ConversationScrollMode.ReadingHistory("history", 12), coordinator.mode)
            assertFalse(coordinator.followTailIfAllowed({ 0 }, ConversationScrollReason.NewMessage, frameCount = 0))
            assertEquals(landing, coordinator.bookmark(landing).anchor)
        }

    /** A landing that rests at the newest edge follows the tail like a drag that ends there, and drops its anchor. */
    @Test
    fun landingAtTheNewestEdgeResumesTailFollowing() {
        val coordinator =
            ConversationScrollCoordinator(
                writer = RecordingScrollWriter(),
                initialMode = ConversationScrollMode.ReadingHistory("older", 0),
            )
        val transient = anchor(messageId = "transient", listIndex = 0)

        coordinator.settleLandingAt(anchor(messageId = "mention", listIndex = 0), atNewestEdge = true)

        assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
        assertTrue(coordinator.isFollowingTail)
        assertEquals(transient, coordinator.bookmark(transient).anchor)
    }

    /** A landing short of the newest edge keeps the logical history anchor, so an arrival never pulls it away. */
    @Test
    fun landingShortOfTheNewestEdgeKeepsItsHistoryAnchor() {
        val coordinator = ConversationScrollCoordinator(RecordingScrollWriter())
        val landed = anchor(messageId = "mention", listIndex = 8, pixelOffset = -420)

        coordinator.settleLandingAt(landed, atNewestEdge = false)

        assertEquals(ConversationScrollMode.ReadingHistory("mention", -420), coordinator.mode)
        assertFalse(coordinator.isFollowingTail)
        assertEquals(landed, coordinator.bookmark(anchor(messageId = "transient", listIndex = 3)).anchor)
    }

    @Test
    fun followingTailResumeAppliesOneCorrectionForChangedGeometry() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            val pausedGeometry = ConversationForegroundGeometry(720, 0, 96)
            val token =
                coordinator.beginForegroundRestore(
                    ConversationForegroundSnapshot(
                        scrollBookmark = coordinator.bookmark(anchor(messageId = "last", listIndex = 40)),
                        geometry = pausedGeometry,
                        timelineStructure = timelineStructure("last"),
                    ),
                )

            coordinator.completeForegroundRestore(
                token = token,
                resumedGeometry = pausedGeometry.copy(imeBottomPx = 280),
                resumedTimelineStructure = timelineStructure("last"),
                resolveAnchorIndex = { 40 },
                resolveTailIndex = { 42 },
            )

            assertEquals(listOf(ScrollWrite.Snap(42, 0)), writer.writes)
            assertTrue(coordinator.isFollowingTail)
        }

    @Test
    fun multiFrameTailChaseResolvesTheCurrentTailOnEveryFrame() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var currentTailIndex = 49

            coordinator.followTailIfAllowed(
                resolveTailIndex = { currentTailIndex },
                reason = ConversationScrollReason.ImeTransition,
                frameCount = 3,
                awaitFrame = { currentTailIndex++ },
            )

            assertEquals(
                listOf(
                    ScrollWrite.Snap(50, 0),
                    ScrollWrite.Snap(51, 0),
                    ScrollWrite.Snap(52, 0),
                ),
                writer.writes,
            )
            assertTrue(coordinator.isFollowingTail)
        }

    @Test
    fun reactionTailSettleWaitsForDelayedRowMeasurementAndStableGeometry() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var frame = 0
            var lastRowHeight = 48

            val settled =
                coordinator.settleTailAfterLayoutChange(
                    resolveTailIndex = { 50 },
                    captureLayout = {
                        ConversationTailLayout(
                            lastRowHeightPx = lastRowHeight,
                            tailOffsetPx = 420,
                            tailSizePx = 4,
                            viewportEndOffsetPx = 424,
                        )
                    },
                    awaitFrame = {
                        frame++
                        if (frame == 6) lastRowHeight = 76
                    },
                )

            assertTrue(settled)
            assertEquals(8, frame)
            assertEquals(9, writer.writes.size)
            assertTrue(writer.writes.all { it == ScrollWrite.Snap(50, 0) })
        }

    @Test
    fun sentTailStaysPinnedUntilTheOptimisticRowClearsSettledBottomInputGeometry() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator = ConversationScrollCoordinator(writer)
            var frame = 0

            fun currentLayout() =
                when {
                    frame < 10 -> SentTailGeometry(tailOffset = -8, viewportEnd = 424, padding = 72, viewportSize = 496)
                    frame < 13 -> SentTailGeometry(tailOffset = -8, viewportEnd = 432, padding = 64, viewportSize = 496)
                    else -> SentTailGeometry(tailOffset = 0, viewportEnd = 432, padding = 64, viewportSize = 496)
                }

            assertFalse(
                "the stale row begins inside the composer inset",
                currentLayout().asTailLayout().tailClearsViewportStart,
            )
            assertTrue(
                "an oversized row keeps the established visible-tail exception",
                currentLayout().copy(tailSize = 600).asTailLayout().tailClearsViewportStart,
            )

            val revealed =
                coordinator.revealSentAtLiveTail(
                    resolveTailIndex = { 0 },
                    captureLayout = { currentLayout().asTailLayout() },
                    awaitFrame = { frame++ },
                )

            assertTrue(revealed)
            assertEquals("a delayed bottom transition must not be mistaken for settled geometry", 15, frame)
            assertTrue(
                "the outgoing row must clear the measured composer edge",
                currentLayout().asTailLayout().tailClearsViewportStart,
            )
            assertEquals(frame + 1, writer.writes.size)
            assertTrue(writer.writes.all { it == ScrollWrite.Snap(0, 0) })
        }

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

    @Test
    fun userGestureCancelsNewestPreparationBeforeItCanJump() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 14),
                )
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
                assertEquals(
                    listOf(
                        ScrollWrite.Snap(88, 0),
                    ),
                    writer.writes,
                )
                assertEquals(ConversationScrollMode.FollowingTail, coordinator.mode)
            }
        }

    @Test
    fun jumpToUnreadOrNewest_completedButUnalignedTargetFallsThroughToTail() =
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
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("prior", 48),
                )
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
            assertEquals(
                listOf(
                    ScrollWrite.Snap(10, 0),
                    ScrollWrite.Animate(20, 60),
                ),
                writer.writes,
            )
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

    @Test
    fun conversationScreenStartsReplyHighlightBeforeLoadingAndScrolling() {
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()
        val replyNavigation = screen.functionBody("navigateToReplyTarget")
        val highlight = replyNavigation.indexOf("targetHighlight.highlightWhile(targetMessageId)")
        val load = replyNavigation.indexOf("loadMessageAvailability", startIndex = highlight)
        val center = replyNavigation.indexOf("centerTimelineItemAt", startIndex = load)

        assertTrue("reply target highlighting must start before paging", highlight >= 0 && load > highlight)
        assertTrue("the same highlight owner must span the scroll", center > load)
        assertTrue(screen.contains("targetHighlight.clear()"))
    }

    @Test
    fun conversationScreenRejectsSupersededReplyAndSearchNavigationAtPagingBoundaries() {
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()
        val replyNavigation = screen.functionBody("navigateToReplyTarget")
        val searchNavigation =
            screen
                .substringAfter("fun scrollToSearchMatch(match: ConversationSearchMatch)")
                .substringBefore("fun closeSearch()")
        val searchCallbacks =
            screen
                .substringAfter("onSearchQueryChange = {")
                .substringBefore("onCloseSearch = headerInputs.closeSearch")

        assertTrue(
            "reply navigation must register with the shared owner",
            "targetNavigation.begin()" in replyNavigation,
        )
        assertTrue(
            "reply navigation must re-check ownership after paging and before centering",
            replyNavigation.indexOf("val availability = controller.loadMessageAvailability") <
                replyNavigation.lastIndexOf("if (!navigationRequest.isCurrent())") &&
                replyNavigation.lastIndexOf("if (!navigationRequest.isCurrent())") <
                replyNavigation.indexOf("centerTimelineItemAt"),
        )
        assertEquals(2, Regex("targetNavigation.begin\\(\\)").findAll(searchNavigation).count())
        assertEquals(
            2,
            Regex("if \\(!available \\|\\| !navigationRequest.isCurrent\\(\\)\\)")
                .findAll(searchNavigation)
                .count(),
        )
        assertEquals(2, Regex("targetNavigation.cancel\\(\\)").findAll(searchCallbacks).count())
    }

    /** Expanding a message cancels a reply or search jump still loading before it captures the reading position. */
    @Test
    fun messageExpansionCancelsPendingTargetNavigation() {
        val expansion =
            sourceFile("ConversationScreen.kt").motionOwnerSource().functionBody("preserveReadingPositionOnExpansion")
        val cancel = expansion.indexOf("navigationState.targetNavigation.cancel()")
        assertTrue("expansion must cancel pending reply and search navigation", cancel >= 0)
        assertTrue(
            "the cancellation must come before the expansion captures its anchor",
            cancel < expansion.indexOf("currentScrollAnchor()"),
        )
    }

    @Test
    fun conversationScreenHighlightsOnlyCompletedCenteringCommands() {
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()

        assertEquals(1, Regex("if \\(!centered \\|\\| !navigationRequest.isCurrent\\(\\)\\)").findAll(screen).count())
        // A loaded search row and a kept message each highlight only after a centering that still owns navigation.
        assertEquals(2, Regex("if \\(centered && navigationRequest.isCurrent\\(\\)\\)").findAll(screen).count())
        val mention =
            screen
                .substringAfter("fun jumpToNextUnreadMention()")
                .substringBefore("/** Remembers the jump")
        val positioned = mention.indexOf("val reached = approachMention(targetMessageId, navigationRequest)")
        val guard = mention.indexOf("if (!reached || !navigationRequest.isCurrent()) return@launch")
        val read = mention.indexOf("controller.markReadUpTo(targetMessageId)")
        val highlight = mention.indexOf("showTransientMessageHighlight(targetMessageId)")
        assertTrue(positioned >= 0 && guard > positioned && read > guard && highlight > read)
        val approach =
            screen
                .substringAfter("private suspend fun approachMention(")
                .substringBefore("fun jumpToNextUnreadMention()")
        assertTrue(approach.contains("scrollCoordinator.jumpToMentionReadingStart("))
        assertTrue(approach.contains("resolveTargetIndex = { currentTimelineListIndex(targetMessageId) }"))
    }

    /** Failed speech targets restart through the localized Retry; search landings: ConversationHistorySearchTest. */
    @Test
    fun failedFocusTargetSharesExistingLocalizedRetryActions() {
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()
        val recoveryEffect =
            "searchTargetRetryRecoveryEffect(navigationState.focusTargetRetry, controller.error != null)"
        val focus = screen.substringAfter(recoveryEffect).substringBefore("// A settled visible anchor")
        assertTrue("explicit Retry must restart the focus effect", "focusTargetRetry.generation" in focus)
        assertTrue(
            "a newer focus must acquire navigation ownership, which clears the earlier failed request",
            "navigationState.targetNavigation.begin()" in focus &&
                "MessageTargetNavigationOwner(onOwnershipChanged = focusTargetRetry::clear)" in screen,
        )
        assertTrue(
            "speech failures share the focus retry state",
            "if (controller.error != null) navigationState.focusTargetRetry.failed(navigationRequest)" in focus,
        )
        assertTrue(recoveryEffect in screen)
        assertTrue(
            "unavailable speech targets keep the existing localized notice",
            "toast_original_message_unavailable" in focus,
        )
    }

    @Test
    fun conversationScreenReResolvesMessageBackedTargetsBeforeTheFinalAnimation() {
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()

        assertTrue(
            screen.contains(
                """animateScrollToItem(targetIndex, animatedOffset) {
                    currentTimelineListIndex(targetMessageId) ?: targetIndex
                }""",
            ),
        )
    }

    @Test
    fun conversationScreenUsesOneForegroundTransactionWithoutFrameDelayedRestore() {
        // The pause/resume machinery lives in ConversationForegroundRestoreEffects.kt,
        // hoisted out of the screen body so the debug dex stays within what ART's
        // bytecode verifier accepts.
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()
        val effects = sourceFile("ConversationForegroundRestoreEffects.kt").motionOwnerSource()
        val owner = sourceFile("ConversationViewportRestorationOwner.kt").motionOwnerSource()
        val presentation = sourceFile("ConversationForegroundPresentation.kt").motionOwnerSource()

        val binding = sourceFile("ConversationForegroundRestoreBinding.kt").motionOwnerSource()
        assertTrue(effects.contains("ConversationForegroundRestoreBinding.begin("))
        assertTrue(effects.contains("pausedRestore?.resume(scrollCoordinator)"))
        assertTrue(binding.contains("owner.beginForegroundRestore(snapshot)"))
        assertTrue(effects.contains("scrollCoordinator.completeForegroundRestore("))
        assertTrue(screen.contains("ConversationViewportRestorationEffects("))
        assertTrue(screen.contains("ConversationViewportStructureEffect("))
        assertTrue(owner.contains("coordinator.foregroundRestorePending"))
        assertTrue(effects.contains("ConversationForegroundDrawGateEffect"))
        assertTrue(effects.contains("foregroundPreDrawSignals"))
        assertTrue(effects.contains("awaitConversationForegroundPresentation("))
        assertTrue(effects.contains("WindowInsets.imeAnimationTarget"))
        assertTrue(effects.contains("expectedImeVisible = restoreToken.expectedImeVisible || restoreFocus"))
        assertTrue(presentation.contains("it.isSettled(expectedImeVisible)"))
        assertTrue(presentation.contains("it.isGeometrySettled()"))
        assertFalse(screen.contains("RESUME_IME_SETTLE_MAX_FRAMES"))
        assertFalse(effects.contains("RESUME_IME_SETTLE_MAX_FRAMES"))
        assertFalse(screen.contains("scrollCoordinator.restoreViewport("))
        assertFalse(effects.contains("scrollCoordinator.restoreViewport("))
    }

    @Test
    fun conversationScreenRoutesEveryLazyListWriteThroughTheCoordinator() {
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()
        val coordinator =
            sourceFile("ConversationScrollCoordinator.kt").motionOwnerSource() +
                sourceFile("ConversationScrollWriter.kt").motionOwnerSource()

        assertFalse(
            "ConversationScreen must not mutate LazyListState directly",
            Regex("listState\\.(?:scrollToItem|animateScrollToItem|requestScrollToItem)\\(").containsMatchIn(screen),
        )
        assertTrue(coordinator.contains("listState.scrollToItem(index, scrollOffset)"))
        assertTrue(coordinator.contains("listState.animateScrollToItem(index, scrollOffset)"))
    }

    private fun sourceFile(name: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/conversation/$name"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/$name"),
        ).firstOrNull { it.exists() }
            ?: error("Missing conversation source file: $name")

    /**
     * An oversized incoming landing is a retained reading intent: later tail follows, reaction settles and appends
     * leave its beginning in place instead of pulling the reader to the newest edge.
     */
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

    /**
     * A passive tail correction, such as the membership-row follow, still in flight when a tall message arrives must
     * not make the landing look like a history reader. The landing supersedes the correction and reaches the beginning.
     */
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

    /**
     * When a later tall arrival pushes the burst's first tall row entirely above the viewport, the landing still
     * reaches and measures that first row and starts at its beginning, not the later row's.
     */
    @Test
    fun burstLandsOnItsFirstRowWhenALaterTallRowPushesItOffScreen() =
        runTest {
            assertBurstLandsOnFirstRow(
                heightsPx = listOf(700, 900, 80),
                expectedWrites = listOf(0 to 0, 1 to 0, 1 to 300),
            )
        }

    /**
     * Known limit: a tall first row hidden entirely behind a newer row that exactly fills the viewport is never laid
     * out at the tail, so it cannot be seen to be oversized, and the burst keeps the single tail write.
     */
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

    /**
     * When a later oversized row pushes a short first row above the viewport, the burst lands on the short row's
     * beginning, the first line the reader has not seen.
     */
    @Test
    fun burstLandsOnAShortFirstRowPushedAboveByALaterOversizedRow() =
        runTest {
            assertBurstLandsOnFirstRow(
                heightsPx = listOf(900, 300, 80),
                expectedWrites = listOf(0 to 0, 1 to 0, 1 to -300),
            )
        }

    /**
     * A burst of short rows that overflows the viewport, leaving its first row not laid out, keeps the single tail
     * write: no measuring scroll is made for rows the tail layout did not reach.
     */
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

    /** Appends [ids], oldest first, as a burst whose rows sit at list indices newest-first from zero. */
    private suspend fun appendBurst(
        coordinator: ConversationScrollCoordinator,
        list: IncomingAppendTestList,
        ids: List<String>,
    ) = coordinator.followAppendOrRevealIncomingStart(
        candidates = ids.map(::incoming),
        probeFor = { candidate -> list.probe { ids.lastIndex - ids.indexOf(candidate.messageId) } },
        resolveTailIndex = { 0 },
        awaitFrame = list::frame,
    )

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

    /** Appends a two-row burst (first at index 1, second at index 0) and asserts it lands on the first row. */
    private suspend fun assertBurstLandsOnFirstRow(
        heightsPx: List<Int>,
        expectedWrites: List<Pair<Int, Int>>,
    ) {
        val list = IncomingAppendTestList(viewportEndPx = 600, heightsPx = heightsPx)
        list.settle(index = 2)
        val coordinator = ConversationScrollCoordinator(list)
        val outcome =
            coordinator.followAppendOrRevealIncomingStart(
                candidates = listOf(incoming("first"), incoming("second")),
                probeFor = { candidate -> list.probe { if (candidate.messageId == "first") 1 else 0 } },
                resolveTailIndex = { 0 },
                awaitFrame = list::frame,
            )
        val revealed = outcome as ConversationIncomingAppendOutcome.RevealedReadingStart
        assertEquals("first", revealed.anchor.messageId)
        assertEquals(expectedWrites, list.writes)
        assertEquals(ConversationScrollMode.ReadingHistory("first", expectedWrites.last().second), coordinator.mode)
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

    /** A measured unread row shorter than the 500 px clear viewport, so its reading start is a negative offset. */
    private val shortUnreadRowLayout: (Int) -> ConversationMentionJumpLayout = {
        ConversationMentionJumpLayout(viewportEndOffsetPx = UNREAD_VIEWPORT_END, itemHeightPx = SHORT_UNREAD_HEIGHT)
    }

    /** Builds an incoming landing candidate with its presentation identity. */
    private fun incoming(messageId: String) = ConversationIncomingAppendCandidate(messageId, "msg:$messageId")

    private fun anchor(
        messageId: String?,
        itemId: String? = messageId?.let { "msg:$it" },
        listIndex: Int,
        pixelOffset: Int = 0,
    ) = ConversationScrollAnchor(
        listIndex = listIndex,
        pixelOffset = pixelOffset,
        itemId = itemId,
        messageId = messageId,
    )

    private fun timelineStructure(vararg messageIds: String) =
        ConversationTimelineStructure(
            rowKeys = messageIds.map { messageId -> "msg:$messageId" to messageId },
            olderHeaderCount = 0,
        )

    private data class SentTailGeometry(
        val tailOffset: Int,
        val viewportEnd: Int,
        val padding: Int,
        val viewportSize: Int,
        val tailSize: Int = 64,
    ) {
        fun asTailLayout() =
            ConversationTailLayout(
                lastRowHeightPx = tailSize,
                tailOffsetPx = tailOffset,
                tailSizePx = tailSize,
                viewportStartOffsetPx = -padding,
                viewportEndOffsetPx = viewportEnd,
                beforeContentPaddingPx = padding,
                viewportSizePx = viewportSize,
            )
    }

    /**
     * A distant global-search result (#1945) snaps near its row and animates only the last few rows, so landing
     * never scrolls through the intervening history.
     */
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

    /**
     * After a landing moved the window onto a gone target, the reader's anchor is no longer in the window. It is
     * loaded back first and restored at its own index, never at the raw index it had in the earlier window.
     */
    @Test
    fun restoreAfterAMovedWindowReloadsTheAnchorInsteadOfUsingItsOldIndex() =
        runTest {
            val writer = RecordingScrollWriter()
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 48),
                )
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
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 48),
                )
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
            val coordinator =
                ConversationScrollCoordinator(
                    writer = writer,
                    initialMode = ConversationScrollMode.ReadingHistory("reader", 48),
                )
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

    private sealed interface ScrollWrite {
        data class Snap(
            val index: Int,
            val offset: Int,
        ) : ScrollWrite

        data class Animate(
            val index: Int,
            val offset: Int,
        ) : ScrollWrite
    }

    private class RecordingScrollWriter : ConversationScrollWriter {
        val writes = mutableListOf<ScrollWrite>()
        val nextMeasureRequests = mutableListOf<Int>()
        override var firstVisibleItemIndex = 0

        override fun requestTailOnNextMeasure(index: Int) {
            nextMeasureRequests += index
        }

        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writes += ScrollWrite.Snap(index, scrollOffset)
            firstVisibleItemIndex = index
        }

        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writes += ScrollWrite.Animate(index, scrollOffset)
            firstVisibleItemIndex = index
        }
    }

    private class BlockingScrollWriter : ConversationScrollWriter {
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        override var firstVisibleItemIndex = 0

        override suspend fun scrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }

        override suspend fun animateScrollToItem(
            index: Int,
            scrollOffset: Int,
        ) {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }
    }
}
