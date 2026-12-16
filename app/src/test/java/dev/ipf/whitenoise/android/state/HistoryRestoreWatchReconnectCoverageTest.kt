package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.BackupRestorePhaseFfi
import dev.ipf.marmotkit.BackupRestoreStatusFfi
import dev.ipf.marmotkit.BackupSettingsFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RecoveryWordsFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5391: [HistoryBackupsController.watchRestore] reconnects across transient stream EOFs and
 * errors with bounded exponential backoff while current, exits immediately on cancellation, retirement, or
 * unavailability, and [HistoryBackupsController.refresh] reloads restore status and re-arms an inactive watcher
 * without duplicating an active one.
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
                        onStatus(status(BackupRestorePhaseFfi.DISCOVERING, operation = "op1", revision = 1u))
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 3u),
                        )
                    }
                    followHandlers += { throw MarmotKitException.Runtime("worker closed") }
                    followHandlers += { onStatus ->
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 3u),
                        )
                        onStatus(
                            status(BackupRestorePhaseFfi.COMPLETE, operation = "op1", revision = 3u, events = 12u),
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

            // Wait just shy of initial backoff: must not reconnect yet.
            advanceTimeBy(LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS - 1L)
            runCurrent()
            assertEquals(1, fake.followAttempts.size)

            // At 500ms: reconnect hits transient Runtime error.
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, fake.followAttempts.size)
            assertNull(controller.state.value.problem)

            // Next delay doubles to 1_000ms.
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

    /** Stops after bounded exponential retries on persistent EOF or repeated identical snapshots. */
    @Test fun watchRestoreStopsAfterBoundedRetriesOnRepeatedEofOrSameSnapshot() =
        runTest {
            val emptyEofFake = ScriptedRestoreBackups()
            val emptyController = controller(emptyEofFake)
            emptyController.watchRestore()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()

            assertEquals(
                listOf(0L, 500L, 1_500L, 3_500L, 7_500L, 15_500L, 23_500L),
                emptyEofFake.followAttempts,
            )

            // A broken stream that replays the same non-idle snapshot on every EOF must still stop cleanly.
            val staleSnapshotFake =
                ScriptedRestoreBackups().apply {
                    defaultFollow = { onStatus ->
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 5u),
                        )
                    }
                }
            val staleController = controller(staleSnapshotFake)
            staleController.watchRestore()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()

            // First attempt advances from null -> rev 2 (resets once), then 1 + WATCH_RESTORE_MAX_RETRIES stop.
            assertEquals(2 + WATCH_RESTORE_MAX_RETRIES, staleSnapshotFake.followAttempts.size)
            assertEquals(2L, staleController.restore()?.revision)
        }

    /** Resets retry budget and backoff floor once a stream delivers a strictly newer restore revision. */
    @Test fun watchRestoreResetsRetryBudgetAfterReceivingNewerRevision() =
        runTest {
            val fake =
                ScriptedRestoreBackups().apply {
                    repeat(4) { followHandlers += { throw MarmotKitException.Runtime("transient") } }
                    followHandlers += { onStatus ->
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 9u),
                        )
                    }
                }
            val controller = controller(fake)
            controller.watchRestore()
            runCurrent()

            // 4 failures at t = 0, 500, 1_500, 3_500 -> attempt 5 runs at t = 7_500 and advances to rev 2.
            advanceTimeBy(7_500L)
            runCurrent()
            assertEquals(5, fake.followAttempts.size)
            assertEquals(9L, controller.restore()?.importedMessages)

            // Backoff resets to 500ms (not 8_000ms), so attempt 6 runs at t = 8_000.
            advanceTimeBy(LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS)
            runCurrent()
            assertEquals(6, fake.followAttempts.size)
            assertEquals(8_000L, fake.followAttempts.last())

            // Full retry budget remains after the reset (WATCH_RESTORE_MAX_RETRIES retries after attempt 6).
            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals(6 + WATCH_RESTORE_MAX_RETRIES, fake.followAttempts.size)
        }

    /** Stops retrying immediately on close, owner retirement, cancellation, or unavailable builds. */
    @Test fun watchRestoreStopsImmediatelyOnCloseRetirementCancellationOrUnavailable() =
        runTest {
            // 1) close() while sleeping in backoff prevents any subsequent attempt.
            val closedFake = ScriptedRestoreBackups()
            val closedController = controller(closedFake)
            closedController.watchRestore()
            runCurrent()
            assertEquals(1, closedFake.followAttempts.size)
            closedController.close()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, closedFake.followAttempts.size)

            // 2) Owner retirement drops late status updates and exits with zero retries.
            var current = true
            val retiredFake =
                ScriptedRestoreBackups().apply {
                    followHandlers += { onStatus ->
                        current = false
                        onStatus(
                            status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 2u, events = 7u),
                        )
                    }
                }
            val retiredController = controller(retiredFake, isCurrent = { current })
            retiredController.watchRestore()
            runCurrent()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, retiredFake.followAttempts.size)
            assertNull(retiredController.state.value.restore)

            // 3) CancellationException propagates without retrying.
            val cancelledFake =
                ScriptedRestoreBackups().apply {
                    followHandlers += { throw CancellationException("cancelled") }
                }
            val cancelledController = controller(cancelledFake)
            cancelledController.watchRestore()
            runCurrent()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, cancelledFake.followAttempts.size)

            // 4) roster_unsupported stops immediately without retrying.
            val unavailableFake =
                ScriptedRestoreBackups().apply {
                    followHandlers += { throw MarmotKitException.Runtime("device group refused: roster_unsupported") }
                }
            val unavailableController = controller(unavailableFake)
            unavailableController.watchRestore()
            runCurrent()
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, unavailableFake.followAttempts.size)
        }

    /**
     * Refresh reloads restore status, protects newer streamed revisions, and restarts an inactive watcher without
     * duplicating an active one.
     */
    @Test fun refreshReloadsRestoreStatusAndRearmsInactiveWatcherWithoutDuplicatingActiveWatcher() =
        runTest {
            val fake = ScriptedRestoreBackups()
            val controller = controller(fake)

            // Exhaust bounded retries so the watcher becomes inactive.
            controller.watchRestore()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()
            val exhaustedAttempts = fake.followAttempts.size
            assertEquals(1 + WATCH_RESTORE_MAX_RETRIES, exhaustedAttempts)
            assertEquals(0, fake.activeWatchers)

            // Configure settings, restore status, and a live stream for refresh() re-arming.
            var liveSink: ((BackupRestoreStatusFfi) -> Unit)? = null
            fake.settings = BackupSettingsFfi(enabled = true, thisDeviceWrites = true)
            fake.restoreStatus =
                status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 4u, events = 20u)
            fake.followHandlers += { onStatus ->
                liveSink = onStatus
                awaitCancellation()
            }

            controller.refresh()
            runCurrent()
            assertEquals(HistoryBackupStatus.On(thisDeviceWrites = true), controller.state.value.status)
            assertEquals(BackupRestorePhaseFfi.RESTORING, controller.restore()?.phase)
            assertEquals(20L, controller.restore()?.importedMessages)
            assertEquals(exhaustedAttempts + 1, fake.followAttempts.size)
            assertEquals(1, fake.activeWatchers)

            // Live stream advances to rev 5.
            liveSink!!.invoke(status(BackupRestorePhaseFfi.COMPLETE, operation = "op1", revision = 5u, events = 25u))
            assertEquals(BackupRestorePhaseFfi.COMPLETE, controller.restore()?.phase)
            assertEquals(25L, controller.restore()?.importedMessages)

            // Refresh while watcher is active with a stale restoreStatus (rev 3): must not duplicate or downgrade.
            fake.restoreStatus =
                status(BackupRestorePhaseFfi.RESTORING, operation = "op1", revision = 3u, events = 10u)
            controller.refresh()
            runCurrent()
            assertEquals(exhaustedAttempts + 1, fake.followAttempts.size)
            assertEquals(1, fake.activeWatchers)
            assertEquals(5L, controller.restore()?.revision)
            assertEquals(25L, controller.restore()?.importedMessages)

            controller.close()
            runCurrent()
            assertEquals(0, fake.activeWatchers)
        }

    /**
     * Refresh keeps settings updates when restore status fails transiently and rejects late restore status after
     * owner retirement.
     */
    @Test fun refreshPreservesSettingsOnRestoreStatusErrorAndRejectsRetiredOwner() =
        runTest {
            val fake =
                ScriptedRestoreBackups().apply {
                    settings = BackupSettingsFfi(enabled = true, thisDeviceWrites = false)
                    restoreStatus =
                        status(BackupRestorePhaseFfi.COMPLETE, operation = "op1", revision = 5u, events = 25u)
                    followHandlers += { awaitCancellation() }
                }
            val controller = controller(fake)
            controller.refresh()
            runCurrent()
            assertEquals(5L, controller.restore()?.revision)

            // Transient restoreStatus() error must not break settings reload, set problem, or clear restore state.
            fake.settings = BackupSettingsFfi(enabled = false, thisDeviceWrites = false)
            fake.restoreStatusError = MarmotKitException.Runtime("io")
            controller.refresh()
            runCurrent()
            assertEquals(HistoryBackupStatus.Off, controller.state.value.status)
            assertNull(controller.state.value.problem)
            assertEquals(5L, controller.restore()?.revision)
            assertEquals(1, fake.activeWatchers)

            controller.close()
            runCurrent()
            assertEquals(0, fake.activeWatchers)

            // Late restoreStatus() after owner retirement is rejected and never starts a watcher.
            var current = true
            val gate = CompletableDeferred<Unit>()
            val retiringFake =
                ScriptedRestoreBackups().apply {
                    restoreStatusGate = gate
                    restoreStatus =
                        status(BackupRestorePhaseFfi.RESTORING, operation = "op2", revision = 9u, events = 40u)
                }
            val retiringController = controller(retiringFake, isCurrent = { current })
            retiringController.refresh()
            runCurrent()
            current = false
            gate.complete(Unit)
            runCurrent()
            assertNull(retiringController.state.value.restore)
            assertTrue(retiringFake.followAttempts.isEmpty())
        }

    /** Starting a restore re-arms an inactive watcher without duplicating an active one. */
    @Test fun beginRestoreRearmsInactiveWatcherWithoutDuplicatingActiveWatcher() =
        runTest {
            val fake = ScriptedRestoreBackups()
            val controller = controller(fake)
            controller.watchRestore()
            runCurrent()
            advanceTimeBy(120_000L)
            runCurrent()
            val exhausted = 1 + WATCH_RESTORE_MAX_RETRIES
            assertEquals(exhausted, fake.followAttempts.size)
            assertEquals(0, fake.activeWatchers)

            var liveSink: ((BackupRestoreStatusFfi) -> Unit)? = null
            fake.restoreStatus = status(BackupRestorePhaseFfi.DISCOVERING, operation = "op1", revision = 1u)
            fake.followHandlers += { onStatus ->
                liveSink = onStatus
                awaitCancellation()
            }

            controller.beginRestore("alpha beta gamma delta echo foxtrot golf hotel india juliet kilo lima")
            runCurrent()
            assertEquals(exhausted + 1, fake.followAttempts.size)
            assertEquals(1, fake.activeWatchers)
            assertEquals(BackupRestorePhaseFfi.DISCOVERING, controller.restore()?.phase)

            // Calling watchRestore() while active does not launch a second concurrent stream.
            controller.watchRestore()
            runCurrent()
            assertEquals(exhausted + 1, fake.followAttempts.size)
            assertEquals(1, fake.activeWatchers)

            liveSink!!.invoke(status(BackupRestorePhaseFfi.COMPLETE, operation = "op1", revision = 2u, events = 8u))
            assertEquals(BackupRestorePhaseFfi.COMPLETE, controller.restore()?.phase)
            assertEquals(8L, controller.restore()?.importedMessages)

            controller.close()
            runCurrent()
            assertEquals(0, fake.activeWatchers)
        }

    /** Production controller and native access retain the bounded retry loop, refresh re-arm, and handle close. */
    @Test fun controllerAndNativeAccessPreserveRestoreWatchReconnectInvariants() {
        val controller = appModuleSource(CONTROLLER_FILE)
        val watchBody = controller.functionBody("watchRestore")
        assertTrue(
            "watchRestore must guard against duplicate active watchers",
            "watchJob?.isActive == true" in watchBody,
        )
        assertTrue("watchRestore must run the retry loop", "runWatchRestoreLoop(access)" in watchBody)

        val loopBody = controller.functionBody("runWatchRestoreLoop")
        assertTrue(
            "loop must start from shared live subscription delay",
            "LIVE_SUBSCRIPTION_INITIAL_RETRY_DELAY_MS" in loopBody,
        )
        assertTrue("loop must cap retries", "WATCH_RESTORE_MAX_RETRIES" in loopBody)
        assertTrue("loop must use bounded exponential backoff", "nextLiveSubscriptionRetryDelayMillis(" in loopBody)
        assertTrue("loop must check current() ownership", "current()" in loopBody)

        val attemptBody = controller.functionBody("observeRestoreOnce")
        assertTrue("followRestore must run inside runCatchingCancellable", "runCatchingCancellable" in attemptBody)
        assertTrue(
            "followRestore must check current() before applying",
            "if (!current()) return@followRestore" in attemptBody,
        )

        val refreshBody = controller.functionBody("refresh")
        assertTrue("refresh must reload settings", "reloadSettings()" in refreshBody)
        assertTrue("refresh must reload restore status", "reloadRestoreStatus()" in refreshBody)
        assertTrue("refresh must re-arm watchRestore", "watchRestore()" in refreshBody)

        val beginRestoreBody = controller.functionBody("beginRestore")
        assertTrue("beginRestore must re-arm watchRestore", "watchRestore()" in beginRestoreBody)

        val nativeAccess = appModuleSource(APP_STATE_BACKUPS_FILE)
        val followBody = nativeAccess.functionBody("followRestore")
        assertTrue("native watch acquisition must stay NonCancellable", "withContext(NonCancellable)" in followBody)
        assertTrue("native watch must close in finally", "} finally {" in followBody && "watch.close()" in followBody)
        assertTrue(
            "closed flag must be volatile for cross-dispatcher visibility",
            "@Volatile\n    private var closed = false" in controller,
        )
    }

    private fun HistoryBackupsController.restore(): HistoryRestoreProgress? = state.value.restore

    private fun TestScope.controller(
        fake: ScriptedRestoreBackups,
        isCurrent: () -> Boolean = { true },
    ): HistoryBackupsController {
        fake.current = isCurrent
        fake.clock = { currentTime }
        return HistoryBackupsController(fake, scope = this)
    }

    private class ScriptedRestoreBackups : HistoryBackupsAccess {
        var current: () -> Boolean = { true }
        var clock: () -> Long = { 0L }
        var settings = BackupSettingsFfi(enabled = false, thisDeviceWrites = false)
        var restoreStatus = status(BackupRestorePhaseFfi.IDLE, operation = null, revision = 0u)
        var restoreStatusError: Exception? = null
        var restoreStatusGate: CompletableDeferred<Unit>? = null
        var activeWatchers = 0
        val followAttempts = mutableListOf<Long>()
        val followHandlers = ArrayDeque<suspend ((BackupRestoreStatusFfi) -> Unit) -> Unit>()
        var defaultFollow: suspend ((BackupRestoreStatusFfi) -> Unit) -> Unit = {}

        override fun isCurrent(): Boolean = current()

        override suspend fun settings(): BackupSettingsFfi = settings

        override suspend fun beginWords(): RecoveryWordsFfi = error("unused")

        override suspend fun confirmWords(answers: List<String>) = error("unused")

        override suspend fun forgetWords() = Unit

        override suspend fun turnOff() = Unit

        override suspend fun beginRestore(words: String): BackupRestoreStatusFfi = restoreStatus

        override suspend fun cancelRestore(operation: String) = Unit

        override suspend fun restoreStatus(): BackupRestoreStatusFfi {
            restoreStatusGate?.await()
            restoreStatusError?.let { throw it }
            return restoreStatus
        }

        override suspend fun followRestore(onStatus: (BackupRestoreStatusFfi) -> Unit) {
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
        const val CONTROLLER_FILE = "src/main/java/dev/ipf/whitenoise/android/state/HistoryBackupsController.kt"
        const val APP_STATE_BACKUPS_FILE = "src/main/java/dev/ipf/whitenoise/android/state/AppStateHistoryBackups.kt"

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
