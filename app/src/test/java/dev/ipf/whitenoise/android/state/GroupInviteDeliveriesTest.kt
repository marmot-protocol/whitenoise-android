package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.InviteDeliveryStateFfi
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus.CANCELLED
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus.DELAYED
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus.QUEUED
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus.RELAY_STORED
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus.SENDING
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus.UNDELIVERABLE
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
    @Test
    fun mdkStatesMapWithoutClaimingDelivery() {
        assertEquals(QUEUED, InviteDeliveryStateFfi.Waiting.deliveryStatus())
        assertEquals(SENDING, InviteDeliveryStateFfi.Sending(null).deliveryStatus())
        assertEquals(RELAY_STORED, InviteDeliveryStateFfi.RelayAccepted.deliveryStatus())
    }

    @Test
    fun everyUnfinishedOrFailedStateHasANote() {
        assertEquals(InviteDeliveryNote.Queued, record(QUEUED).note())
        assertEquals(InviteDeliveryNote.Sending, record(SENDING).note())
        assertEquals(InviteDeliveryNote.Delayed, record(DELAYED).note())
        assertEquals(InviteDeliveryNote.Undeliverable, record(UNDELIVERABLE).note())
        assertNull(record(CANCELLED).note())
    }

    @Test
    fun relayStorageIsNotedOnlyWhileSomeDevicesLack() {
        assertEquals(InviteDeliveryNote.PartlyStored(1, 3), record(RELAY_STORED, devices = 3, stored = 1).note())
        assertNull(record(RELAY_STORED, devices = 3, stored = 3).note())
        assertNull(record(RELAY_STORED, devices = 1, stored = 1).note())
        assertNull(record(RELAY_STORED, devices = 2, stored = 0).note())
    }

    @Test
    fun currentDeliveriesKeepThisGroupsUncancelledRecords() {
        val current =
            currentInviteDeliveries(
                listOf(record(UNDELIVERABLE, "AA"), record(QUEUED, "bb", group = "other"), record(CANCELLED, "cc")),
                GROUP.uppercase(),
            )
        assertEquals(setOf("aa"), current.keys)
        assertEquals(UNDELIVERABLE, current.getValue("aa").status)
    }

    @Test
    fun missingRecordOrPendingRosterChangeAddsNoNote() {
        val deliveries = currentInviteDeliveries(listOf(record(DELAYED, "aa")), GROUP)
        assertEquals(InviteDeliveryNote.Delayed, inviteDeliveryNote(deliveries, "AA", mutationPending = false))
        assertNull(inviteDeliveryNote(deliveries, "aa", mutationPending = true))
        assertNull(inviteDeliveryNote(deliveries, "bb", mutationPending = false))
    }

    @Test
    fun onlyQueuedInviteesWithoutAnyRowGetOne() {
        val deliveries =
            currentInviteDeliveries(
                listOf(
                    record(QUEUED, "aa"),
                    record(QUEUED, "bb"),
                    record(QUEUED, "cc"),
                    record(SENDING, "dd"),
                    record(UNDELIVERABLE, "ee"),
                ),
                GROUP,
            )
        assertEquals(listOf("cc"), queuedInviteesWithoutRow(deliveries, listOf("AA"), listOf("bb")))
    }

    @Test
    fun refreshPublishesNothingAfterTheAccountMovesOn() =
        runBlocking {
            val owned = AtomicBoolean(true)
            val holder =
                deliveries({
                    owned.set(false)
                    listOf(record(SENDING))
                }) { owned.get() }
            holder.refresh()
            assertTrue(holder.deliveries.isEmpty())
        }

    @Test
    fun failedReadKeepsTheShownState() =
        runBlocking {
            var fail = false
            val holder =
                deliveries({
                    check(!fail) { "native read failed" }
                    listOf(record(DELAYED))
                })
            holder.refresh()
            fail = true
            holder.refresh()
            assertEquals(DELAYED, holder.deliveries.getValue("aa").status)
        }

    @Test
    fun olderReadNeverReplacesANewerOne() =
        runBlocking {
            val firstRead = CompletableDeferred<List<InviteDeliveryRecord>>()
            val reads = AtomicInteger()
            val active = AtomicInteger()
            var overlapped = false
            val holder =
                deliveries({
                    overlapped = overlapped || active.incrementAndGet() > 1
                    try {
                        if (reads.incrementAndGet() == 1) firstRead.await() else listOf(record(SENDING))
                    } finally {
                        active.decrementAndGet()
                    }
                })
            val older = launch(start = CoroutineStart.UNDISPATCHED) { holder.refresh() }
            val newer = launch(start = CoroutineStart.UNDISPATCHED) { holder.refresh() }
            yield()
            firstRead.complete(listOf(record(QUEUED)))
            older.join()
            newer.join()
            assertEquals(2, reads.get())
            assertFalse(overlapped)
            assertEquals(SENDING, holder.deliveries.getValue("aa").status)
        }

    @Test
    fun onlyAcceptedEventsTriggerARead() =
        runBlocking {
            val reads = AtomicInteger()
            val holder =
                deliveries({
                    reads.incrementAndGet()
                    emptyList()
                })
            val events = ArrayDeque(listOf("other group", "this group", "other account", "this group"))
            holder.observe({ events.removeFirstOrNull() }) { it == "this group" }
            assertEquals(3, reads.get())
        }

    @Test
    fun observeTakesNoEventAfterOwnershipEnds() =
        runBlocking {
            val owned = AtomicBoolean(true)
            val holder = deliveries({ emptyList() }) { owned.get() }
            val events = ArrayDeque(listOf("this group", "this group"))
            holder.observe({
                owned.set(false)
                events.removeFirstOrNull()
            }) { true }
            assertEquals(listOf("this group"), events.toList())
        }

    @Test
    fun aWaitingRecordReadWhileTheRecipientWasRosteredAddsNoRowAfterTheirRemoval() =
        runBlocking {
            var roster = listOf("AA")
            val holder = GroupInviteDeliveries(ACCOUNT, GROUP, { listOf(record(QUEUED)) }, { roster }) { true }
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
                deliveries({
                    when (reads.incrementAndGet()) {
                        1 -> listOf(record(SENDING))
                        2 -> error("native read failed")
                        else -> listOf(record(RELAY_STORED, stored = 1))
                    }
                })
            val screen =
                launch {
                    coroutineScope {
                        launch { holder.reconcile(INTERVAL_MS) }
                        holder.observe<String>({ awaitCancellation() }) { true }
                    }
                }
            runCurrent()
            assertEquals(SENDING, holder.deliveries.getValue("aa").status)
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            assertEquals(2, reads.get())
            assertEquals(SENDING, holder.deliveries.getValue("aa").status)
            advanceTimeBy(INTERVAL_MS)
            runCurrent()
            assertEquals(3, reads.get())
            assertEquals(RELAY_STORED, holder.deliveries.getValue("aa").status)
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
                deliveries({
                    reads.incrementAndGet()
                    listOf(record(SENDING))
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

    private fun deliveries(
        read: suspend () -> List<InviteDeliveryRecord>,
        owned: () -> Boolean = { true },
    ) = GroupInviteDeliveries(ACCOUNT, GROUP, read, owns = owned)

    private fun record(
        status: InviteDeliveryStatus,
        recipient: String = "aa",
        group: String = GROUP,
        devices: Int = 1,
        stored: Int = 0,
    ) = InviteDeliveryRecord(group, recipient, status, devices, stored)

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "0a1b"
        const val INTERVAL_MS = 30_000L
    }
}
