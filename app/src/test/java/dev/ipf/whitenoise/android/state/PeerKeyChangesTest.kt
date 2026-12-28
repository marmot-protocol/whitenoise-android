package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.net.SocketTimeoutException

/** Deterministic key observations for owner and trust-boundary tests. */
internal fun observedPeerKey() =
    PeerPqKeyAlertFfi(
        accountIdHex = "a".repeat(64),
        observedPqKeyHashHex = "b".repeat(64),
        pinnedPqKeyHashHex = "c".repeat(64),
        groupIdHex = "d".repeat(64),
        leafIndex = 1u,
        source = PeerPqKeyAlertSourceFfi.COMMIT,
        firstSeenAt = 10uL,
    )

/** Exercise the same selection and write fence used by profiles and conversations. */
class PeerKeyChangesTest {
    private val change = observedPeerKey()
    private val invitation = change.copy(source = PeerPqKeyAlertSourceFfi.WELCOME, groupIdHex = "e".repeat(64))
    private val notice = PeerKeyNotice(change, false)

    /** A held invite must remain reachable even through a profile or an unrelated earlier observation. */
    @Test
    fun respectsScopesAndProtectsWelcome() {
        val alerts = listOf(change, invitation)
        assertEquals(PeerKeyNotice(invitation, true), alerts.noticeFor(null, change.accountIdHex))
        assertEquals(PeerKeyNotice(change, true), alerts.noticeFor(change.groupIdHex, null))
        assertNull(alerts.noticeFor("another group", change.accountIdHex))
        assertNull(alerts.noticeFor(null, "another person"))
    }

    /** A KeyPackage is used only to invite, so its alert belongs to the contact and never to a chat with them. */
    @Test
    fun invitationOnlyAlertStaysOnTheContactProfile() {
        val inviteOnly = change.copy(source = PeerPqKeyAlertSourceFfi.KEY_PACKAGE, groupIdHex = null)
        val peer = change.accountIdHex
        assertNull(listOf(inviteOnly).noticeFor("dm", peer))
        assertEquals(PeerKeyNotice(inviteOnly, true), listOf(inviteOnly).noticeFor(null, peer))
        for (inChat in listOf(change, change.copy(source = PeerPqKeyAlertSourceFfi.WELCOME))) {
            assertEquals(inChat, listOf(inviteOnly, inChat).noticeFor(change.groupIdHex, peer)?.alert)
        }
    }

    /** MDK hides a peer/hash across all routes, including KeyPackages and re-reported Welcome leaves. */
    @Test
    fun onlyJoinedCommitAlertsMayBeDismissed() =
        runTest {
            val direct = change.copy(source = PeerPqKeyAlertSourceFfi.KEY_PACKAGE, groupIdHex = null)
            val alerts = listOf(change, direct)
            assertEquals(PeerKeyNotice(change, true), alerts.noticeFor(null, direct.accountIdHex))
            assertEquals(PeerKeyNotice(change, true), alerts.reviewableNotice(change.groupIdHex, null) { true })
            val unavailable = listOf(change).reviewableNotice(change.groupIdHex, null) { false }
            assertEquals(PeerKeyNotice(change, true), unavailable)
            var writes = 0
            val hidden =
                notice.decide(PeerKeyDecision.DISMISS, { true }, { listOf(change) }, { true }) { _, _ ->
                    writes++
                }
            assertTrue(hidden)
            assertEquals(1, writes)
        }

    /** A transient roster failure on the second lookup must preserve the prompt on every route. */
    @Test
    fun unavailableGroupPreventsHidingEvenAtConfirmation() =
        runTest {
            val current = listOf(change)
            val unreadable: suspend (String) -> Boolean = { error("unavailable group") }
            val presentation = current.reviewableNotice(change.groupIdHex, null, unreadable)
            assertEquals(PeerKeyNotice(change, true), presentation)
            val saved =
                notice.decide(PeerKeyDecision.DISMISS, { true }, { current }, unreadable) { _, _ ->
                    error("dismissal escaped")
                }
            assertFalse(saved)
        }

    /** A changed owner or a different observation during the read must never invoke a write. */
    @Test
    fun dialogCannotApproveAnObsoleteKey() =
        runTest {
            var owns = true
            val fail: suspend (String, String?) -> Unit = { _, _ -> error("stale decision escaped") }
            val replaced = change.copy(observedPqKeyHashHex = null)
            assertFalse(notice.decide(PeerKeyDecision.CONFIRM, { owns }, { listOf(replaced) }, write = fail))
            assertFalse(notice.decide(PeerKeyDecision.DISMISS, { owns }, { listOf(change, invitation) }, write = fail))
            assertFalse(
                notice.decide(PeerKeyDecision.CONFIRM, { owns }, {
                    owns = false
                    listOf(change)
                }, write = fail),
            )
            assertFalse(notice.decide(PeerKeyDecision.CONFIRM, { owns }, { error("wrong account") }, write = fail))
        }

    /** Null explicitly identifies loss of a proof. Never substitute the previously pinned hash. */
    @Test
    fun approvalUsesOnlyTheExactObservation() =
        runTest {
            val writes = mutableListOf<Pair<String, String?>>()
            for (alert in listOf(change, change.copy(observedPqKeyHashHex = null))) {
                val observation = PeerKeyNotice(alert, false)
                val accepted =
                    observation.decide(PeerKeyDecision.CONFIRM, { true }, { listOf(alert) }) { peer, hash ->
                        writes += peer to hash
                    }
                assertTrue(accepted)
            }
            val peer = change.accountIdHex
            assertEquals(listOf(peer to change.observedPqKeyHashHex, peer to null), writes)
        }

    /** A missing native runtime returns Unavailable without reading or delaying. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesReturnUnavailableWithoutReadingWhenRuntimeIsNotReady() =
        runTest {
            var attempts = 0
            val result =
                readPeerKeysWithRetry(runtimeReady = { false }) {
                    attempts++
                    listOf(change)
                }
            assertEquals(PeerKeyReadResult.Unavailable, result)
            assertEquals(0, attempts)
            assertEquals(0L, currentTime)
        }

    /** Transient native worker failures recover automatically across bounded exponential backoff. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesRecoverFromTransientFailureWithExponentialBackoff() =
        runTest {
            var attempts = 0
            val result =
                readPeerKeysWithRetry(runtimeReady = { true }) {
                    attempts++
                    if (attempts < PEER_KEY_READ_ATTEMPTS) throw MarmotKitException.AccountWorkerResponseTimedOut()
                    listOf(change)
                }
            assertEquals(PeerKeyReadResult.Success(listOf(change)), result)
            assertEquals(PEER_KEY_READ_ATTEMPTS, attempts)
            assertEquals(PEER_KEY_READ_FIRST_DELAY_MS * 3, currentTime)
        }

    /** Persistent transient failures stop after the bounded retry budget without an extra trailing wait. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesExhaustBoundedAttemptsAndFailWithoutTrailingDelay() =
        runTest {
            var attempts = 0
            val result =
                readPeerKeysWithRetry<List<PeerPqKeyAlertFfi>>(runtimeReady = { true }) {
                    attempts++
                    throw MarmotKitException.AccountWorkerBusy()
                }
            assertEquals(PeerKeyReadResult.Failed, result)
            assertEquals(PEER_KEY_READ_ATTEMPTS, attempts)
            assertEquals(PEER_KEY_READ_FIRST_DELAY_MS * 3, currentTime)
        }

    /** Permanent failures settle in one attempt without backoff, and JVM Errors propagate immediately. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesDoNotRetryPermanentFailuresAndPropagateJvmErrors() =
        runTest {
            var permanentAttempts = 0
            val unknown =
                readPeerKeysWithRetry<List<PeerPqKeyAlertFfi>>(runtimeReady = { true }) {
                    permanentAttempts++
                    throw MarmotKitException.UnknownAccount("account")
                }
            assertEquals(PeerKeyReadResult.Failed, unknown)
            assertEquals(1, permanentAttempts)
            assertEquals(0L, currentTime)

            var illegalAttempts = 0
            val illegal =
                readPeerKeysWithRetry<List<PeerPqKeyAlertFfi>>(runtimeReady = { true }) {
                    illegalAttempts++
                    error("non-transient bug")
                }
            assertEquals(PeerKeyReadResult.Failed, illegal)
            assertEquals(1, illegalAttempts)
            assertEquals(0L, currentTime)

            var errorAttempts = 0
            val caught =
                runCatching {
                    readPeerKeysWithRetry<Unit>(runtimeReady = { true }) {
                        errorAttempts++
                        throw AssertionError("fatal jvm error")
                    }
                }.exceptionOrNull()
            assertTrue("Expected AssertionError, got $caught", caught is AssertionError)
            assertEquals(1, errorAttempts)
        }

    /** Runtime teardown or owner change during a succeeding read returns Unavailable instead of stale Success. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesReturnUnavailableWhenRuntimeClearsDuringSucceedingRead() =
        runTest {
            var ready = true
            var attempts = 0
            val result =
                readPeerKeysWithRetry(runtimeReady = { ready }) {
                    attempts++
                    ready = false
                    listOf(change)
                }
            assertEquals(PeerKeyReadResult.Unavailable, result)
            assertEquals(1, attempts)
            assertEquals(0L, currentTime)
        }

    /** Teardown mid-read or during retry backoff reports Unavailable instead of sticking on Failed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesReturnUnavailableWhenRuntimeClearsMidReadOrDuringBackoff() =
        runTest {
            var ready = true
            var midReadAttempts = 0
            val midRead =
                readPeerKeysWithRetry<List<PeerPqKeyAlertFfi>>(runtimeReady = { ready }) {
                    midReadAttempts++
                    ready = false
                    throw MarmotKitException.AccountWorkerBusy()
                }
            assertEquals(PeerKeyReadResult.Unavailable, midRead)
            assertEquals(1, midReadAttempts)
            assertEquals(0L, currentTime)

            var backoffReady = true
            var backoffAttempts = 0
            val duringBackoff =
                readPeerKeysWithRetry<List<PeerPqKeyAlertFfi>>(
                    runtimeReady = {
                        val current = backoffReady
                        if (backoffAttempts == 1) backoffReady = false
                        current
                    },
                ) {
                    backoffAttempts++
                    throw MarmotKitException.AccountWorkerBusy()
                }
            assertEquals(PeerKeyReadResult.Unavailable, duringBackoff)
            assertEquals(1, backoffAttempts)
        }

    /** Concurrent observers share one read; cancelling one keeps the sibling alive, cancelling all cancels work. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readAlertsCoalescesObserversAndCancelsOnlyWhenLastWaiterLeaves() =
        runTest {
            val changes = PeerKeyChanges()
            val owner = PeerKeyOwner("acct", "a".repeat(64), generation = 1)
            val gate = CompletableDeferred<Unit>()
            var reads = 0
            val first =
                async {
                    changes.readAlerts(owner, revision = 0L, runtimeReady = { true }) {
                        reads++
                        gate.await()
                        PeerKeyReadResult.Success(listOf(change))
                    }
                }
            val second =
                async {
                    changes.readAlerts(owner, revision = 0L, runtimeReady = { true }) {
                        reads++
                        PeerKeyReadResult.Success(emptyList())
                    }
                }
            advanceUntilIdle()
            assertEquals(1, reads)
            first.cancel()
            advanceUntilIdle()
            gate.complete(Unit)
            assertEquals(PeerKeyReadResult.Success(listOf(change)), second.await())
            assertEquals(1, reads)

            changes.invalidate()
            val cancelGate = CompletableDeferred<Unit>()
            var cancelled = false
            val solo =
                async {
                    changes.readAlerts(owner, revision = 1L, runtimeReady = { true }) {
                        try {
                            cancelGate.await()
                        } finally {
                            cancelled = true
                        }
                        PeerKeyReadResult.Success(emptyList())
                    }
                }
            advanceUntilIdle()
            solo.cancel()
            advanceUntilIdle()
            assertTrue("Cancelling the only waiter must cancel the shared read", cancelled)
        }

    /** Coroutine cancellation must propagate immediately instead of retrying or returning Failed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesPropagateCancellationImmediately() =
        runTest {
            var attempts = 0
            val caught =
                runCatching {
                    readPeerKeysWithRetry<Unit>(runtimeReady = { true }) {
                        attempts++
                        delay(1L)
                        throw CancellationException("route closed")
                    }
                }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
            assertEquals(1, attempts)
        }

    /** Permanent IOException subclasses fail in one attempt, transient timeouts retry, and joined Errors propagate. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readRetriesNarrowIoExceptionsAndPropagateJoinedGroupErrors() =
        runTest {
            var permanentIoAttempts = 0
            val permanent =
                readPeerKeysWithRetry<List<PeerPqKeyAlertFfi>>(runtimeReady = { true }) {
                    permanentIoAttempts++
                    throw FileNotFoundException("missing db")
                }
            assertEquals(PeerKeyReadResult.Failed, permanent)
            assertEquals(1, permanentIoAttempts)
            assertEquals(0L, currentTime)

            var timeoutAttempts = 0
            val recovered =
                readPeerKeysWithRetry(runtimeReady = { true }) {
                    timeoutAttempts++
                    if (timeoutAttempts == 1) throw SocketTimeoutException("worker timeout")
                    listOf(change)
                }
            assertEquals(PeerKeyReadResult.Success(listOf(change)), recovered)
            assertEquals(2, timeoutAttempts)
            assertEquals(PEER_KEY_READ_FIRST_DELAY_MS, currentTime)

            val joinedError =
                runCatching {
                    listOf(change).reviewableNotice(change.groupIdHex, null) {
                        throw AssertionError("fatal groupDetails error")
                    }
                }.exceptionOrNull()
            assertTrue("Expected AssertionError, got $joinedError", joinedError is AssertionError)
        }

    /** Settled Failed/Success flights are never cached; invalidate cancels unsettled reads; dead callers abort. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readAlertsNeverCachesSettledOutcomesAndCancelsOnInvalidate() =
        runTest {
            val changes = PeerKeyChanges()
            val owner = PeerKeyOwner("acct", "a".repeat(64), generation = 1)
            var reads = 0
            val failed =
                changes.readAlerts(owner, revision = 0L, runtimeReady = { true }) {
                    reads++
                    PeerKeyReadResult.Failed
                }
            assertEquals(PeerKeyReadResult.Failed, failed)
            val recovered =
                changes.readAlerts(owner, revision = 0L, runtimeReady = { true }) {
                    reads++
                    PeerKeyReadResult.Success(listOf(change))
                }
            assertEquals(PeerKeyReadResult.Success(listOf(change)), recovered)
            val refreshed =
                changes.readAlerts(owner, revision = 0L, runtimeReady = { true }) {
                    reads++
                    PeerKeyReadResult.Success(emptyList())
                }
            assertEquals(PeerKeyReadResult.Success(emptyList<PeerPqKeyAlertFfi>()), refreshed)
            assertEquals(3, reads)

            val gate = CompletableDeferred<Unit>()
            var supersededCancelled = false
            val inFlight =
                async {
                    changes.readAlerts(owner, revision = 0L, runtimeReady = { true }) {
                        try {
                            gate.await()
                        } finally {
                            supersededCancelled = true
                        }
                        PeerKeyReadResult.Success(emptyList())
                    }
                }
            advanceUntilIdle()
            changes.invalidate()
            advanceUntilIdle()
            assertTrue("invalidate() must cancel unsettled shared reads", supersededCancelled)
            assertEquals(PeerKeyReadResult.Unavailable, inFlight.await())

            var cancelledCallerLoads = 0
            var callerFailure: Throwable? = null
            launch(start = CoroutineStart.UNDISPATCHED) {
                cancel("already cancelled before entering readAlerts")
                callerFailure =
                    runCatching {
                        changes.readAlerts(owner, revision = 1L, runtimeReady = { true }) {
                            cancelledCallerLoads++
                            PeerKeyReadResult.Success(emptyList())
                        }
                    }.exceptionOrNull()
            }.join()
            assertTrue(
                "Already-cancelled caller must throw CancellationException",
                callerFailure is CancellationException,
            )
            assertEquals(0, cancelledCallerLoads)
        }

    /** Pre-start invalidate settles paused waiters as Unavailable and never publishes stale Success after race. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun invalidateBeforeWorkerStartOrDuringSuccessYieldsUnavailableWithoutHanging() =
        runTest {
            val changes = PeerKeyChanges()
            val owner = PeerKeyOwner("acct", "a".repeat(64), generation = 1)
            val paused = StandardTestDispatcher(testScheduler)
            var preStartLoads = 0
            val preStartWaiter =
                async(paused, start = CoroutineStart.UNDISPATCHED) {
                    changes.readAlerts(owner, revision = 0L, runtimeReady = { true }) {
                        preStartLoads++
                        PeerKeyReadResult.Success(listOf(change))
                    }
                }
            // Invalidate before the queued shared worker coroutine has even started executing.
            changes.invalidate()
            advanceUntilIdle()
            assertEquals(PeerKeyReadResult.Unavailable, preStartWaiter.await())
            assertEquals(0, preStartLoads)

            // Invalidate right before load() returns Success so stale Success can never reach the superseded waiter.
            val racingWaiter =
                async {
                    changes.readAlerts(owner, revision = 1L, runtimeReady = { true }) {
                        changes.invalidate()
                        PeerKeyReadResult.Success(listOf(change))
                    }
                }
            advanceUntilIdle()
            assertEquals(PeerKeyReadResult.Unavailable, racingWaiter.await())

            // Invalidate after worker completes Success([]) but before a queued waiter resumes from await().
            val completionGate = CompletableDeferred<Unit>()
            val starter =
                async(UnconfinedTestDispatcher(testScheduler)) {
                    changes.readAlerts(owner, revision = 2L, runtimeReady = { true }) {
                        completionGate.await()
                        PeerKeyReadResult.Success(emptyList())
                    }
                }
            val queuedWaiter =
                async(StandardTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                    changes.readAlerts(owner, revision = 2L, runtimeReady = { true }) {
                        error("queued waiter must share the starter flight")
                    }
                }
            // Complete the shared worker on the unconfined dispatcher while queuedWaiter's resume remains queued.
            completionGate.complete(Unit)
            assertTrue("Shared starter must settle Success before invalidation", starter.isCompleted)
            assertEquals(PeerKeyReadResult.Success(emptyList<PeerPqKeyAlertFfi>()), starter.await())
            assertFalse("Queued waiter must still be pending resume before invalidation", queuedWaiter.isCompleted)
            changes.invalidate()
            advanceUntilIdle()
            assertEquals(
                "Waiter resuming after post-completion invalidate() must receive Unavailable, not stale Success",
                PeerKeyReadResult.Unavailable,
                queuedWaiter.await(),
            )
        }
}
