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
        const val READ_WAIT_MILLIS = 1_000L
    }
}
