package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceGroupMoveStateFfi
import dev.ipf.marmotkit.DeviceGroupMoveViewFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.ui.devices.fixtureCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Collections

/** Verifies receiver onboarding wake coverage and foreground-safe background wake budgets (#6558). */
@OptIn(ExperimentalCoroutinesApi::class)
class PostLinkMaintenanceWakeTest {
    /** Staying in foreground for >=10 minutes does not consume the 10-minute background wake budget. */
    @Test
    fun foregroundTimeDoesNotBurnTheBackgroundPostLinkWakeBudget() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(true)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)
                runCurrent()

                // Remain in foreground past the 10-minute background wake cap.
                advanceTimeBy(15 * 60_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // Leaving foreground gets the full 10-minute background grace.
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                advanceTimeBy(9 * 60_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                advanceTimeBy(60_000L)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /** Background time spent is deducted across foreground returns, and exhausted stalled work cannot renew it. */
    @Test
    fun backgroundBudgetAccountsAcrossForegroundReturnsAndCannotRenewOnceExhausted() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(true)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)

                lifecycle.setAppInForeground(false)
                runCurrent()
                advanceTimeBy(4 * 60_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // Return to foreground for 20 minutes; remaining 6 minutes must stay intact.
                lifecycle.setAppInForeground(true)
                advanceTimeBy(20 * 60_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                lifecycle.setAppInForeground(false)
                advanceTimeBy(5 * 60_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                advanceTimeBy(60_000L)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)

                // Bouncing foreground -> background while stalled cannot mint a fresh background budget.
                lifecycle.setAppInForeground(true)
                runCurrent()
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertEquals(listOf("pause:alice", "resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /** Active receiver handshake states (WaitingForOtherDevice / Joining) keep maintenance resumed in background. */
    @Test
    fun waitingForOtherDeviceAndJoiningKeepMaintenanceAwake() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice", "bob"))
                lifecycle.setAppInForeground(true)
                lifecycle.reportSignal(
                    snapshot(newDevice = NewDeviceLinkStateFfi.WaitingForOtherDevice),
                    receiving = false,
                )
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)

                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)

                lifecycle.reportSignal(
                    snapshot(newDevice = NewDeviceLinkStateFfi.Ended(DeviceLinkEndReasonFfi.CANCELLED)),
                    receiving = false,
                )
                runCurrent()
                assertEquals(listOf("pause:bob", "pause:alice"), marmot.calls)
            }
        }

    /** Pending device-group moves (WAITING_FOR_WELCOME / JOINING) keep maintenance resumed until settled. */
    @Test
    fun pendingDeviceGroupMovesKeepMaintenanceAwakeUntilSettled() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
                marmot.calls.clear()

                lifecycle.reportSignal(
                    snapshot(moves = listOf(move(DeviceGroupMoveStateFfi.WAITING_FOR_WELCOME))),
                    receiving = false,
                )
                runCurrent()
                assertEquals(listOf("resume:alice"), marmot.calls)

                lifecycle.reportSignal(
                    snapshot(moves = listOf(move(DeviceGroupMoveStateFfi.JOINING))),
                    receiving = false,
                )
                runCurrent()
                assertEquals(listOf("resume:alice"), marmot.calls)

                lifecycle.reportSignal(
                    snapshot(moves = listOf(move(DeviceGroupMoveStateFfi.MADE))),
                    receiving = false,
                )
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /** Transitioning from active link to Linked without chatProgress keeps maintenance awake for 3 minutes max. */
    @Test
    fun postLinkedPreInventoryWaitKeepsAwakeAndExpiresWithoutInventory() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(true)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = false)
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // Inconclusive read must not cancel the active pre-inventory wait.
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = null)
                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS - 1_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /** Pre-inventory wait hands off seamlessly to chat-join progress without renewing the 10-minute cap. */
    @Test
    fun preInventoryHandsOffToChatProgressUnderTheSameWakeCap() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(false)
                runCurrent()
                marmot.calls.clear()

                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)
                runCurrent()
                assertEquals(listOf("resume:alice"), marmot.calls)

                advanceTimeBy(60_000L)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = false)
                advanceTimeBy(2 * 60_000L)
                lifecycle.reportSignal(
                    snapshot(
                        newDevice = NewDeviceLinkStateFfi.Linked,
                        chatProgress = listOf(LinkChatProgressFfi("self", true, 5u, 3u)),
                    ),
                    receiving = false,
                )
                runCurrent()
                assertEquals(listOf("resume:alice"), marmot.calls)

                // Total 10 minutes since Joining started in background must still expire the cap.
                advanceTimeBy(7 * 60_000L)
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /** Chat inventory arriving after provisional pre-inventory expiry keeps only the remaining background budget. */
    @Test
    fun inventoryArrivingAfterProvisionalPreInventoryExpiryKeepsOnlyRemainingBudget() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(false)
                runCurrent()
                marmot.calls.clear()

                // 1 minute in Joining, then 3 minutes in provisional pre-inventory wait -> 4 minutes spent.
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)
                runCurrent()
                assertEquals(listOf("resume:alice"), marmot.calls)

                advanceTimeBy(60_000L)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = false)
                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS)
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)

                // Inventory arrives 1 minute later; only the original 6 remaining minutes are allowed.
                advanceTimeBy(60_000L)
                lifecycle.reportSignal(
                    snapshot(
                        newDevice = NewDeviceLinkStateFfi.Linked,
                        chatProgress = listOf(LinkChatProgressFfi("self", true, 5u, 3u)),
                    ),
                    receiving = false,
                )
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice", "resume:alice"), marmot.calls)

                advanceTimeBy(5 * 60_000L)
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice", "resume:alice"), marmot.calls)

                advanceTimeBy(60_000L)
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice", "resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /**
     * Foreground watcher publishing a fresh Linked timestamp directly fences a delayed pre-link idle read
     * while preserving independent history-import sequencing.
     */
    @Test
    fun foregroundLinkedPublishFencesDelayedPreLinkIdleReadWithoutBlockingHistory() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(true)
                var current = snapshot(newDevice = NewDeviceLinkStateFfi.Joining)
                val watcher =
                    DeviceLinkRequestWatcher(
                        readSnapshot = { current },
                        nowMs = { dispatcher.scheduler.currentTime },
                        beginLinkRead = lifecycle::postLinkWatcherRead,
                    )
                // Watcher saw Joining earlier, while process maintenance missed all in-progress states.
                watcher.reread("alice")

                // Process refresh captured an idle snapshot before linking and finishes after watcher publishes Linked.
                val staleIdleRefresh = checkNotNull(lifecycle.postLinkSignalRead("alice"))

                // Watcher reads and publishes Linked with no intervening process Linked report.
                current = snapshot(newDevice = NewDeviceLinkStateFfi.Linked)
                watcher.reread("alice")

                // Delayed pre-link idle refresh completes after watcher publication and must not cancel the wake.
                staleIdleRefresh(snapshot().postLinkSignal(), false)

                // Backgrounding before any subsequent native event must keep maintenance awake for 3 minutes.
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS - 1_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /**
     * A delayed pre-link process read with active history import keeps its history signal even when the
     * watcher's newer Linked read fences the stale idle link snapshot.
     */
    @Test
    fun watcherLinkedReadFencesStaleIdleLinkWhileKeepingIndependentHistoryImport() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(true)
                var current = snapshot(newDevice = NewDeviceLinkStateFfi.Joining)
                val watcher =
                    DeviceLinkRequestWatcher(
                        readSnapshot = { current },
                        nowMs = { dispatcher.scheduler.currentTime },
                        beginLinkRead = lifecycle::postLinkWatcherRead,
                    )
                watcher.reread("alice")

                // Process read starts before watcher sees Linked; its link snapshot is stale, history is receiving.
                val staleLinkWithReceivingHistory = checkNotNull(lifecycle.postLinkSignalRead("alice"))
                current = snapshot(newDevice = NewDeviceLinkStateFfi.Linked)
                watcher.reread("alice")

                staleLinkWithReceivingHistory(snapshot().postLinkSignal(), true)
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // Past the 3-minute pre-inventory expiry, independent history import must keep maintenance awake.
                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS + 60_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // Full 10-minute background cap still applies.
                advanceTimeBy(6 * 60_000L)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /**
     * A multi-account watcher refresh that read Linked before inventory while waiting on another account
     * cannot overwrite newer pending joins recorded by the process with a 3-minute provisional wake.
     */
    @Test
    fun multiAccountWatcherPublishCannotOverwriteNewerProcessPendingJoins() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice", "bob"))
                lifecycle.setAppInForeground(true)
                var aliceSnapshot = snapshot(newDevice = NewDeviceLinkStateFfi.Joining)
                val bobStarted = CompletableDeferred<Unit>()
                val bobGate = CompletableDeferred<Unit>()
                val watcher =
                    DeviceLinkRequestWatcher(
                        readSnapshot = { account ->
                            if (account == "alice") {
                                aliceSnapshot
                            } else {
                                bobStarted.complete(Unit)
                                bobGate.await()
                                snapshot()
                            }
                        },
                        nowMs = { dispatcher.scheduler.currentTime },
                        beginLinkRead = lifecycle::postLinkWatcherRead,
                    )
                watcher.reread("alice")

                // Multi-account refresh reads alice=Linked (no inventory yet) and waits on bob.
                aliceSnapshot = snapshot(newDevice = NewDeviceLinkStateFfi.Linked)
                val refreshJob = launch { watcher.refresh(listOf("alice", "bob")) }
                runCurrent()
                bobStarted.await()

                // Process sees alice=Linked with joins pending while the watcher is still waiting on bob.
                val pendingJoins =
                    snapshot(
                        newDevice = NewDeviceLinkStateFfi.Linked,
                        chatProgress = listOf(LinkChatProgressFfi("self", true, 5u, 3u)),
                    )
                lifecycle.reportSignal(pendingJoins, receiving = false)

                // Watcher finishes bob and publishes its older pre-inventory Linked read for alice.
                bobGate.complete(Unit)
                refreshJob.join()

                // Backgrounding with no further update keeps the full 10-minute budget, not 3 minutes.
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)
                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS + 60_000L)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)
                advanceTimeBy(6 * 60_000L)
                runCurrent()
                assertEquals(listOf("pause:bob", "pause:alice"), marmot.calls)
            }
        }

    /** Inventory with zero joins remaining and a failed history read keeps the 3-minute provisional deadline. */
    @Test
    fun inventoryWithZeroRemainingAndFailedHistoryReadKeepsThreeMinuteProvisionalDeadline() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(true)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = false)
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // First inventory arrives with zero joins remaining while both history read attempts fail.
                lifecycle.reportSignal(
                    snapshot(
                        newDevice = NewDeviceLinkStateFfi.Linked,
                        chatProgress = listOf(LinkChatProgressFfi("self", true, 5u, 0u)),
                    ),
                    receiving = null,
                )
                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS - 1_000L)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // Provisional 3-minute deadline must still pause maintenance rather than leaking to the 10-minute cap.
                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /** An already-Linked device with no prior linking state does not wake, while foreground linkedAtMs arms once. */
    @Test
    fun alreadyLinkedDeviceDoesNotWakeAndForegroundLinkedAtMsArmsOnce() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
                marmot.calls.clear()

                // First observation already Linked with no linkedAtMs must stay paused.
                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = false)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                // Foreground watcher recorded Linked 60s ago -> remaining 2 minutes of pre-inventory wait.
                advanceTimeBy(60_000L)
                val linkedAtMs = 0L
                lifecycle.reportSignal(
                    snapshot(newDevice = NewDeviceLinkStateFfi.Linked),
                    receiving = false,
                    linkedAtMs = linkedAtMs,
                )
                runCurrent()
                assertEquals(listOf("resume:alice"), marmot.calls)

                advanceTimeBy(2 * 60_000L)
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)

                // Re-reporting the same linkedAtMs cannot re-arm the pre-inventory wait.
                lifecycle.reportSignal(
                    snapshot(newDevice = NewDeviceLinkStateFfi.Linked),
                    receiving = false,
                    linkedAtMs = linkedAtMs,
                )
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /** A late foreground linkedAtMs cannot re-arm a link whose pre-inventory wait already expired. */
    @Test
    fun lateLinkedAtMsCannotRearmAnAlreadyConsumedPreInventoryWait() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(false)
                runCurrent()
                marmot.calls.clear()

                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Joining), receiving = false)
                runCurrent()
                assertEquals(listOf("resume:alice"), marmot.calls)

                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = false)
                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS)
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)

                // A later foreground refresh producing a fresh linkedAtMs must not wake the expired link again.
                advanceTimeBy(60_000L)
                lifecycle.reportSignal(
                    snapshot(newDevice = NewDeviceLinkStateFfi.Linked),
                    receiving = false,
                    linkedAtMs = dispatcher.scheduler.currentTime,
                )
                runCurrent()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /**
     * Comparing with a transient history-read failure retains its in-progress observation across an older definitive
     * report completing after it (while preserving valid history evidence) and still holds the pre-inventory wake.
     */
    @Test
    fun comparingWithFailedHistoryReadStillArmsPreInventoryWaitOnLinked() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingWakeMarmot()
            withScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(true)
                val olderIdleRead = checkNotNull(lifecycle.postLinkSignalRead("alice"))
                val comparingRead = checkNotNull(lifecycle.postLinkSignalRead("alice"))

                // Newer Comparing snapshot with failed history read completes before older idle definitive report.
                val comparing = snapshot(newDevice = NewDeviceLinkStateFfi.Comparing(fixtureCode())).postLinkSignal()
                comparingRead(comparing, null)
                olderIdleRead(snapshot().postLinkSignal(), false)

                lifecycle.reportSignal(snapshot(newDevice = NewDeviceLinkStateFfi.Linked), receiving = false)
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertTrue(marmot.calls.isEmpty())

                advanceTimeBy(POST_LINK_PRE_INVENTORY_WAIT_MILLIS)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /** Publishes a classified snapshot and import read for `alice`. */
    private fun MarmotMaintenanceLifecycle.reportSignal(
        snapshot: DeviceLinkSnapshotFfi,
        receiving: Boolean?,
        linkedAtMs: Long? = null,
    ) {
        checkNotNull(postLinkSignalRead("alice"))(snapshot.postLinkSignal(linkedAtMs), receiving)
    }

    /** Runs [block] inside a supervised scope bound to [dispatcher]. */
    private inline fun withScope(
        dispatcher: TestDispatcher,
        block: (CoroutineScope) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    /** Creates a started maintenance lifecycle using [dispatcher]'s virtual clock. */
    private fun startedLifecycle(
        scope: CoroutineScope,
        dispatcher: TestDispatcher,
        marmot: MarmotInterface,
        accounts: List<String>,
    ): MarmotMaintenanceLifecycle =
        MarmotMaintenanceLifecycle(
            scope = scope,
            ioDispatcher = dispatcher,
            initialRuntime = marmot,
            initialRuntimeGeneration = 1,
            initialRuntimeStarted = true,
            initialAccounts = accounts,
            clockMs = { dispatcher.scheduler.currentTime },
        )

    /** Builds a device-link snapshot with the requested receiver state. */
    private fun snapshot(
        newDevice: NewDeviceLinkStateFfi? = null,
        moves: List<DeviceGroupMoveViewFfi> = emptyList(),
        chatProgress: List<LinkChatProgressFfi> = emptyList(),
    ): DeviceLinkSnapshotFfi =
        DeviceLinkSnapshotFfi(
            newDevice = newDevice,
            prompts = emptyList(),
            moves = moves,
            chatProgress = chatProgress,
        )

    /** Builds a device-group move view with [state]. */
    private fun move(state: DeviceGroupMoveStateFfi) = DeviceGroupMoveViewFfi("move-1", state, emptyList(), emptyList())
}

/** Minimal [MarmotInterface] double recording `pauseMaintenance` and `resumeMaintenance` calls. */
private class RecordingWakeMarmot : MarmotInterface by unusedWakeMarmot() {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Records a pause call. */
    override suspend fun pauseMaintenance(accountRef: String) {
        calls.add("pause:$accountRef")
    }

    /** Records a resume call. */
    override suspend fun resumeMaintenance(accountRef: String) {
        calls.add("resume:$accountRef")
    }
}

/** Dynamic proxy backing unused [MarmotInterface] methods in wake tests. */
private fun unusedWakeMarmot(): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "RecordingWakeMarmot"
            "close", "destroy" -> Unit
            else -> error("unexpected native call: ${method.name}")
        }
    } as MarmotInterface
