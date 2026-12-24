package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.AccountRelayListsFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises suspended operations rather than relying on disabled buttons to serialize native relay writes. */
@OptIn(ExperimentalCoroutinesApi::class)
class RelayOperationStateTest {
    /** A cancelled Chats lookup releases the gate without overlapping a list edit. */
    @Test fun cancelledReadLetsAnEditStart() =
        runTest {
            val state = RelayOperationState()
            val pending = CompletableDeferred<Unit>()
            val reading = launch { state.readIfIdle { pending.await() } }
            runCurrent()
            assertTrue(state.busy)
            val launcher: (suspend () -> Unit) -> Unit = { block -> launch { block() } }
            var edits = 0
            state.launch(launcher) { edits++ }
            runCurrent()
            assertEquals(0, edits)
            reading.cancel()
            reading.join()
            assertFalse(state.busy)
            state.launch(launcher) { edits++ }
            runCurrent()
            assertEquals(1, edits)
        }

    /** Role changes tapped while another publishes wait their turn, each starting from the list before it. */
    @Test fun pendingPublicationQueuesRoleChangesAndRejectsOtherEdits() =
        runTest {
            val state = RelayOperationState()
            val session = loadedSession()
            val replies = List(2) { CompletableDeferred<Unit>() }
            val writes = mutableListOf<List<String>>()
            val launcher: (suspend () -> Unit) -> Unit = { block -> launch { block() } }

            /** Queues one Inbox change whose native write waits for the next reply. */
            fun queue(edit: RelayRoleEdit) =
                session.enqueue(listOf(edit), state, launcher, { true }) { change, confirmed ->
                    replies[writes.size].also { writes += confirmed.relaysFor(change.role.kind) }.await()
                    confirmed.withInbox(change)
                }
            assertTrue(queue(RelayRoleEdit(AccountRelayRole.Inbox, A, present = false)))
            // This request arrives before even the first coroutine has started.
            assertTrue(queue(RelayRoleEdit(AccountRelayRole.Inbox, C, present = true)))
            var others = 0
            state.launch(launcher) { others++ }
            runCurrent()
            assertEquals(listOf(listOf(A, B)), writes)
            assertEquals(listOf(B, C), session.projected?.inbox?.relays)
            assertEquals(listOf(A, B), session.confirmed?.inbox?.relays)
            assertEquals(setOf(AccountRelayRole.Inbox), session.pendingRoles(C))
            replies[0].complete(Unit)
            runCurrent()
            assertEquals(listOf(listOf(A, B), listOf(B)), writes)
            replies[1].complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(B, C), session.confirmed?.inbox?.relays)
            assertFalse(state.busy || session.editing)
            assertEquals(0, others)
        }

    /** A failed change leaves the queue alone: its switch returns and the next change still publishes. */
    @Test fun failedRoleChangeRollsBackAlone() =
        runTest {
            val session = loadedSession()
            val edits = listOf(A to false, C to true).map { RelayRoleEdit(AccountRelayRole.Inbox, it.first, it.second) }
            session.enqueue(edits, RelayOperationState(), { launch { it() } }, { true }) { change, confirmed ->
                if (change.present) confirmed.withInbox(change) else null
            }
            assertEquals(listOf(B, C), session.projected?.inbox?.relays)
            advanceUntilIdle()
            assertEquals(listOf(A, B, C), session.projected?.inbox?.relays)
        }

    /** No role change is accepted before the lists load, or while a refresh or another edit holds the gate. */
    @Test fun roleChangesNeedLoadedListsAndTheGate() =
        runTest {
            val state = RelayOperationState()
            val edits = listOf(RelayRoleEdit(AccountRelayRole.Inbox, A, present = false))
            val launcher: (suspend () -> Unit) -> Unit = { block -> launch { block() } }

            /** Offers the change to [session] and fails the test if it is published. */
            fun offer(session: RelayListSession): Boolean =
                session.enqueue(
                    edits = edits,
                    operations = state,
                    launcher = launcher,
                    mayPublish = { true },
                ) { _, _ -> error("Not published") }
            assertFalse(offer(RelayListSession(null)))
            assertFalse(state.busy)
            state.launch(launcher) { CompletableDeferred<Unit>().await() }
            val loaded = loadedSession()
            assertFalse(offer(loaded))
            assertFalse(loaded.editing)
            coroutineContext.cancelChildren()
        }

    /** Once changes may no longer publish, the running one is the last: nothing still waiting is published. */
    @Test fun waitingRoleChangesEndWhenTheyMayNoLongerPublish() =
        runTest {
            val state = RelayOperationState()
            val session = loadedSession()
            val reply = CompletableDeferred<Unit>()
            var signedIn = true
            var writes = 0
            val edits = listOf(A, B).map { RelayRoleEdit(AccountRelayRole.Inbox, it, present = false) }
            session.enqueue(edits, state, { launch { it() } }, { signedIn }) { _, confirmed ->
                writes++
                reply.await()
                confirmed
            }
            runCurrent()
            signedIn = false
            reply.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, writes)
            assertFalse(state.busy || session.editing)
        }

    /** Each change answers the page that queued it, also one that joined a queue another page started. */
    @Test fun everyRoleChangeReportsToItsOwnCaller() =
        runTest {
            val state = RelayOperationState()
            val session = loadedSession()
            val answers = mutableListOf<Pair<String, String>>()

            /** Queues the removal of [url] for the page called [caller]. */
            fun queue(
                caller: String,
                url: String,
            ) = session.enqueue(
                listOf(RelayRoleEdit(AccountRelayRole.Inbox, url, present = false)),
                state,
                { launch { it() } },
                { true },
            ) { edit, _ ->
                answers += caller to edit.url
                null
            }
            assertTrue(queue("closed", A))
            assertTrue(queue("open", B))
            advanceUntilIdle()
            assertEquals(listOf("closed" to A, "open" to B), answers)
        }

    /** Claiming publication prevents add and restore until its deferred native work finishes. */
    @Test fun pendingPublicationRejectsConcurrentEdits() =
        runTest {
            val state = RelayOperationState()
            val completion = CompletableDeferred<Unit>()
            val writes = mutableListOf<String>()
            val launcher: (suspend () -> Unit) -> Unit = { block -> launch { block() } }
            state.launch(launcher) {
                writes += "publish"
                completion.await()
            }
            assertTrue(state.busy)
            // This request arrives before even the first coroutine has started.
            state.launch(launcher) { writes += "add" }
            runCurrent()
            state.launch(launcher) { writes += "restore" }
            runCurrent()
            assertEquals(listOf("publish"), writes)
            completion.complete(Unit)
            advanceUntilIdle()
            assertFalse(state.busy)
            state.launch(launcher) { writes += "add-after-completion" }
            advanceUntilIdle()
            assertEquals(listOf("publish", "add-after-completion"), writes)
        }

    /** A cancelled in-flight operation releases the gate so a later explicit retry can run. */
    @Test fun cancellationReleasesTheOperation() =
        runTest {
            val state = RelayOperationState()
            var job: Job? = null
            val launcher: (suspend () -> Unit) -> Unit = { block -> job = launch { block() } }
            state.launch(launcher) { CompletableDeferred<Unit>().await() }
            runCurrent()
            job?.cancel()
            advanceUntilIdle()
            assertFalse(state.busy)
            var retried = false
            state.launch(launcher) { retried = true }
            advanceUntilIdle()
            assertTrue(retried)
        }

    /** A native failure propagates without leaving the UI permanently busy. */
    @Test fun operationFailureReleasesTheGate() =
        runTest {
            val state = RelayOperationState()
            var failure: Throwable? = null
            val launcher: (suspend () -> Unit) -> Unit = { block ->
                launch { failure = runCatching { block() }.exceptionOrNull() }
            }
            state.launch(launcher) { error("native relay failure") }
            advanceUntilIdle()
            assertEquals("native relay failure", failure?.message)
            assertFalse(state.busy)
        }

    /** A failed launcher does not strand a claim before the operation has even started. */
    @Test fun launchFailureReleasesTheGate() {
        val state = RelayOperationState()
        val result = runCatching { state.launch(launcher = { error("launch failed") }) {} }
        assertEquals("launch failed", result.exceptionOrNull()?.message)
        assertFalse(state.busy)
    }

    /** A session whose Inbox list holds two relays. */
    private fun loadedSession() =
        RelayListSession(null).apply {
            confirmed = relayLists(nip65 = listOf(A, B), inbox = listOf(A, B))
        }

    /** The lists after [edit] was published to Inbox. */
    private fun AccountRelayListsFfi.withInbox(edit: RelayRoleEdit) =
        copy(inbox = inbox.copy(relays = if (edit.present) inbox.relays + edit.url else inbox.relays - edit.url))

    private companion object {
        const val A = "wss://a.example.com"
        const val B = "wss://b.example.com"
        const val C = "wss://c.example.com"
    }
}
