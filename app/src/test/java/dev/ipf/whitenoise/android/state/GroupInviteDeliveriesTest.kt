package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.InviteDeliveryProblemFfi
import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GroupInviteDeliveriesTest {
    /** Verifies every MDK delivery state maps to its UI status and typed problem without claiming receipt. */
    @Test
    fun mdkStatesMapWithoutClaimingDelivery() {
        assertEquals(InviteDeliveryStatus.QUEUED, InviteDeliveryStateFfi.Waiting.deliveryStatus())
        assertEquals(InviteDeliveryStatus.SENDING, InviteDeliveryStateFfi.Sending(null).deliveryStatus())
        assertEquals(
            InviteDeliveryStatus.DELAYED,
            InviteDeliveryStateFfi.Sending(InviteDeliveryProblemFfi.NO_INBOX_RELAYS).deliveryStatus(),
        )
        assertEquals(
            InviteDeliveryStatus.UNDELIVERABLE,
            InviteDeliveryStateFfi.Undeliverable(InviteDeliveryProblemFfi.REFUSED_BY_RELAYS).deliveryStatus(),
        )
        assertEquals(InviteDeliveryStatus.RELAY_STORED, InviteDeliveryStateFfi.RelayAccepted.deliveryStatus())
        assertNull(InviteDeliveryStateFfi.Waiting.deliveryProblem())
        assertNull(InviteDeliveryStateFfi.Sending(null).deliveryProblem())
        assertEquals(
            InviteDeliveryProblemFfi.NO_INBOX_RELAYS,
            InviteDeliveryStateFfi.Sending(InviteDeliveryProblemFfi.NO_INBOX_RELAYS).deliveryProblem(),
        )
        assertEquals(
            InviteDeliveryProblemFfi.RELAYS_UNREACHABLE,
            InviteDeliveryStateFfi.Undeliverable(InviteDeliveryProblemFfi.RELAYS_UNREACHABLE).deliveryProblem(),
        )
    }

    /** Verifies each unfinished or failed delivery record preserves its problem category on its member note. */
    @Test
    fun everyUnfinishedOrFailedStateHasANote() {
        assertEquals(InviteDeliveryNote.Queued, record(InviteDeliveryStatus.QUEUED).note())
        assertEquals(InviteDeliveryNote.Sending, record(InviteDeliveryStatus.SENDING).note())
        assertEquals(InviteDeliveryNote.Delayed(), record(InviteDeliveryStatus.DELAYED).note())
        assertEquals(
            InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.NO_INBOX_RELAYS),
            record(InviteDeliveryStatus.DELAYED, problem = InviteDeliveryProblemFfi.NO_INBOX_RELAYS).note(),
        )
        assertEquals(InviteDeliveryNote.Undeliverable(), record(InviteDeliveryStatus.UNDELIVERABLE).note())
        assertEquals(
            InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.REFUSED_BY_RELAYS),
            record(InviteDeliveryStatus.UNDELIVERABLE, problem = InviteDeliveryProblemFfi.REFUSED_BY_RELAYS).note(),
        )
        assertNull(record(InviteDeliveryStatus.CANCELLED).note())
    }

    /** Verifies Copy instructions is offered only for causes with accurate recovery steps and distinct copy. */
    @Test
    fun inboxRelayInstructionsAreOfferedOnlyForActionableRelayFailures() {
        assertEquals(
            R.string.group_invite_inbox_instructions_no_inbox_retrying,
            InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.NO_INBOX_RELAYS).inboxRelayInstructionsRes(),
        )
        assertEquals(
            R.string.group_invite_inbox_instructions_no_inbox_terminal,
            InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.NO_INBOX_RELAYS).inboxRelayInstructionsRes(),
        )
        assertEquals(
            R.string.group_invite_inbox_instructions_refused_terminal,
            InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.REFUSED_BY_RELAYS).inboxRelayInstructionsRes(),
        )
        val unoffered =
            listOf(
                InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.INBOX_LOOKUP_FAILED),
                InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.RELAYS_UNREACHABLE),
                InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.REFUSED_BY_RELAYS),
                InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.MIXED),
                InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.PROOF_OF_WORK_REQUIRED),
                InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.TOO_LARGE),
                InviteDeliveryNote.Delayed(InviteDeliveryProblemFfi.KEY_PACKAGE_RETIRED),
                InviteDeliveryNote.Delayed(null),
                InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.MIXED),
                InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.PROOF_OF_WORK_REQUIRED),
                InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.TOO_LARGE),
                InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.RELAYS_UNREACHABLE),
                InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.INBOX_LOOKUP_FAILED),
                InviteDeliveryNote.Undeliverable(InviteDeliveryProblemFfi.KEY_PACKAGE_RETIRED),
                InviteDeliveryNote.Undeliverable(null),
                InviteDeliveryNote.Queued,
                InviteDeliveryNote.Sending,
                InviteDeliveryNote.PartlyStored(1, 2),
            )
        unoffered.forEach { note ->
            assertNull("Unexpected copy action for $note", note.inboxRelayInstructionsRes())
            assertFalse("Unexpected copy flag for $note", note.offersInboxRelayInstructions)
        }
    }

    @Test
    fun relayStorageIsNotedOnlyWhileSomeDevicesLack() {
        assertEquals(
            InviteDeliveryNote.PartlyStored(stored = 1, devices = 3),
            record(InviteDeliveryStatus.RELAY_STORED, devices = 3, stored = 1).note(),
        )
        assertNull(record(InviteDeliveryStatus.RELAY_STORED, devices = 3, stored = 3).note())
        assertNull(record(InviteDeliveryStatus.RELAY_STORED, devices = 1, stored = 1).note())
        assertNull(record(InviteDeliveryStatus.RELAY_STORED, devices = 2, stored = 0).note())
    }

    @Test
    fun currentDeliveriesKeepThisGroupsUncancelledRecords() {
        val current =
            currentInviteDeliveries(
                listOf(
                    record(InviteDeliveryStatus.UNDELIVERABLE, recipient = "AA"),
                    record(InviteDeliveryStatus.QUEUED, recipient = "bb", group = "other"),
                    record(InviteDeliveryStatus.CANCELLED, recipient = "cc"),
                ),
                GROUP.uppercase(),
            )
        assertEquals(setOf("aa"), current.keys)
        assertEquals(InviteDeliveryStatus.UNDELIVERABLE, current.getValue("aa").status)
    }

    /** Verifies missing records and pending roster changes suppress stale delivery notes. */
    @Test
    fun missingRecordOrPendingRosterChangeAddsNoNote() {
        val deliveries = currentInviteDeliveries(listOf(record(InviteDeliveryStatus.DELAYED, recipient = "aa")), GROUP)
        assertEquals(InviteDeliveryNote.Delayed(), inviteDeliveryNote(deliveries, "AA", mutationPending = false))
        assertNull(inviteDeliveryNote(deliveries, "aa", mutationPending = true))
        assertNull(inviteDeliveryNote(deliveries, "bb", mutationPending = false))
    }

    @Test
    fun onlyQueuedInviteesWithoutAnyRowGetOne() {
        val deliveries =
            currentInviteDeliveries(
                listOf(
                    record(InviteDeliveryStatus.QUEUED, recipient = "aa"),
                    record(InviteDeliveryStatus.QUEUED, recipient = "bb"),
                    record(InviteDeliveryStatus.QUEUED, recipient = "cc"),
                    record(InviteDeliveryStatus.SENDING, recipient = "dd"),
                    record(InviteDeliveryStatus.UNDELIVERABLE, recipient = "ee"),
                ),
                GROUP,
            )
        assertEquals(
            listOf("cc"),
            queuedInviteesWithoutRow(deliveries, rosterIds = listOf("AA"), pendingInviteRefs = listOf("bb")),
        )
    }

    @Test
    fun refreshPublishesNothingAfterTheAccountMovesOn() =
        runBlocking {
            val owned = AtomicBoolean(true)
            val holder =
                GroupInviteDeliveries(ACCOUNT, GROUP, {
                    owned.set(false)
                    listOf(record(InviteDeliveryStatus.SENDING, recipient = "aa"))
                }) { owned.get() }
            holder.refresh()
            assertTrue(holder.deliveries.isEmpty())
        }

    @Test
    fun failedReadKeepsTheShownState() =
        runBlocking {
            var fail = false
            val holder =
                GroupInviteDeliveries(ACCOUNT, GROUP, {
                    check(!fail) { "native read failed" }
                    listOf(record(InviteDeliveryStatus.DELAYED, recipient = "aa"))
                }) { true }
            holder.refresh()
            fail = true
            holder.refresh()
            assertEquals(InviteDeliveryStatus.DELAYED, holder.deliveries.getValue("aa").status)
        }

    @Test
    fun olderReadNeverReplacesANewerOne() =
        runBlocking {
            val firstRead = CompletableDeferred<List<InviteDeliveryRecord>>()
            val reads = AtomicInteger()
            val active = AtomicInteger()
            var overlapped = false
            val holder =
                GroupInviteDeliveries(ACCOUNT, GROUP, {
                    overlapped = overlapped || active.incrementAndGet() > 1
                    try {
                        if (reads.incrementAndGet() == 1) {
                            firstRead.await()
                        } else {
                            listOf(record(InviteDeliveryStatus.SENDING, recipient = "aa"))
                        }
                    } finally {
                        active.decrementAndGet()
                    }
                }) { true }
            val older = launch(start = CoroutineStart.UNDISPATCHED) { holder.refresh() }
            val newer = launch(start = CoroutineStart.UNDISPATCHED) { holder.refresh() }
            yield()
            firstRead.complete(listOf(record(InviteDeliveryStatus.QUEUED, recipient = "aa")))
            older.join()
            newer.join()
            assertEquals(2, reads.get())
            assertFalse(overlapped)
            assertEquals(InviteDeliveryStatus.SENDING, holder.deliveries.getValue("aa").status)
        }

    @Test
    fun onlyAcceptedEventsTriggerARead() =
        runBlocking {
            val reads = AtomicInteger()
            val holder =
                GroupInviteDeliveries(ACCOUNT, GROUP, {
                    reads.incrementAndGet()
                    emptyList()
                }) { true }
            val events = ArrayDeque(listOf("other group", "this group", "other account", "this group"))
            holder.observe({ events.removeFirstOrNull() }) { it == "this group" }
            assertEquals(3, reads.get())
        }

    @Test
    fun observeTakesNoEventAfterOwnershipEnds() =
        runBlocking {
            val owned = AtomicBoolean(true)
            val holder = GroupInviteDeliveries(ACCOUNT, GROUP, { emptyList() }) { owned.get() }
            val events = ArrayDeque(listOf("this group", "this group"))
            holder.observe({
                owned.set(false)
                events.removeFirstOrNull()
            }) { true }
            assertEquals(listOf("this group"), events.toList())
        }

    /** A member removed after the records were read keeps no Waiting row from that older read. */
    @Test
    fun aWaitingRecordReadWhileTheRecipientWasRosteredAddsNoRowAfterTheirRemoval() =
        runBlocking {
            var roster = listOf("AA")
            val holder =
                GroupInviteDeliveries(
                    ACCOUNT,
                    GROUP,
                    { listOf(record(InviteDeliveryStatus.QUEUED, recipient = "aa")) },
                    { roster },
                ) { true }
            holder.refresh()
            roster = emptyList()
            assertTrue(queuedInviteesWithoutRow(holder.deliveries, roster + holder.rosterAtRead, emptyList()).isEmpty())
            holder.refresh()
            assertEquals(
                listOf("aa"),
                queuedInviteesWithoutRow(holder.deliveries, roster + holder.rosterAtRead, emptyList()),
            )
        }

    @Test
    fun reconcileRecoversALostEventAndAFailedRead() =
        runTest {
            val reads = AtomicInteger()
            val holder =
                GroupInviteDeliveries(ACCOUNT, GROUP, {
                    when (reads.incrementAndGet()) {
                        1 -> listOf(record(InviteDeliveryStatus.SENDING))
                        2 -> error("native read failed")
                        else -> listOf(record(InviteDeliveryStatus.RELAY_STORED, stored = 1))
                    }
                }) { true }
            // As on screen: the stream stays open but never delivers the terminal event, beside the slow re-read.
            val screen =
                launch {
                    coroutineScope {
                        launch { holder.reconcile(INTERVAL_MS) }
                        holder.observe<String>({ awaitCancellation() }) { true }
                    }
                }
            runCurrent()
            assertEquals(InviteDeliveryStatus.SENDING, holder.deliveries.getValue("aa").status)
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            assertEquals(2, reads.get())
            assertEquals(InviteDeliveryStatus.SENDING, holder.deliveries.getValue("aa").status)
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            assertEquals(3, reads.get())
            assertEquals(InviteDeliveryStatus.RELAY_STORED, holder.deliveries.getValue("aa").status)
            assertNull(holder.deliveries.getValue("aa").note())
            screen.cancel()
            advanceTimeBy(INTERVAL_MS * 10)
            assertEquals(3, reads.get())
        }

    @Test
    fun reconcileStopsOnceTheScreenLosesOwnership() =
        runTest {
            val owned = AtomicBoolean(true)
            val reads = AtomicInteger()
            val holder =
                GroupInviteDeliveries(ACCOUNT, GROUP, {
                    reads.incrementAndGet()
                    listOf(record(InviteDeliveryStatus.SENDING))
                }) { owned.get() }
            val loop = launch { holder.reconcile(INTERVAL_MS) }
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            assertEquals(1, reads.get())
            owned.set(false)
            advanceTimeBy(INTERVAL_MS * 10)
            runCurrent()
            assertEquals(1, reads.get())
            assertTrue(loop.isCompleted)
        }

    /** Builds a test delivery record with optional multi-device counts and typed delivery problem. */
    private fun record(
        status: InviteDeliveryStatus,
        recipient: String = "aa",
        group: String = GROUP,
        devices: Int = 1,
        stored: Int = 0,
        problem: InviteDeliveryProblemFfi? = null,
    ) = InviteDeliveryRecord(group, recipient, status, devices, stored, problem)

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "0a1b"
        const val INTERVAL_MS = 30_000L
    }
}
