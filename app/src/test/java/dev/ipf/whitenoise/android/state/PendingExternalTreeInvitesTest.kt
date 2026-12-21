package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ExternalTreeInviteAcceptOutcomeFfi
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chat list mirrors MDK's consent-pending invites and forwards only the user's own load or decline. */
class PendingExternalTreeInvitesTest {
    /** Showing one card prioritizes the oldest delivery, with a stable order for equal timestamps. */
    @Test
    fun showsTheOldestInviteThenTheNextRegardlessOfReadOrder() =
        runTest {
            val newer = SECOND.copy(receivedAt = INVITE.receivedAt + 1uL)
            val sameTime = SECOND.copy(deliveryIdHex = "c".repeat(64))
            val reads = mutableListOf(listOf(newer, sameTime, INVITE), listOf(newer, sameTime))
            val owner = owner(read = { reads.removeFirst() })

            owner.refresh()
            assertEquals(INVITE, owner.oldestInvite)
            owner.decline(INVITE.deliveryIdHex)
            assertEquals(sameTime, owner.oldestInvite)
        }

    /** A failed read keeps the invite the user can still answer. */
    @Test
    fun failedReadKeepsTheShownInvites() =
        runTest {
            var fail = false
            val owner =
                owner(read = {
                    if (fail) throw MarmotKitException.TransportClosed()
                    listOf(INVITE)
                })
            owner.refresh()
            fail = true
            owner.refresh()
            assertEquals(listOf(INVITE), owner.invites)
        }

    /** Only this account's change event triggers a re-read; other events and accounts do not. */
    @Test
    fun observeRereadsOnlyForThisAccountsChangeEvent() =
        runTest {
            val reads = mutableListOf(emptyList(), listOf(INVITE))
            var readCount = 0
            val owner =
                owner(read = {
                    readCount++
                    reads.removeFirst()
                })
            val events =
                ArrayDeque(
                    listOf(
                        MarmotEventFfi.PendingExternalTreeInvitesChanged(
                            accountIdHex = "other-id",
                            accountLabel = "other",
                        ),
                        MarmotEventFfi.HistoryNoticesChanged(accountIdHex = "id", accountLabel = ACCOUNT),
                        MarmotEventFfi.PendingExternalTreeInvitesChanged(accountIdHex = "id", accountLabel = ACCOUNT),
                    ),
                )
            owner.observe { events.removeFirstOrNull() }
            assertEquals(2, readCount)
            assertEquals(listOf(INVITE), owner.invites)
        }

    /** Load passes the shown delivery to MDK once and then shows whatever MDK still holds. */
    @Test
    fun loadAcceptsTheShownDeliveryThenRereads() =
        runTest {
            val reads = mutableListOf(listOf(INVITE), emptyList())
            val accepted = mutableListOf<Pair<String, String>>()
            val owner =
                owner(read = { reads.removeFirst() }, accept = { account, id ->
                    accepted += account to id
                    ExternalTreeInviteAcceptOutcomeFfi.Joined(groupIdHex = "group")
                })
            owner.refresh()
            owner.load(INVITE.deliveryIdHex)
            assertEquals(listOf(ACCOUNT to INVITE.deliveryIdHex), accepted)
            assertEquals(emptyList<PendingExternalTreeInviteFfi>(), owner.invites)
            assertNull(owner.busyDeliveryId)
        }

    /** A failed load is reported once, and the invite MDK keeps for retry stays on screen. */
    @Test
    fun failedLoadReportsAndKeepsTheRetryableInvite() =
        runTest {
            val failures = mutableListOf<Pair<ExternalTreeInviteAction, Throwable>>()
            val owner =
                owner(
                    read = { listOf(INVITE) },
                    accept = { _, _ -> throw MarmotKitException.TransportClosed() },
                    report = { action, failure -> failures += action to failure },
                )
            owner.refresh()
            owner.load(INVITE.deliveryIdHex)
            assertEquals(listOf(ExternalTreeInviteAction.LOAD), failures.map { it.first })
            assertEquals(listOf(INVITE), owner.invites)
            assertNull(owner.busyDeliveryId)
        }

    /** A failure belongs to the account selection that started the answer. */
    @Test
    fun loadFailureStaysSilentAfterSwitchingAwayAndBack() =
        runTest {
            val handoff = AccountSwitchLocalSnapshotHandoff()
            val gate = CompletableDeferred<Unit>()
            val failures = mutableListOf<ExternalTreeInviteAction>()
            val owner =
                owner(
                    read = { listOf(INVITE) },
                    accept = { _, _ ->
                        gate.await()
                        throw MarmotKitException.TransportClosed()
                    },
                    report = { action, _ -> failures += action },
                    accountSelection = handoff::capture,
                )
            owner.refresh()
            val load = launch { owner.load(INVITE.deliveryIdHex) }
            runCurrent()
            handoff.beginRequest("other")
            handoff.beginRequest(ACCOUNT)
            gate.complete(Unit)
            load.join()

            assertEquals(emptyList<ExternalTreeInviteAction>(), failures)
            assertNull(owner.busyDeliveryId)
        }

    /** Decline passes the delivery to MDK; a stale delivery is gone already and is not an error. */
    @Test
    fun declineRemovesTheInviteAndToleratesAStaleDelivery() =
        runTest {
            val reads = mutableListOf(listOf(INVITE, SECOND), listOf(SECOND), emptyList())
            val declined = mutableListOf<String>()
            val failures = mutableListOf<ExternalTreeInviteAction>()
            val owner =
                owner(
                    read = { reads.removeFirst() },
                    decline = { _, id ->
                        declined += id
                        id == INVITE.deliveryIdHex
                    },
                    report = { action, _ -> failures += action },
                )
            owner.refresh()
            owner.decline(INVITE.deliveryIdHex)
            assertEquals(listOf(SECOND), owner.invites)
            owner.decline(SECOND.deliveryIdHex)
            assertEquals(listOf(INVITE.deliveryIdHex, SECOND.deliveryIdHex), declined)
            assertEquals(emptyList<PendingExternalTreeInviteFfi>(), owner.invites)
            assertEquals(emptyList<ExternalTreeInviteAction>(), failures)
        }

    /** While one answer runs, a second tap on any card and an unknown delivery are ignored. */
    @Test
    fun secondActionWaitsForTheFirstAndUnknownDeliveriesAreIgnored() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val owner =
                owner(read = { listOf(INVITE, SECOND) }, accept = { _, _ ->
                    calls++
                    gate.await()
                    ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
                }, decline = { _, _ ->
                    calls++
                    true
                })
            owner.refresh()
            val first = launch { owner.load(INVITE.deliveryIdHex) }
            runCurrent()
            assertEquals(INVITE.deliveryIdHex, owner.busyDeliveryId)
            owner.decline(SECOND.deliveryIdHex)
            owner.load(INVITE.deliveryIdHex)
            gate.complete(Unit)
            first.join()
            owner.load("unknown")
            assertEquals(1, calls)
            assertNull(owner.busyDeliveryId)
        }

    /** Each host is named; a look-alike internationalized name is shown beside its ASCII form. */
    @Test
    fun hostLabelShowsUnicodeBesideDifferingAscii() {
        val hosts =
            listOf(
                ExternalTreeInviteHostFfi(ascii = "blossom.example", unicode = "blossom.example"),
                ExternalTreeInviteHostFfi(ascii = "xn--blssom-wxa.example", unicode = "blössom.example"),
            )
        assertEquals("blossom.example, blössom.example (xn--blssom-wxa.example)", externalTreeInviteHostLabel(hosts))
    }

    /** A slow read cannot publish after its account selection changes away and back. */
    @Test
    fun readFromPreviousSelectionIsDiscarded() =
        runTest {
            var selection = 0L
            val reply = CompletableDeferred<List<PendingExternalTreeInviteFfi>>()
            val owner = owner(read = { reply.await() }, accountSelection = { selection })
            val read = launch { owner.refresh() }
            runCurrent()
            selection += 2
            reply.complete(listOf(INVITE))
            read.join()
            assertTrue(owner.invites.isEmpty())
        }

    /** Disposal clears visible invites and ignores a late read even if the native call ignores cancellation. */
    @Test
    fun retiredOwnerCannotPublishOrAnswerInvites() =
        runTest {
            val reply = CompletableDeferred<List<PendingExternalTreeInviteFfi>>()
            var reads = 0
            var answers = 0
            val owner =
                owner(
                    read = { if (++reads == 1) listOf(INVITE) else withContext(NonCancellable) { reply.await() } },
                    accept = { _, _ ->
                        answers++
                        ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
                    },
                    decline = { _, _ ->
                        answers++
                        true
                    },
                )
            owner.refresh()
            val read = launch { owner.refresh() }
            runCurrent()
            owner.close()
            reply.complete(listOf(INVITE))
            read.join()
            owner.load(INVITE.deliveryIdHex)
            owner.decline(INVITE.deliveryIdHex)
            owner.refresh()
            assertTrue(owner.invites.isEmpty())
            assertEquals(2, reads)
            assertEquals(0, answers)
        }

    /** A changed account or runtime refuses new work even before Compose disposes the old holder. */
    @Test
    fun replacedOwnerCannotReadOrAnswerInvites() =
        runTest {
            var current = true
            var reads = 0
            var answers = 0
            val owner =
                owner(
                    read = {
                        reads++
                        listOf(INVITE)
                    },
                    accept = { _, _ ->
                        answers++
                        ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
                    },
                    decline = { _, _ ->
                        answers++
                        true
                    },
                    ownsAccount = { current },
                )
            owner.refresh()
            current = false
            owner.load(INVITE.deliveryIdHex)
            owner.decline(INVITE.deliveryIdHex)
            owner.refresh()
            assertEquals(1, reads)
            assertEquals(0, answers)
            assertNull(owner.busyDeliveryId)
        }

    /** A cancelled native read that still returns must not replace the visible list. */
    @Test
    fun cancelledReadDoesNotPublishLateReply() =
        runTest {
            val reply = CompletableDeferred<List<PendingExternalTreeInviteFfi>>()
            val owner = owner(read = { withContext(NonCancellable) { reply.await() } })
            val read = launch { owner.refresh() }
            runCurrent()
            read.cancel()
            reply.complete(listOf(INVITE))
            read.join()
            assertTrue(owner.invites.isEmpty())
        }

    /** Cancellation releases the action slot without a toast or an implicit retry of the native action. */
    @Test
    fun cancelledLoadReleasesTheActionSlot() =
        runTest {
            val reply = CompletableDeferred<Unit>()
            var declines = 0
            var failures = 0
            val owner =
                owner(
                    read = { listOf(INVITE) },
                    accept = { _, _ ->
                        reply.await()
                        ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
                    },
                    decline = { _, _ ->
                        declines++
                        true
                    },
                    report = { _, _ -> failures++ },
                )
            owner.refresh()
            val load = launch { owner.load(INVITE.deliveryIdHex) }
            runCurrent()
            load.cancelAndJoin()
            assertNull(owner.busyDeliveryId)
            assertEquals(0, failures)
            owner.decline(INVITE.deliveryIdHex)
            assertEquals(1, declines)
        }

    /** A failed load after the account or runtime changes starts no refresh and reports no stale failure. */
    @Test
    fun replacedOwnerDiscardsLoadFailure() =
        runTest {
            var current = true
            val reply = CompletableDeferred<Unit>()
            var reads = 0
            var failures = 0
            val owner =
                owner(
                    read = {
                        reads++
                        listOf(INVITE)
                    },
                    accept = { _, _ ->
                        reply.await()
                        throw MarmotKitException.TransportClosed()
                    },
                    report = { _, _ -> failures++ },
                    ownsAccount = { current },
                )
            owner.refresh()
            val load = launch { owner.load(INVITE.deliveryIdHex) }
            runCurrent()
            current = false
            reply.complete(Unit)
            load.join()
            assertEquals(1, reads)
            assertEquals(0, failures)
            assertNull(owner.busyDeliveryId)
        }

    /** A failed decline retains MDK's pending invite and reports the decline failure, not a load failure. */
    @Test
    fun failedDeclineKeepsTheInviteAndReportsItsAction() =
        runTest {
            val failures = mutableListOf<ExternalTreeInviteAction>()
            val owner =
                owner(
                    read = { listOf(INVITE) },
                    decline = { _, _ -> throw MarmotKitException.TransportClosed() },
                    report = { action, _ -> failures += action },
                )
            owner.refresh()
            owner.decline(INVITE.deliveryIdHex)
            assertEquals(listOf(INVITE), owner.invites)
            assertEquals(listOf(ExternalTreeInviteAction.DECLINE), failures)
            assertNull(owner.busyDeliveryId)
        }

    /** Serial reads preserve freshness when an event arrives during an earlier snapshot read. */
    @Test
    fun refreshesPublishInReadOrder() =
        runTest {
            val reply = CompletableDeferred<Unit>()
            var reads = 0
            val owner =
                owner(read = {
                    if (++reads == 1) {
                        reply.await()
                        listOf(INVITE)
                    } else {
                        listOf(SECOND)
                    }
                })
            val first = launch { owner.refresh() }
            runCurrent()
            val second = launch { owner.refresh() }
            runCurrent()
            assertEquals(1, reads)
            reply.complete(Unit)
            first.join()
            second.join()
            assertEquals(listOf(SECOND), owner.invites)
        }

    /** Creates a native-free owner whose callbacks expose the tested account, action and lifetime boundaries. */
    private fun owner(
        read: suspend () -> List<PendingExternalTreeInviteFfi>,
        accept: suspend (String, String) -> ExternalTreeInviteAcceptOutcomeFfi = { _, _ ->
            ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
        },
        decline: suspend (String, String) -> Boolean = { _, _ -> true },
        report: (ExternalTreeInviteAction, Throwable) -> Unit = { _, _ -> },
        accountSelection: () -> Long = { 0L },
        ownsAccount: () -> Boolean = { true },
    ) = PendingExternalTreeInvites(
        accountRef = ACCOUNT,
        readInvites = { read() },
        acceptInvite = accept,
        declineInvite = decline,
        accountSelection = accountSelection,
        ownsAccount = ownsAccount,
        reportFailure = report,
    )

    private companion object {
        const val ACCOUNT = "alice"
        val INVITE =
            PendingExternalTreeInviteFfi(
                deliveryIdHex = "a".repeat(64),
                transportSenderHex = "b".repeat(64),
                unverifiedGroupIdHex = "c".repeat(64),
                unverifiedGroupName = "Book club",
                unverifiedGroupDescription = null,
                externalHosts =
                    listOf(ExternalTreeInviteHostFfi(ascii = "blossom.example", unicode = "blossom.example")),
                blobSize = 2_000_000u,
                receivedAt = 1_790_000_000uL,
                availableUntil = 1_790_600_000uL,
            )
        val SECOND = INVITE.copy(deliveryIdHex = "d".repeat(64), transportSenderHex = null, unverifiedGroupName = null)
    }
}
