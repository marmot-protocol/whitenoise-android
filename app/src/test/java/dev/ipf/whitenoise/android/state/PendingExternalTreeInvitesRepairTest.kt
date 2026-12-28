package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ExternalTreeInviteAcceptOutcomeFfi
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.ACCOUNT
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.INVITE
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.SECOND
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.owner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Regression coverage for selection handoff, resolved deliveries and retained mutation ownership. */
class PendingExternalTreeInvitesRepairTest {
    /** A stale IO dispatch skips one refresh without cancelling the subscription's next event. */
    @Test
    fun staleDispatchDoesNotStopObservation() =
        runTest {
            var reads = 0
            var events = 0
            val owner =
                owner(read = {
                    requireExternalTreeInviteOwner(++reads > 1)
                    listOf(INVITE)
                })
            owner.observe {
                if (++events == 1) {
                    MarmotEventFfi.PendingExternalTreeInvitesChanged(accountIdHex = "id", accountLabel = ACCOUNT)
                } else {
                    null
                }
            }
            assertEquals(2, reads)
            assertEquals(listOf(INVITE), owner.invites)
        }

    /** A queued action reconciliation must not adopt a newer selection when it acquires the read mutex. */
    @Test
    fun actionRefreshWaitingForMutexKeepsItsInitiatingSelection() =
        runTest {
            var selection = 0L
            var reads = 0
            var failures = 0
            val readGate = CompletableDeferred<Unit>()
            val owner =
                owner(
                    read = {
                        if (++reads == 2) readGate.await()
                        listOf(INVITE)
                    },
                    accept = { _, _ -> throw MarmotKitException.TransportClosed() },
                    accountSelection = { selection },
                    report = { _, _ -> failures++ },
                )
            owner.refresh()
            val reading = launch { owner.refresh() }
            runCurrent()
            val action = launch { owner.load(INVITE.deliveryIdHex) }
            runCurrent()
            assertEquals(INVITE.deliveryIdHex, owner.busyDeliveryId)
            selection += 2
            readGate.complete(Unit)
            reading.join()
            action.join()
            // The discarded background read re-reads under the new selection; the queued reconciliation does not.
            assertEquals(3, reads)
            assertEquals(0, failures)
            assertNull(owner.busyDeliveryId)
        }

    /** Both decline results resolve the delivery even if the remaining-list read fails. */
    @Test
    fun successfulDeclineCannotLeaveResolvedInviteActionableAfterReadFailure() =
        runTest {
            for (result in listOf(true, false)) {
                var reads = 0
                var calls = 0
                val owner =
                    owner(
                        read = {
                            if (++reads > 1) throw MarmotKitException.TransportClosed()
                            listOf(INVITE, SECOND)
                        },
                        decline = { _, _ ->
                            calls++
                            result
                        },
                    )
                owner.refresh()
                owner.decline(INVITE.deliveryIdHex)
                assertEquals(listOf(SECOND), owner.invites)
                owner.decline(INVITE.deliveryIdHex)
                assertEquals(1, calls)
                assertNull(owner.busyDeliveryId)
            }
        }

    /** Every successful accept outcome resolves its delivery before attempting reconciliation. */
    @Test
    fun successfulLoadCannotLeaveResolvedInviteActionableAfterReadFailure() =
        runTest {
            val outcomes =
                listOf(
                    ExternalTreeInviteAcceptOutcomeFfi.Joined(groupIdHex = "group"),
                    ExternalTreeInviteAcceptOutcomeFfi.RejoinOfferCreated(groupIdHex = "group"),
                    ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed,
                )
            for (outcome in outcomes) {
                var reads = 0
                var calls = 0
                val owner =
                    owner(
                        read = {
                            if (++reads > 1) throw MarmotKitException.TransportClosed()
                            listOf(INVITE, SECOND)
                        },
                        accept = { _, _ ->
                            calls++
                            outcome
                        },
                    )
                owner.refresh()
                owner.load(INVITE.deliveryIdHex)
                assertEquals(listOf(SECOND), owner.invites)
                owner.load(INVITE.deliveryIdHex)
                assertEquals(1, calls)
                assertNull(owner.busyDeliveryId)
            }
        }

    /** Returning to Chats during an app mutation reuses its lock and busy indicator. */
    @Test
    fun registryReusesInFlightOwnerAcrossScreenReentry() =
        runTest {
            val registry = PendingExternalTreeInviteOwners()
            val runtime = Any()
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val first =
                registry.get(ACCOUNT, 1, runtime) {
                    owner(read = { listOf(INVITE, SECOND) }, accept = { _, _ ->
                        calls++
                        gate.await()
                        ExternalTreeInviteAcceptOutcomeFfi.AlreadyProcessed
                    }, decline = { _, _ ->
                        calls++
                        true
                    })
                }
            first.refresh()
            val mutation = launch { first.load(INVITE.deliveryIdHex) }
            runCurrent()
            val returning = registry.get(ACCOUNT, 1, runtime) { error("Must reuse active mutation owner") }
            assertSame(first, returning)
            assertEquals(INVITE.deliveryIdHex, returning.busyDeliveryId)
            returning.decline(SECOND.deliveryIdHex)
            assertEquals(1, calls)
            assertNotSame(first, registry.get(ACCOUNT, 2, runtime) { owner(read = { emptyList() }) })
            assertNotSame(first, registry.get("other", 1, runtime) { owner(read = { emptyList() }) })
            assertNotSame(first, registry.get(ACCOUNT, 1, Any()) { owner(read = { emptyList() }) })
            gate.complete(Unit)
            mutation.join()
            assertNull(returning.busyDeliveryId)
        }

    /** RTL IDNs and their ASCII alternatives are individually isolated; missing host names add no separators. */
    @Test
    fun hostLabelsIsolateRtlNamesAndFilterBlanks() {
        val hosts =
            listOf(
                ExternalTreeInviteHostFfi(ascii = "  ", unicode = ""),
                ExternalTreeInviteHostFfi(ascii = "xn--mgbh0fb.xn--kgbechtv", unicode = "مثال.إختبار"),
                ExternalTreeInviteHostFfi(ascii = "media.example", unicode = " "),
                ExternalTreeInviteHostFfi(ascii = "", unicode = "مثال.إختبار"),
            )
        assertEquals(
            "\u2066مثال.إختبار\u2069 (\u2066xn--mgbh0fb.xn--kgbechtv\u2069), " +
                "\u2066media.example\u2069, \u2066مثال.إختبار\u2069",
            externalTreeInviteHostLabel(hosts),
        )
        assertEquals("", externalTreeInviteHostLabel(hosts.take(1)))
    }
}
