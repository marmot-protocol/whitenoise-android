package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ExternalTreeInviteAcceptOutcomeFfi
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun owner(
        read: suspend () -> List<PendingExternalTreeInviteFfi>,
        accept: suspend (String, String) -> ExternalTreeInviteAcceptOutcomeFfi = { _, _ ->
            ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
        },
        decline: suspend (String, String) -> Boolean = { _, _ -> true },
        report: (ExternalTreeInviteAction, Throwable) -> Unit = { _, _ -> },
        accountSelection: () -> Long = { 0L },
    ) = PendingExternalTreeInvites(
        accountRef = ACCOUNT,
        readInvites = { read() },
        acceptInvite = accept,
        declineInvite = decline,
        accountSelection = accountSelection,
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
