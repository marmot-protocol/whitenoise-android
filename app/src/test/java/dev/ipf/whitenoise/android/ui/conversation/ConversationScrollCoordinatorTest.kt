package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.MessageAvailability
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
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // Scenarios share one coordinator fixture; split by topic from a larger suite.
class ConversationScrollCoordinatorTest : ConversationScrollCoordinatorTestSupport() {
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

    private fun sourceFile(name: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/conversation/$name"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/$name"),
        ).firstOrNull { it.exists() }
            ?: error("Missing conversation source file: $name")
}
