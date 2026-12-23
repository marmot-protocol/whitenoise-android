package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentUserActionsTest {
    /** A library tap and chat tap waiting on the same admission see the same failure. */
    @Test
    fun anAwaitedRetrySharesAdmissionWithTheChatAndKeepsItsFailure() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val native = CompletableDeferred<Unit>()
            val failure = IllegalStateException("download refused")
            var reported: Throwable? = null
            assertTrue(actions.retry("file", { native.await() }, {}, { reported = it }))

            val ticket = actions.ticket()
            val waiting =
                async { runCatching { actions.retryAndAwait("file", ticket, { error("duplicate admission") }, {}) } }
            runCurrent()
            assertFalse(waiting.isCompleted)
            native.completeExceptionally(failure)

            val awaitedFailure = waiting.await().exceptionOrNull()
            assertEquals(failure.javaClass, awaitedFailure?.javaClass)
            assertEquals(failure.message, awaitedFailure?.message)
            assertEquals(failure.javaClass, reported?.javaClass)
            assertEquals(failure.message, reported?.message)
            assertTrue(actions.retryAndAwait("file", actions.ticket(), {}, {}))
        }

    /** A Cancel that supersedes a pending admission prevents any post-admission read. */
    @Test
    fun cancelDuringAnAwaitedRetryPreventsFurtherMaterialization() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val native = CompletableDeferred<Unit>()
            val ticket = actions.ticket()
            val awaiting =
                async { actions.retryAndAwait("file", ticket, { native.await() }, { error("accepted after Cancel") }) }
            runCurrent()
            actions.fence("file")
            val cancelled = actions.cancel("file", { true })
            native.complete(Unit)

            assertFalse(awaiting.await())
            assertTrue(cancelled.await())
        }

    /** A Cancel before the library tap enters the lane refuses the stale admission. */
    @Test
    fun cancelBeforeAnAwaitedRetryRefusesTheOldTicket() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val staleTicket = actions.ticket()
            var admitted = false
            actions.fence("file")
            assertTrue(actions.cancel("file", { true }).await())

            assertFalse(actions.retryAndAwait("file", staleTicket, { admitted = true }, {}))
            assertFalse("A stale tap cannot reach native admission", admitted)
            assertTrue(actions.retryAndAwait("file", actions.ticket(), {}, {}))
        }

    /** A tap queued behind native work rechecks its ticket when the preceding work finishes. */
    @Test
    fun cancelFenceWhileAnAwaitedRetryWaitsRefusesAdmission() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val nativeCancel = CompletableDeferred<Boolean>()
            val earlierCancel = actions.cancel("file", { nativeCancel.await() })
            val ticket = actions.ticket()
            var admitted = false
            val waiting = async { actions.retryAndAwait("file", ticket, { admitted = true }, {}) }
            runCurrent()
            assertFalse(waiting.isCompleted)

            actions.fence("file")
            nativeCancel.complete(true)
            assertTrue(earlierCancel.await())
            assertFalse(waiting.await())
            assertFalse("A fenced tap cannot reach native admission after waiting", admitted)
            assertTrue(actions.cancel("file", { true }).await())
        }

    /** Ten taps share one admission, while an unrelated file proceeds independently. */
    @Test
    fun repeatedTapsCoalesceWithoutBlockingAnotherFile() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            assertTrue(
                actions.retry("file", {
                    events += "admit"
                    release.await()
                }, { events += "open" }, { error("failure") }),
            )
            repeat(10) { assertFalse(actions.retry("file", { error("duplicate") }, {}, {})) }
            assertTrue(actions.retry("other", {}, { events += "other" }, {}))
            runCurrent()
            assertEquals(listOf("admit", "other"), events)
            assertEquals(setOf("file"), actions.pendingRetries.value)
            release.complete(Unit)
            runCurrent()
            assertEquals(listOf("admit", "other", "open"), events)
            assertTrue(actions.pendingRetries.value.isEmpty())
        }

    /**
     * A native admission already running is ordered before a later Cancel, so native cancellation runs after it and a
     * confirmed Cancel is never followed by the download it starts (#4901).
     */
    @Test
    fun cancelWaitsForAnAdmissionAlreadyRunning() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val owner = Job()
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val admission =
                async {
                    actions.admit("file", actions.ticket(), owner) {
                        events += "admit"
                        release.await()
                        events += "admitted"
                    }
                }
            runCurrent()
            owner.cancel()
            val cancellation =
                actions.cancel("file", {
                    events += "cancel"
                    true
                })
            runCurrent()
            assertEquals("Cancel waits for the admission", listOf("admit"), events)

            release.complete(Unit)
            admission.await()
            assertTrue(cancellation.await())
            assertEquals(listOf("admit", "admitted", "cancel"), events)
        }

    /** An admission whose owner a Cancel already stopped never reaches native code (#4901). */
    @Test
    fun anAdmissionForAStoppedOwnerNeverRuns() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val owner = Job().apply { cancel() }
            var ran = false

            val ticket = actions.ticket()
            val failure = runCatching { actions.admit("file", ticket, owner) { ran = true } }.exceptionOrNull()

            assertTrue("$failure", failure is AttachmentAdmissionCancelledException)
            assertFalse(ran)
        }

    /** An admission still waiting behind an earlier action is dropped with the Cancel that stops its owner (#4901). */
    @Test
    fun anAdmissionWaitingItsTurnIsDroppedWhenItsOwnerStops() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val owner = Job()
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            actions.retry("file", {
                events += "retry"
                release.await()
            }, {}, {})
            runCurrent()
            val ticket = actions.ticket()
            val admission = async { runCatching { actions.admit("file", ticket, owner) { events += "admit" } } }
            runCurrent()
            owner.cancel()
            actions.fence("file")
            val cancellation =
                actions.cancel("file", {
                    events += "cancel"
                    true
                })
            release.complete(Unit)

            assertTrue(cancellation.await())
            assertTrue(admission.await().exceptionOrNull() is AttachmentTransferCancelledByUserException)
            assertEquals(listOf("retry", "cancel"), events)
        }

    /**
     * Work started before a Cancel of its attachment never reaches native code, even when its admission arrives only
     * after the Cancel has finished; work started after the Cancel runs (#4901).
     */
    @Test
    fun anAdmissionTicketedBeforeACancelIsDroppedWithIt() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val before = actions.ticket()
            actions.fence("file")
            assertTrue(actions.cancel("file", { true }).await())
            var ran = false

            val dropped = runCatching { actions.admit("file", before, Job()) { ran = true } }.exceptionOrNull()
            actions.admit("file", actions.ticket(), Job()) { ran = true }

            assertTrue("$dropped", dropped is AttachmentTransferCancelledByUserException)
            assertTrue("work started after the Cancel runs", ran)
        }

    /**
     * A Cancel ticket is read without the lane's lock: an accepted Retry calls back with that lock held, and the
     * callback can reach the owner registry, which checks tickets under its own lock, so a locked read could deadlock
     * the two (#4901).
     */
    @Test
    fun aTicketIsReadWhileARetryCallbackHoldsTheLane() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            var readWhileHeld = false
            actions.retry("file", {}, {
                val read = CompletableDeferred<Boolean>()
                val reader = thread { read.complete(actions.admissible("other", actions.ticket())) }
                reader.join(READ_WAIT_MILLIS)
                readWhileHeld = read.isCompleted
            }, {})
            runCurrent()

            assertTrue("another thread reads a ticket while the callback holds the lane", readWhileHeld)
        }

    /** A Cancel queued before the retry starts skips native admission entirely. */
    @Test
    fun cancelBeforeAdmissionSkipsRetry() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val events = mutableListOf<String>()
            actions.retry("file", { error("stale admission") }, { error("stale open") }, {})
            val cancellation =
                actions.cancel("file", {
                    events += "cancel"
                    true
                }, { events += "confirmed:$it" })
            runCurrent()
            assertTrue(cancellation.await())
            assertEquals(listOf("cancel", "confirmed:true"), events)
            assertTrue(actions.pendingRetries.value.isEmpty())
        }

    /** Native admission already underway is ordered before Cancel but cannot deliver a viewer afterwards. */
    @Test
    fun cancelDuringAdmissionFencesHandoff() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            actions.retry("file", {
                events += "admit"
                release.await()
            }, { error("late open") }, {})
            runCurrent()
            actions.cancel("file", {
                events += "cancel"
                true
            }, { events += "confirmed:$it" })
            runCurrent()
            assertEquals(listOf("admit"), events)
            release.complete(Unit)
            runCurrent()
            assertEquals(listOf("admit", "cancel", "confirmed:true"), events)
        }

    /** A new retry waits for cancellation; obsolete cancellation completion cannot overwrite its state. */
    @Test
    fun retryAfterCancelKeepsCommandOrderAndLatestCallback() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            actions.cancel("file", {
                events += "cancel"
                release.await()
                true
            }, { error("stale cancel result") })
            runCurrent()
            actions.retry("file", { events += "retry" }, { events += "open" }, {})
            runCurrent()
            assertEquals(setOf("file"), actions.pendingRetries.value)
            release.complete(Unit)
            runCurrent()
            assertEquals(listOf("cancel", "retry", "open"), events)
            assertTrue(actions.pendingRetries.value.isEmpty())
        }

    /** Failure never clears suppression or opens a viewer and releases the lane for a later deliberate action. */
    @Test
    fun admissionFailureAllowsANewDeliberateRetry() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val failures = mutableListOf<String>()
            actions.retry(
                "file",
                { error("rejected") },
                { error("unexpected open") },
                { failures += it.message.orEmpty() },
            )
            runCurrent()
            assertEquals(listOf("rejected"), failures)
            assertTrue(actions.pendingRetries.value.isEmpty())
            var opened = false
            assertTrue(actions.retry("file", {}, { opened = true }, {}))
            runCurrent()
            assertTrue(opened)
        }

    /** Cancellation failure is explicit rather than being treated as a native acknowledgement. */
    @Test
    fun cancellationExceptionReportsFailure() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val results = mutableListOf<Boolean>()
            val cancellation = actions.cancel("file", { error("engine unavailable") }, results::add)
            runCurrent()
            assertFalse(cancellation.await())
            assertEquals(listOf(false), results)
        }

    /** The deadline reports unconfirmed cancellation; a later native acknowledgement is still truthful. */
    @Test
    fun cancellationDeadlineDoesNotClaimSuccess() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val release = CompletableDeferred<Unit>()
            val results = mutableListOf<Boolean>()
            actions.cancel("file", {
                release.await()
                true
            }, results::add)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(listOf(false), results)
            release.complete(Unit)
            runCurrent()
            assertEquals(listOf(false, true), results)
        }

    /** An old deadline cannot publish failure after a newer Retry has taken ownership. */
    @Test
    fun staleCancellationDeadlineDoesNotOverwriteRetry() =
        runTest {
            val actions = AttachmentUserActions(backgroundScope)
            val release = CompletableDeferred<Unit>()
            actions.cancel("file", {
                release.await()
                true
            }, { error("stale cancel callback") })
            runCurrent()
            actions.retry("file", {}, {}, {})
            advanceTimeBy(5_000)
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertTrue(actions.pendingRetries.value.isEmpty())
        }

    private companion object {
        /** Real time another thread has to read a ticket while the lane's lock is held; a locked read needs it all. */
        const val READ_WAIT_MILLIS = 1_000L
    }
}
