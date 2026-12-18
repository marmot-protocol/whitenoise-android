package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Collections

/** Verifies MDK maintenance pause/resume across background, foreground, wakes, accounts, and runtimes (#3580). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarmotMaintenanceLifecycleTest {
    /** A prestarted runtime admits work for its initial accounts before any visibility or inventory callback. */
    @Test
    fun initialStartedAccountsCanImmediatelyReportAndRunWork() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                checkNotNull(lifecycle.postLinkRead("alice"))(false, false)
                assertEquals(true, lifecycle.withResumedAccount(marmot, "alice") { true })
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /** Backgrounding pauses every eligible signed-in account and foregrounding resumes them all. */
    @Test
    fun backgroundPausesAllEligibleAccountsAndForegroundResumesThem() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice", "bob"))

                lifecycle.setAppInForeground(false)
                advanceUntilIdle()
                assertEquals(listOf("pause:alice", "pause:bob"), marmot.calls.sorted())

                marmot.calls.clear()
                lifecycle.setAppInForeground(true)
                advanceUntilIdle()
                assertEquals(listOf("resume:alice", "resume:bob"), marmot.calls.sorted())
            }
        }

    /** A cold foreground start sends zero redundant resume calls because MDK workers open unpaused. */
    @Test
    fun coldForegroundStartSkipsRedundantResumeCalls() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = MarmotMaintenanceLifecycle(scope = scope, ioDispatcher = dispatcher)

                lifecycle.setAppInForeground(true)
                lifecycle.onRuntimeStarted(marmot, generation = 1, accounts = listOf("alice", "bob"))
                advanceUntilIdle()

                assertTrue("foreground start must not emit redundant calls: ${marmot.calls}", marmot.calls.isEmpty())
            }
        }

    /** A cold background start pauses eligible accounts as soon as the runtime finishes native start. */
    @Test
    fun coldBackgroundStartPausesAccountsAfterRuntimeStarts() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = MarmotMaintenanceLifecycle(scope = scope, ioDispatcher = dispatcher)

                lifecycle.onAccountsChanged(listOf("alice"))
                advanceUntilIdle()
                assertTrue("must not call MDK before native start completes", marmot.calls.isEmpty())

                lifecycle.onRuntimeStarted(marmot, generation = 1, accounts = listOf("alice", "bob"))
                advanceUntilIdle()
                assertEquals(listOf("pause:alice", "pause:bob"), marmot.calls.sorted())
            }
        }

    /** A push wake while backgrounded resumes maintenance during the wake and re-pauses when it ends. */
    @Test
    fun pushWakeWhileBackgroundedResumesDuringWakeAndRepausesAfter() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))

                lifecycle.setAppInForeground(false)
                advanceUntilIdle()
                assertEquals(listOf("pause:alice"), marmot.calls)
                marmot.calls.clear()

                lifecycle.withWakeLease {
                    advanceUntilIdle()
                    assertEquals(listOf("resume:alice"), marmot.calls)
                    marmot.calls.clear()
                }
                advanceUntilIdle()
                assertEquals(listOf("pause:alice"), marmot.calls)
            }
        }

    /** Overlapping wake leases keep maintenance resumed until the final lease releases. */
    @Test
    fun overlappingWakeLeasesWaitForFinalReleaseBeforeRepausing() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))

                lifecycle.setAppInForeground(false)
                advanceUntilIdle()
                marmot.calls.clear()

                val first = lifecycle.acquireWakeLease()
                val second = lifecycle.acquireWakeLease()
                advanceUntilIdle()
                assertEquals(listOf("resume:alice"), marmot.calls)

                lifecycle.releaseWakeLease(first)
                advanceUntilIdle()
                assertEquals(listOf("resume:alice"), marmot.calls)

                lifecycle.releaseWakeLease(second)
                advanceUntilIdle()
                assertEquals(listOf("resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /** Foregrounding during a background wake keeps maintenance resumed after the wake lease ends. */
    @Test
    fun foregroundingDuringWakeKeepsMaintenanceResumedOnLeaseRelease() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))

                lifecycle.setAppInForeground(false)
                advanceUntilIdle()
                marmot.calls.clear()

                lifecycle.withWakeLease {
                    advanceUntilIdle()
                    assertEquals(listOf("resume:alice"), marmot.calls)
                    lifecycle.setAppInForeground(true)
                }
                advanceUntilIdle()
                assertEquals(listOf("resume:alice"), marmot.calls)
            }
        }

    /** Rapid background-to-foreground transitions serialize per account so a late pause cannot win. */
    @Test
    fun rapidBackgroundToForegroundConvergesToResumedInOrder() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val pauseEntered = CompletableDeferred<Unit>()
            val releasePause = CompletableDeferred<Unit>()
            val marmot =
                RecordingMaintenanceMarmot(
                    onPause = { account ->
                        if (account == "alice") {
                            pauseEntered.complete(Unit)
                            releasePause.await()
                        }
                    },
                )
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))

                lifecycle.setAppInForeground(false)
                dispatcher.scheduler.runCurrent()
                pauseEntered.await()

                lifecycle.setAppInForeground(true)
                dispatcher.scheduler.runCurrent()
                releasePause.complete(Unit)
                advanceUntilIdle()

                assertEquals(listOf("pause:alice", "resume:alice"), marmot.calls)
            }
        }

    /** A stalled sibling account cannot block another account or delay a wake block. */
    @Test
    fun stalledSiblingAccountDoesNotBlockOtherAccountOrDelayWake() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val stallEntered = CompletableDeferred<Unit>()
            val releaseStall = CompletableDeferred<Unit>()
            val marmot =
                RecordingMaintenanceMarmot(
                    onPause = { account ->
                        if (account == "bob") {
                            stallEntered.complete(Unit)
                            releaseStall.await()
                        }
                    },
                )
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice", "bob"))

                lifecycle.setAppInForeground(false)
                dispatcher.scheduler.runCurrent()
                stallEntered.await()
                assertTrue("alice must pause while bob is stalled: ${marmot.calls}", "pause:alice" in marmot.calls)

                var wakeRan = false
                lifecycle.withWakeLease {
                    wakeRan = true
                }
                assertTrue("wake block must execute immediately without waiting on bob", wakeRan)

                releaseStall.complete(Unit)
                advanceUntilIdle()
            }
        }

    /** A failed pause leaves the account uncertain so foregrounding still calls resume without spin-looping. */
    @Test
    fun failedPauseMarksUncertainSoForegroundStillResumesWithoutSpinning() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var failPause = true
            val marmot =
                RecordingMaintenanceMarmot(
                    onPause = {
                        if (failPause) error("worker restarting")
                    },
                )
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))

                lifecycle.setAppInForeground(false)
                advanceUntilIdle()
                assertEquals("persistent failure must not spin-loop", listOf("pause:alice"), marmot.calls)

                failPause = false
                lifecycle.setAppInForeground(true)
                advanceUntilIdle()
                assertEquals(listOf("pause:alice", "resume:alice"), marmot.calls)
            }
        }

    /** A foreground flip that arrives while pause is failing still triggers resume immediately. */
    @Test
    fun foregroundFlipDuringFailingPauseStillTriggersResume() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val pauseEntered = CompletableDeferred<Unit>()
            val failPauseNow = CompletableDeferred<Unit>()
            val marmot =
                RecordingMaintenanceMarmot(
                    onPause = {
                        pauseEntered.complete(Unit)
                        failPauseNow.await()
                        error("transient failure")
                    },
                )
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))

                lifecycle.setAppInForeground(false)
                dispatcher.scheduler.runCurrent()
                pauseEntered.await()

                lifecycle.setAppInForeground(true)
                failPauseNow.complete(Unit)
                advanceUntilIdle()

                assertEquals(listOf("pause:alice", "resume:alice"), marmot.calls)
            }
        }

    /** Account list changes pause newly added accounts while backgrounded and retire signed-out accounts. */
    @Test
    fun accountAdditionsAndSignOutsPreservePausedState() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))

                lifecycle.setAppInForeground(false)
                advanceUntilIdle()
                assertEquals(listOf("pause:alice"), marmot.calls)
                marmot.calls.clear()

                lifecycle.onAccountsChanged(listOf("alice", "bob"))
                advanceUntilIdle()
                assertEquals(listOf("pause:bob"), marmot.calls)
                marmot.calls.clear()

                lifecycle.onAccountsChanged(listOf("alice"))
                lifecycle.onAccountsChanged(listOf("alice", "bob"))
                advanceUntilIdle()
                assertEquals("re-added account must be paused again", listOf("pause:bob"), marmot.calls)
            }
        }

    /** Runtime replacement pauses accounts on the new engine, and a generation bump reconciles surviving ones. */
    @Test
    fun runtimeReplacementAndGenerationBumpPreserveMaintenanceState() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val firstRuntime = RecordingMaintenanceMarmot()
            val secondRuntime = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, firstRuntime, listOf("alice"))

                lifecycle.setAppInForeground(false)
                advanceUntilIdle()
                assertEquals(listOf("pause:alice"), firstRuntime.calls)
                firstRuntime.calls.clear()

                lifecycle.onRuntimeGenerationChanged(generation = 2, runtime = firstRuntime, started = true)
                advanceUntilIdle()
                assertEquals(
                    "generation bump on same runtime re-applies pause",
                    listOf("pause:alice"),
                    firstRuntime.calls,
                )

                lifecycle.onRuntimeCleared(firstRuntime)
                lifecycle.onRuntimeStarted(secondRuntime, generation = 3, accounts = listOf("alice", "bob"))
                advanceUntilIdle()
                assertEquals(listOf("pause:alice", "pause:bob"), secondRuntime.calls.sorted())

                secondRuntime.calls.clear()
                lifecycle.setAppInForeground(true)
                advanceUntilIdle()
                assertEquals(listOf("resume:alice", "resume:bob"), secondRuntime.calls.sorted())
            }
        }

    /** Joining and receiving overlap, and only the account with unfinished work stays resumed. */
    @Test
    fun postLinkWakeEndsOnlyAfterBothSignalsSettle() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice", "bob"))
                lifecycle.setAppInForeground(true)
                val staleIdle = checkNotNull(lifecycle.postLinkRead("alice"))
                val joining = checkNotNull(lifecycle.postLinkRead("alice"))
                lifecycle.reportPostLinkWork(joining = null, receiving = false)
                joining(true, false)
                staleIdle(false, false)
                lifecycle.setAppInForeground(false)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)

                lifecycle.reportPostLinkWork(joining = false, receiving = null)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)

                lifecycle.reportPostLinkWork(joining = false, receiving = true)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)

                lifecycle.reportPostLinkWork(joining = false, receiving = false)
                runCurrent()
                assertEquals(listOf("pause:bob", "pause:alice"), marmot.calls)

                lifecycle.reportPostLinkWork(joining = false, receiving = true)
                runCurrent()
                assertEquals(listOf("pause:bob", "pause:alice", "resume:alice"), marmot.calls)
            }
        }

    /** Progress while already active cannot renew the budget, but a separate operation can start a new wake. */
    @Test
    fun continuousPostLinkWorkCannotRenewTheWakeBudget() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.reportPostLinkWork(joining = true, receiving = false)
                runCurrent()
                advanceTimeBy(9 * 60_000L)
                lifecycle.reportPostLinkWork(joining = false, receiving = true)
                advanceTimeBy(60_000L)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)

                lifecycle.reportPostLinkWork(joining = false, receiving = null)
                lifecycle.reportPostLinkWork(joining = false, receiving = true)
                runCurrent()
                assertEquals(listOf("pause:alice"), marmot.calls)

                lifecycle.reportPostLinkWork(joining = false, receiving = false)
                lifecycle.reportPostLinkWork(joining = false, receiving = true)
                runCurrent()
                assertEquals(listOf("pause:alice", "resume:alice"), marmot.calls)
            }
        }

    /** A sibling wipe fences old reads while the surviving account keeps only its remaining wake time. */
    @Test
    fun siblingWipePreservesTheCurrentPostLinkDeadline() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice", "bob"))
                lifecycle.reportPostLinkWork(joining = false, receiving = true)
                runCurrent()
                assertEquals(listOf("pause:bob"), marmot.calls)
                advanceTimeBy(9 * 60_000L)

                val beforeWipe = checkNotNull(lifecycle.postLinkRead("alice"))
                lifecycle.onRuntimeGenerationChanged(generation = 2, runtime = marmot, started = true)
                lifecycle.onAccountsChanged(listOf("alice"))
                beforeWipe(false, false)
                runCurrent()
                assertEquals(listOf("pause:bob", "resume:alice"), marmot.calls)

                advanceTimeBy(60_000L)
                runCurrent()
                assertEquals(listOf("pause:bob", "resume:alice", "pause:alice"), marmot.calls)

                lifecycle.reportPostLinkWork(joining = false, receiving = true)
                runCurrent()
                assertEquals(listOf("pause:bob", "resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /** Retired accounts and runtimes cannot transfer wakes, and old generations cannot transfer outstanding reads. */
    @Test
    fun retiredPostLinkReadsCannotWakeTheirSuccessors() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val original = RecordingMaintenanceMarmot()
            val replacement = RecordingMaintenanceMarmot()
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, original, listOf("alice"))
                lifecycle.reportPostLinkWork(joining = true, receiving = false)
                val beforeRemove = checkNotNull(lifecycle.postLinkRead("alice"))
                lifecycle.onAccountsChanged(emptyList())
                lifecycle.onAccountsChanged(listOf("alice"))
                beforeRemove(false, true)
                runCurrent()
                assertEquals(listOf("pause:alice"), original.calls)

                val beforeBump = checkNotNull(lifecycle.postLinkRead("alice"))
                lifecycle.onRuntimeGenerationChanged(generation = 2, runtime = original, started = true)
                beforeBump(false, true)
                runCurrent()
                assertEquals(listOf("pause:alice", "pause:alice"), original.calls)

                val beforeReplace = checkNotNull(lifecycle.postLinkRead("alice"))
                lifecycle.onRuntimeCleared(original)
                lifecycle.onRuntimeStarted(replacement, generation = 3, accounts = listOf("alice"))
                beforeReplace(false, true)
                runCurrent()
                assertEquals(listOf("pause:alice"), replacement.calls)
            }
        }

    /** The due pass waits for native resume, keeps its own account awake and releases on cancellation. */
    @Test
    fun dueOperationWaitsForItsAccountResumeAndReleasesOnCancellation() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val resumeAllowed = CompletableDeferred<Unit>()
            val marmot = RecordingMaintenanceMarmot(onResume = { resumeAllowed.await() })
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice", "bob"))
                lifecycle.setAppInForeground(false)
                runCurrent()

                val passEntered = CompletableDeferred<Unit>()
                val pass =
                    async {
                        lifecycle.withResumedAccount(marmot, "alice") {
                            passEntered.complete(Unit)
                            CompletableDeferred<Unit>().await()
                        }
                    }
                runCurrent()
                assertEquals(listOf("pause:alice", "pause:bob", "resume:alice"), marmot.calls)
                assertFalse(passEntered.isCompleted)

                resumeAllowed.complete(Unit)
                runCurrent()
                assertTrue(passEntered.isCompleted)
                assertEquals(listOf("pause:alice", "pause:bob", "resume:alice"), marmot.calls)

                // A sibling wipe advances the generation on the same engine while Alice's pass is admitted.
                lifecycle.onRuntimeGenerationChanged(generation = 2, runtime = marmot, started = true)
                runCurrent()
                assertEquals(
                    listOf("pause:alice", "pause:bob", "resume:alice", "resume:alice", "pause:bob"),
                    marmot.calls,
                )

                pass.cancelAndJoin()
                runCurrent()
                assertEquals(
                    listOf("pause:alice", "pause:bob", "resume:alice", "resume:alice", "pause:bob", "pause:alice"),
                    marmot.calls,
                )
            }
        }

    /** A failed resume skips native admission and still permits idle reconciliation. */
    @Test
    fun dueOperationIsNotAdmittedAfterResumeFailure() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot(onResume = { error("worker restarting") })
            withLifecycleScope(dispatcher) { scope ->
                val lifecycle = startedLifecycle(scope, dispatcher, marmot, listOf("alice"))
                lifecycle.setAppInForeground(false)
                runCurrent()
                val visit = async { lifecycle.withResumedAccount(marmot, "alice") { true } }
                assertNull(visit.await())
                runCurrent()
                assertEquals(listOf("pause:alice", "resume:alice", "pause:alice"), marmot.calls)
            }
        }

    /** Verifies `WhiteNoiseAppState` wires foreground, background, task removal, and wake catch-up to MDK. */
    @Test
    fun appStateWiresForegroundBackgroundTaskRemovedAndCatchUpToMaintenanceLifecycle() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val marmot = RecordingMaintenanceMarmot()
            val accounts = listOf(signedInAccount("alice", "11"), signedInAccount("bob", "22"))
            val appState =
                WhiteNoiseAppState(
                    context = RuntimeEnvironment.getApplication(),
                    draftStore = DraftStore(StateBNoDrafts),
                    accountIdHexResolver = { label -> accounts.firstOrNull { it.label == label }?.accountIdHex },
                    accounts = accounts,
                    activeAccountRef = "alice",
                    initialMarmotRuntime = AppMarmotRuntime(marmot = marmot, rootPath = "/tmp/wn-test-3580"),
                    marmotIoDispatcher = dispatcher,
                    marmotTransferDispatcher = dispatcher,
                    notificationDispatcher = dispatcher,
                )

            appState.setAppInForeground(false)
            advanceUntilIdle()
            assertEquals(listOf("pause:alice", "pause:bob"), marmot.calls.sorted())

            marmot.calls.clear()
            appState.setAppInForeground(true)
            advanceUntilIdle()
            assertEquals(listOf("resume:alice", "resume:bob"), marmot.calls.sorted())

            marmot.calls.clear()
            appState.onTaskRemoved()
            advanceUntilIdle()
            assertEquals(listOf("pause:alice", "pause:bob"), marmot.calls.sorted())

            marmot.calls.clear()
            appState.withMaintenanceWakeLease {
                advanceUntilIdle()
                assertEquals(listOf("resume:alice", "resume:bob"), marmot.calls.sorted())
                marmot.calls.clear()
            }
            advanceUntilIdle()
            assertEquals(listOf("pause:alice", "pause:bob"), marmot.calls.sorted())
        }

    /** Publishes a fresh MDK read for the fixture's active linking account. */
    private fun MarmotMaintenanceLifecycle.reportPostLinkWork(
        joining: Boolean?,
        receiving: Boolean?,
    ) {
        checkNotNull(postLinkRead("alice"))(joining, receiving)
    }

    /** Runs [block] with a supervised scope matching `WhiteNoiseAppState.notificationScope`. */
    private inline fun withLifecycleScope(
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

    /** Creates a started lifecycle fixture bound to [marmot] and [accounts]. */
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
        )

    /** Builds a signed-in local-signing account summary for lifecycle tests. */
    private fun signedInAccount(
        label: String,
        hexByte: String,
    ): AccountSummaryFfi =
        AccountSummaryFfi(
            label = label,
            accountIdHex = hexByte.repeat(32),
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )
}

/** Minimal [MarmotInterface] double recording `pauseMaintenance` and `resumeMaintenance` calls. */
private class RecordingMaintenanceMarmot(
    private val onPause: suspend (String) -> Unit = {},
    private val onResume: suspend (String) -> Unit = {},
) : MarmotInterface by unusedMaintenanceMarmot() {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Records a pause call and invokes [onPause]. */
    override suspend fun pauseMaintenance(accountRef: String) {
        calls.add("pause:$accountRef")
        onPause(accountRef)
    }

    /** Records a resume call and invokes [onResume]. */
    override suspend fun resumeMaintenance(accountRef: String) {
        calls.add("resume:$accountRef")
        onResume(accountRef)
    }
}

/** Dynamic proxy backing unused [MarmotInterface] methods in maintenance lifecycle tests. */
private fun unusedMaintenanceMarmot(): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "RecordingMaintenanceMarmot"
            "close", "destroy" -> Unit
            else -> error("unexpected native call: ${method.name}")
        }
    } as MarmotInterface
