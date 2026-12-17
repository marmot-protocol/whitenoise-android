package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.BackupRestorePhaseFfi
import dev.ipf.marmotkit.BackupRestoreStatusFfi
import dev.ipf.marmotkit.BackupRestoreSubscription
import dev.ipf.marmotkit.BackupSettingsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.RecoveryWordsFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Invariant gate for #5391: [HistoryBackupsController.watchRestore] reconnects across transient stream EOFs and
 * errors with bounded exponential backoff while current, resets backoff only on live updates, continues at the cap
 * while a restore is running, reconciles worker restarts while dropping stale reads, stops on unavailability or
 * cancellation, and [HistoryBackupsController.refresh] / [HistoryBackupsController.beginRestore] wake or re-arm
 * watching without duplicating an active stream.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryRestoreWatchReconnectCoverageTest {
    /** Recovers from a transient EOF and worker error using exponential backoff without setting a problem. */
    @Test fun watchRestoreRecoversFromTransientEofAndErrorWithBoundedBackoff() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val fake =
                ScriptedRestoreBackups().apply {
                    followHandlers += { onStatus ->
                        onStatus(status(BackupRestorePhaseFfi.DISCOVERING, operation = "op1", revision = 1u), true)
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 3u),
                            false,
                        )
                    }
                    followHandlers += { throw MarmotKitException.Runtime("worker closed") }
                    followHandlers += { onStatus ->
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 3u),
                            true,
                        )
                        onStatus(
                            status(BackupRestorePhaseFfi.COMPLETE, operation = "op1", revision = 3u, events = 12u),
                            false,
                        )
                        gate.await()
                    }
                }
            val controller = controller(fake)
            controller.watchRestore()
            runCurrent()

            assertEquals(1, fake.followAttempts.size)
            assertEquals(BackupRestorePhaseFfi.RESTORING, controller.restore()?.phase)
            assertEquals(3L, controller.restore()?.importedMessages)
            assertNull(controller.state.value.problem)

            advanceTimeBy(LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS - 1L)
            runCurrent()
            assertEquals(1, fake.followAttempts.size)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, fake.followAttempts.size)
            assertNull(controller.state.value.problem)

            val secondDelay = nextLiveSubscriptionRetryDelayMillis(LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS)
            advanceTimeBy(secondDelay - 1L)
            runCurrent()
            assertEquals(2, fake.followAttempts.size)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(3, fake.followAttempts.size)
            assertEquals(BackupRestorePhaseFfi.COMPLETE, controller.restore()?.phase)
            assertEquals(12L, controller.restore()?.importedMessages)
            assertNull(controller.state.value.problem)

            controller.close()
            runCurrent()
        }

    /** Snapshot-only EOFs, including increasing IDLE revisions, never reset backoff and stop within the retry cap. */
    @Test fun snapshotOnlyReconnectsIncludingIncreasingIdleRevisionsDoNotResetBackoff() =
        runTest {
            val emptyEofFake = ScriptedRestoreBackups()
            controller(emptyEofFake).watchRestore()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()

            val expectedSchedule = listOf(0L, 500L, 1_500L, 3_500L, 7_500L, 15_500L, 23_500L)
            assertEquals(expectedSchedule, emptyEofFake.followAttempts)

            val secondStart = currentTime
            var idleRevision = 0uL
            val increasingIdleFake =
                ScriptedRestoreBackups().apply {
                    defaultFollow = { onStatus ->
                        idleRevision += 1uL
                        onStatus(status(BackupRestorePhaseFfi.IDLE, operation = null, revision = idleRevision), true)
                    }
                }
            controller(increasingIdleFake).watchRestore()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()

            assertEquals(expectedSchedule, increasingIdleFake.followAttempts.map { it - secondStart })
            assertEquals(1 + WATCH_RESTORE_MAX_RETRIES, increasingIdleFake.followAttempts.size)
        }

    /** Resets retry budget and backoff floor only after receiving a live update (`isSnapshot = false`). */
    @Test fun watchRestoreResetsRetryBudgetOnlyAfterReceivingLiveUpdate() =
        runTest {
            val fake =
                ScriptedRestoreBackups().apply {
                    repeat(4) { followHandlers += { throw MarmotKitException.Runtime("transient") } }
                    followHandlers += { onStatus ->
                        onStatus(
                            status(BackupRestorePhaseFfi.COMPLETE, operation = null, revision = 2u, events = 9u),
                            false,
                        )
                    }
                }
            val controller = controller(fake)
            controller.watchRestore()
            runCurrent()

            advanceTimeBy(7_500L)
            runCurrent()
            assertEquals(5, fake.followAttempts.size)
            assertEquals(9L, controller.restore()?.importedMessages)

            advanceTimeBy(LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS)
            runCurrent()
            assertEquals(6, fake.followAttempts.size)
            assertEquals(8_000L, fake.followAttempts.last())

            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals(6 + WATCH_RESTORE_MAX_RETRIES, fake.followAttempts.size)
        }

    /** Reconciles lower-revision IDLE resets after worker restart, drops delayed old reads, and shows new restores. */
    @Test fun workerRestartReconcilesIdleResetRejectsDelayedOldReadsAndAcceptsNewRestore() =
        runTest {
            val delayedReadGate = CompletableDeferred<Unit>()
            val firstStreamEof = CompletableDeferred<Unit>()
            val fake =
                ScriptedRestoreBackups().apply {
                    restoreStatusGate = delayedReadGate
                    restoreStatus =
                        status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 4u, events = 11u)
                    followHandlers += { onStatus ->
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 4u, events = 11u),
                            false,
                        )
                        firstStreamEof.await()
                    }
                    followHandlers += { onStatus ->
                        onStatus(status(BackupRestorePhaseFfi.IDLE, operation = null, revision = 0u), true)
                        awaitCancellation()
                    }
                }
            val controller = controller(fake)
            controller.watchRestore()
            runCurrent()
            assertEquals(BackupRestorePhaseFfi.RESTORING, controller.restore()?.phase)

            // Start a refresh read against the old client before it restarts.
            controller.refresh()
            runCurrent()

            // Worker restarts: old stream ends, replacement stream reports IDLE/0 snapshot.
            firstStreamEof.complete(Unit)
            runCurrent()
            advanceTimeBy(LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS)
            runCurrent()
            assertNull(controller.restore())

            // Delayed old-client restoreStatus() returns RESTORING/4 and must be dropped.
            delayedReadGate.complete(Unit)
            runCurrent()
            assertNull(controller.restore())

            // Starting a new restore after restart shows lower revision 1 immediately.
            fake.restoreStatusGate = null
            fake.restoreStatus = status(BackupRestorePhaseFfi.DISCOVERING, operation = "op2", revision = 1u)
            controller.beginRestore(WORDS_LINE)
            runCurrent()
            assertEquals("op2", controller.restore()?.operation)
            assertEquals(1L, controller.restore()?.revision)

            // Even after a high-revision COMPLETE, a restarted worker's new beginRestore(rev 1) displays immediately.
            fake.restoreStatus =
                status(BackupRestorePhaseFfi.COMPLETE, operation = null, revision = 9u, events = 30u)
            controller.refresh()
            runCurrent()
            assertEquals(9L, controller.restore()?.revision)

            fake.restoreStatus = status(BackupRestorePhaseFfi.DISCOVERING, operation = "op3", revision = 1u)
            controller.beginRestore(WORDS_LINE)
            runCurrent()
            assertEquals("op3", controller.restore()?.operation)
            assertEquals(1L, controller.restore()?.revision)

            controller.close()
            runCurrent()
        }

    /**
     * When startup `refresh()` publishes `RESTORING` from an outgoing worker after watch acquisition starts and the
     * replacement stream opens with `IDLE` (rev 0) and stays open, the conflict re-read clears the stale restore;
     * when a live `beginRestore()` raced instead, the re-read preserves the active restore.
     */
    @Test fun concurrentOutgoingReadAndReplacementIdleSnapshotReconcilesToIdle() =
        runTest {
            val outgoingReadGate = CompletableDeferred<Unit>()
            val watchAcquireGate = CompletableDeferred<Unit>()
            var replacementLiveSink: ((BackupRestoreStatusFfi, Boolean) -> Unit)? = null
            val fake =
                ScriptedRestoreBackups().apply {
                    settings = BackupSettingsFfi(enabled = true, thisDeviceWrites = true)
                    restoreStatusHandlers += {
                        outgoingReadGate.await()
                        status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 4u, events = 11u)
                    }
                    restoreStatusHandlers += {
                        status(BackupRestorePhaseFfi.IDLE, operation = null, revision = 0u)
                    }
                    followHandlers += { onStatus ->
                        watchAcquireGate.await()
                        onStatus(status(BackupRestorePhaseFfi.IDLE, operation = null, revision = 0u), true)
                        replacementLiveSink = onStatus
                        awaitCancellation()
                    }
                }
            val controller = controller(fake)

            // Screen opens: refresh() and watchRestore() start concurrently.
            controller.refresh()
            controller.watchRestore()
            runCurrent()
            assertEquals(1, fake.followAttempts.size)
            assertEquals(1, fake.activeWatchers)

            // Outgoing worker's restoreStatus() returns first and publishes RESTORING/4.
            outgoingReadGate.complete(Unit)
            runCurrent()
            assertEquals(BackupRestorePhaseFfi.RESTORING, controller.restore()?.phase)
            assertEquals("op1", controller.restore()?.operation)

            // Replacement worker's watch finishes acquiring, emits IDLE/0 snapshot, and stays open with no live events.
            watchAcquireGate.complete(Unit)
            runCurrent()
            assertNull(controller.restore())
            assertEquals(2, fake.restoreStatusCalls)
            assertEquals(1, fake.activeWatchers)

            // The open replacement stream continues delivering subsequent live updates.
            replacementLiveSink!!.invoke(
                status(BackupRestorePhaseFfi.DISCOVERING, operation = "op2", revision = 1u),
                false,
            )
            assertEquals("op2", controller.restore()?.operation)
            controller.close()
            runCurrent()
        }

    /** A pre-`beginRestore` `IDLE` opening snapshot conflicts, re-reads the live worker, and preserves the restore. */
    @Test fun liveBeginRestorePreservedWhenPreBeginIdleSnapshotConflicts() =
        runTest {
            val liveWatchGate = CompletableDeferred<Unit>()
            val liveFake =
                ScriptedRestoreBackups().apply {
                    restoreStatus = status(BackupRestorePhaseFfi.DISCOVERING, operation = "op3", revision = 1u)
                    followHandlers += { onStatus ->
                        liveWatchGate.await()
                        onStatus(status(BackupRestorePhaseFfi.IDLE, operation = null, revision = 0u), true)
                        awaitCancellation()
                    }
                }
            val liveController = controller(liveFake)
            liveController.watchRestore()
            runCurrent()
            liveController.beginRestore(WORDS_LINE)
            runCurrent()
            liveWatchGate.complete(Unit)
            runCurrent()
            assertEquals("op3", liveController.restore()?.operation)
            assertEquals(1L, liveController.restore()?.revision)
            assertEquals(1, liveFake.restoreStatusCalls)
            liveController.close()
            runCurrent()
        }

    /**
     * `beginRestore()` during final backoff wakes the sleeping watcher immediately, renews retries without
     * duplicating the stream, and keeps reconnecting at the 8 s cap across a prolonged outage while running.
     */
    @Test fun beginRestoreDuringBackoffWakesWatcherAndKeepsRetryingAcrossProlongedOutageWhileRunning() =
        runTest {
            val fake = ScriptedRestoreBackups()
            val controller = controller(fake)
            controller.watchRestore()
            runCurrent()

            // Six failures through 15.5 s enter the final 8 s backoff delay (15.5 s -> 23.5 s).
            advanceTimeBy(15_500L)
            runCurrent()
            assertEquals(6, fake.followAttempts.size)

            // At 16 s, beginRestore() wakes the sleeping watcher immediately (no 7.5 s wait, no duplicate stream).
            advanceTimeBy(500L)
            fake.restoreStatus = status(BackupRestorePhaseFfi.DISCOVERING, operation = "op1", revision = 1u)
            controller.beginRestore(WORDS_LINE)
            runCurrent()
            assertEquals(7, fake.followAttempts.size)
            assertEquals(16_000L, fake.followAttempts.last())
            assertEquals(0, fake.activeWatchers)

            // Simulate a 65 s worker outage: retries continue at the capped 8 s delay while restore is running.
            advanceTimeBy(65_000L)
            runCurrent()
            val attemptsDuringOutage = fake.followAttempts.size
            assertTrue("expected continued retries across 65 s outage", attemptsDuringOutage >= 15)

            // Worker recovers and streams COMPLETE.
            fake.followHandlers += { onStatus ->
                onStatus(status(BackupRestorePhaseFfi.COMPLETE, operation = null, revision = 2u, events = 14u), false)
                awaitCancellation()
            }
            advanceTimeBy(LIVE_SUBSCRIPTION_MAX_RETRY_DELAY_MS)
            runCurrent()
            assertEquals(BackupRestorePhaseFfi.COMPLETE, controller.restore()?.phase)
            assertEquals(14L, controller.restore()?.importedMessages)
            assertEquals(1, fake.activeWatchers)

            controller.close()
            runCurrent()
            assertEquals(0, fake.activeWatchers)
        }

    /** `refresh()` wakes a sleeping watcher, re-arms an inactive one, and guards against stale or failed reads. */
    @Test fun refreshWakesSleepingWatcherRearmsInactiveOneAndGuardsAgainstStaleOrFailedReads() =
        runTest {
            val fake = ScriptedRestoreBackups()
            val controller = controller(fake)
            controller.watchRestore()
            runCurrent()

            // Enter backoff (attempt 1 failed at 0 ms, sleeping until 500 ms), then wake via refresh at 100 ms.
            advanceTimeBy(100L)
            fake.settings = BackupSettingsFfi(enabled = true, thisDeviceWrites = true)
            fake.restoreStatus =
                status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 4u, events = 20u)
            var liveSink: ((BackupRestoreStatusFfi, Boolean) -> Unit)? = null
            fake.followHandlers += { onStatus ->
                liveSink = onStatus
                awaitCancellation()
            }
            controller.refresh()
            runCurrent()
            assertEquals(2, fake.followAttempts.size)
            assertEquals(100L, fake.followAttempts.last())
            assertEquals(1, fake.activeWatchers)
            assertEquals(20L, controller.restore()?.importedMessages)

            // Live stream advances to rev 5; a stale restoreStatus(rev 3) must not downgrade or duplicate.
            liveSink!!.invoke(
                status(BackupRestorePhaseFfi.COMPLETE, operation = "op1", revision = 5u, events = 25u),
                false,
            )
            fake.restoreStatus =
                status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 3u, events = 10u)
            controller.refresh()
            runCurrent()
            assertEquals(2, fake.followAttempts.size)
            assertEquals(1, fake.activeWatchers)
            assertEquals(5L, controller.restore()?.revision)

            // Transient restoreStatus() failure keeps settings reload working without setting a problem.
            fake.settings = BackupSettingsFfi(enabled = false, thisDeviceWrites = false)
            fake.restoreStatusError = MarmotKitException.Runtime("io")
            controller.refresh()
            runCurrent()
            assertEquals(HistoryBackupStatus.Off, controller.state.value.status)
            assertNull(controller.state.value.problem)
            assertEquals(5L, controller.restore()?.revision)

            controller.close()
            runCurrent()
            assertEquals(0, fake.activeWatchers)
        }

    /** Screen startup with Unavailable settings stops watching immediately, while LoadFailed preserves recovery. */
    @Test fun unavailableSettingsStopWatcherAtStartupWhileLoadFailedPreservesRecovery() =
        runTest {
            val unavailableFake =
                ScriptedRestoreBackups().apply {
                    settingsError = MarmotKitException.Runtime("device group refused: roster_unsupported")
                }
            val unavailableController = controller(unavailableFake)
            // Mirror HistoryBackupsScreen's LaunchedEffect ordering.
            unavailableController.refresh()
            unavailableController.watchRestore()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals(HistoryBackupStatus.Unavailable, unavailableController.state.value.status)
            assertEquals(0, unavailableFake.restoreStatusCalls)
            assertEquals(0, unavailableFake.followAttempts.size)

            // Ordinary LoadFailed still refreshes restore status and re-arms watching.
            val failedFake =
                ScriptedRestoreBackups().apply {
                    settingsError = MarmotKitException.Runtime("io")
                    restoreStatus =
                        status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 6u)
                    followHandlers += { awaitCancellation() }
                }
            val failedController = controller(failedFake)
            failedController.refresh()
            runCurrent()
            assertEquals(HistoryBackupStatus.LoadFailed, failedController.state.value.status)
            assertEquals(6L, failedController.restore()?.importedMessages)
            assertEquals(1, failedFake.activeWatchers)

            failedController.close()
            runCurrent()
        }

    /** Stops retrying immediately on close, owner retirement, cancellation, or unavailable watch errors. */
    @Test fun watchRestoreStopsImmediatelyOnCloseRetirementCancellationOrUnavailableError() =
        runTest {
            val closedFake = ScriptedRestoreBackups()
            val closedController = controller(closedFake)
            closedController.watchRestore()
            runCurrent()
            closedController.close()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, closedFake.followAttempts.size)

            var current = true
            val retiredFake =
                ScriptedRestoreBackups().apply {
                    followHandlers += { onStatus ->
                        current = false
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 7u),
                            false,
                        )
                    }
                }
            val retiredController = controller(retiredFake, isCurrent = { current })
            retiredController.watchRestore()
            runCurrent()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, retiredFake.followAttempts.size)
            assertNull(retiredController.restore())

            val cancelledFake =
                ScriptedRestoreBackups().apply {
                    followHandlers += { throw CancellationException("cancelled") }
                }
            controller(cancelledFake).watchRestore()
            runCurrent()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, cancelledFake.followAttempts.size)

            val unavailableFake =
                ScriptedRestoreBackups().apply {
                    followHandlers += { throw MarmotKitException.Runtime("device group refused: roster_unsupported") }
                }
            controller(unavailableFake).watchRestore()
            runCurrent()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, unavailableFake.followAttempts.size)
        }

    /** [NativeHistoryBackupsAccess.followRestore] tags snapshots vs live updates and closes its watch on every exit. */
    @Test fun nativeAccessTagsSnapshotsAndClosesWatchOnEofErrorAndCancellation() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val snap = status(BackupRestorePhaseFfi.DISCOVERING, operation = "op1", revision = 1u)
            val live = status(BackupRestorePhaseFfi.COMPLETE, operation = "op1", revision = 2u, events = 5u)

            // 1) Normal EOF delivers snapshot(true), live(false), and closes once.
            val eofWatch = FakeNativeWatch(snap, ArrayDeque(listOf(live, null)))
            val received = mutableListOf<Pair<ULong, Boolean>>()
            nativeAccess(eofWatch, dispatcher).followRestore { s, isSnap -> received += s.revision to isSnap }
            assertEquals(listOf(1uL to true, 2uL to false), received)
            assertEquals(1, eofWatch.closed)

            // 2) Error from next() still closes the watch once.
            val errorWatch = FakeNativeWatch(snap, nextError = MarmotKitException.Runtime("eof"))
            val result = runCatchingCancellable { nativeAccess(errorWatch, dispatcher).followRestore { _, _ -> } }
            assertTrue(result.isFailure)
            assertEquals(1, errorWatch.closed)

            // 3) Cancellation while waiting on next() closes the watch once.
            val cancelWatch = FakeNativeWatch(snap, suspendNextForever = true)
            val job = launch { nativeAccess(cancelWatch, dispatcher).followRestore { _, _ -> } }
            runCurrent()
            job.cancel()
            runCurrent()
            assertEquals(1, cancelWatch.closed)
        }

    /** Creates a [HistoryBackupsController] bound to [fake] on this test scope's virtual clock. */
    private fun TestScope.controller(
        fake: ScriptedRestoreBackups,
        isCurrent: () -> Boolean = { true },
    ): HistoryBackupsController {
        fake.current = isCurrent
        fake.clock = { currentTime }
        return HistoryBackupsController(fake, scope = this)
    }

    /** Returns the controller's currently visible restore progress. */
    private fun HistoryBackupsController.restore(): HistoryRestoreProgress? = state.value.restore

    /** Creates a [NativeHistoryBackupsAccess] backed by a proxy [MarmotInterface] returning [watch]. */
    private fun nativeAccess(
        watch: BackupRestoreSubscription,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ): NativeHistoryBackupsAccess {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "watchBackupRestore" -> watch
                    else -> error("Unexpected MarmotInterface call: ${method.name}")
                }
            } as MarmotInterface
        return NativeHistoryBackupsAccess(
            account = "personal",
            marmot = marmot,
            owns = { true },
            dispatcher = dispatcher,
        )
    }

    /** Fake [BackupRestoreSubscription] recording [close] calls without touching native pointers. */
    private class FakeNativeWatch(
        private val initialSnapshot: BackupRestoreStatusFfi?,
        private val queuedNext: ArrayDeque<BackupRestoreStatusFfi?> = ArrayDeque(),
        private val nextError: Throwable? = null,
        private val suspendNextForever: Boolean = false,
    ) : BackupRestoreSubscription(NoPointer) {
        var closed: Int = 0

        /** Returns the scripted opening snapshot. */
        override fun snapshot(): BackupRestoreStatusFfi? = initialSnapshot

        /** Yields queued live statuses, throws [nextError], or suspends until cancelled. */
        override suspend fun next(): BackupRestoreStatusFfi? {
            if (suspendNextForever) awaitCancellation()
            nextError?.let { throw it }
            return if (queuedNext.isEmpty()) null else queuedNext.removeFirst()
        }

        /** Counts native watch closes. */
        override fun close() {
            closed += 1
        }
    }

    /** Scripted [HistoryBackupsAccess] fake tracking attempt timestamps, active watchers, and restore reads. */
    private class ScriptedRestoreBackups : HistoryBackupsAccess {
        var current: () -> Boolean = { true }
        var clock: () -> Long = { 0L }
        var settings = BackupSettingsFfi(enabled = false, thisDeviceWrites = false)
        var settingsError: Exception? = null
        var restoreStatus = status(BackupRestorePhaseFfi.IDLE, operation = null, revision = 0u)
        var restoreStatusError: Exception? = null
        var restoreStatusGate: CompletableDeferred<Unit>? = null
        val restoreStatusHandlers = ArrayDeque<suspend () -> BackupRestoreStatusFfi>()
        var restoreStatusCalls = 0
        var activeWatchers = 0
        val followAttempts = mutableListOf<Long>()
        val followHandlers = ArrayDeque<suspend ((BackupRestoreStatusFfi, Boolean) -> Unit) -> Unit>()
        var defaultFollow: suspend ((BackupRestoreStatusFfi, Boolean) -> Unit) -> Unit = {}

        /** Reports scripted owner liveness. */
        override fun isCurrent(): Boolean = current()

        /** Returns scripted settings or throws [settingsError]. */
        override suspend fun settings(): BackupSettingsFfi {
            settingsError?.let { throw it }
            return settings
        }

        /** Unused setup entrypoint in restore-watch tests. */
        override suspend fun beginWords(): RecoveryWordsFfi = error("unused")

        /** Unused confirmation entrypoint in restore-watch tests. */
        override suspend fun confirmWords(answers: List<String>) = error("unused")

        /** No-op setup cleanup for restore-watch tests. */
        override suspend fun forgetWords() = Unit

        /** No-op disable for restore-watch tests. */
        override suspend fun turnOff() = Unit

        /** Returns scripted [restoreStatus] as the newly started restore status. */
        override suspend fun beginRestore(words: String): BackupRestoreStatusFfi = restoreStatus

        /** No-op cancellation for restore-watch tests. */
        override suspend fun cancelRestore(operation: String) = Unit

        /** Records calls, runs any queued handler, or awaits [restoreStatusGate] and returns [restoreStatus]. */
        override suspend fun restoreStatus(): BackupRestoreStatusFfi {
            restoreStatusCalls += 1
            if (restoreStatusHandlers.isNotEmpty()) return restoreStatusHandlers.removeFirst().invoke()
            restoreStatusGate?.await()
            restoreStatusError?.let { throw it }
            return restoreStatus
        }

        /** Records attempt timestamp, tracks concurrent active watchers, and runs the next scripted handler. */
        override suspend fun followRestore(onStatus: (BackupRestoreStatusFfi, Boolean) -> Unit) {
            followAttempts += clock()
            activeWatchers += 1
            try {
                val handler = if (followHandlers.isEmpty()) defaultFollow else followHandlers.removeFirst()
                handler(onStatus)
            } finally {
                activeWatchers -= 1
            }
        }
    }

    private companion object {
        const val WORDS_LINE = "alpha beta gamma delta echo foxtrot golf hotel india juliet kilo lima"

        /** Builds a [BackupRestoreStatusFfi] fixture with the given phase, operation, revision, and event count. */
        fun status(
            phase: BackupRestorePhaseFfi,
            operation: String?,
            revision: ULong,
            events: ULong = 0u,
        ) = BackupRestoreStatusFfi(
            operation = operation,
            phase = phase,
            importedBundles = 0u,
            importedEvents = events,
            failedArchives = 0u,
            failedBundles = 0u,
            skippedBundles = 0u,
            revision = revision,
        )
    }
}
