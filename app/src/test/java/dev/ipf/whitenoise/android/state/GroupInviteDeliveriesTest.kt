package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.InviteDeliveryStateFfi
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
        assertEquals(InviteDeliveryStatus.QUEUED, InviteDeliveryStateFfi.Waiting.deliveryStatus())
        assertEquals(InviteDeliveryStatus.SENDING, InviteDeliveryStateFfi.Sending(null).deliveryStatus())
        assertEquals(InviteDeliveryStatus.RELAY_STORED, InviteDeliveryStateFfi.RelayAccepted.deliveryStatus())
    }

    @Test
    fun everyUnfinishedOrFailedStateHasANote() {
        assertEquals(InviteDeliveryNote.Queued, record(InviteDeliveryStatus.QUEUED).note())
        assertEquals(InviteDeliveryNote.Sending, record(InviteDeliveryStatus.SENDING).note())
        assertEquals(InviteDeliveryNote.Delayed, record(InviteDeliveryStatus.DELAYED).note())
        assertEquals(InviteDeliveryNote.Undeliverable, record(InviteDeliveryStatus.UNDELIVERABLE).note())
        assertNull(record(InviteDeliveryStatus.CANCELLED).note())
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

    @Test
    fun missingRecordOrPendingRosterChangeAddsNoNote() {
        val deliveries = currentInviteDeliveries(listOf(record(InviteDeliveryStatus.DELAYED, recipient = "aa")), GROUP)

        assertEquals(InviteDeliveryNote.Delayed, inviteDeliveryNote(deliveries, "AA", mutationPending = false))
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

    /**
     * A member removed after the records were read keeps no Waiting row from that older read, even before the read
     * their removal triggers; once that read sees them off the roster, MDK's record decides alone.
     */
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
