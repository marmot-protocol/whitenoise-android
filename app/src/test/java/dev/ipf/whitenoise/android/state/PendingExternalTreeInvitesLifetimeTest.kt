package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.ACCOUNT
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.INVITE
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.SECOND
import dev.ipf.whitenoise.android.state.ExternalTreeInviteFixtures.owner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Holder lifetime across profile-switch handoffs, sign-out, account wipe and runtime clear, plus host naming. */
class PendingExternalTreeInvitesLifetimeTest {
    /** A profile switch started and cancelled during a read re-reads once, without waiting for an invite event. */
    @Test
    fun cancelledProfileSwitchDuringReadShowsTheCardWithoutAnotherEvent() =
        runTest {
            val handoff = AccountSwitchLocalSnapshotHandoff()
            val gate = CompletableDeferred<Unit>()
            var reads = 0
            val owner =
                owner(
                    read = {
                        if (++reads == 1) gate.await()
                        listOf(INVITE)
                    },
                    accountSelection = handoff::capture,
                )
            val observer = launch { owner.observe { awaitCancellation() } }
            runCurrent()
            val switch = handoff.beginRequest("other")
            handoff.finishRequest(switch)
            gate.complete(Unit)
            runCurrent()

            assertEquals(2, reads)
            assertEquals(listOf(INVITE), owner.invites)
            observer.cancel()
        }

    /** A dispatch rejected because the switch already started is retried under the new selection. */
    @Test
    fun staleDispatchFromAStartedSwitchRereadsUnderTheNewSelection() =
        runTest {
            val handoff = AccountSwitchLocalSnapshotHandoff()
            var reads = 0
            val owner =
                owner(
                    read = {
                        if (++reads == 1) {
                            handoff.finishRequest(handoff.beginRequest("other"))
                            requireExternalTreeInviteOwner(false)
                        }
                        listOf(INVITE)
                    },
                    accountSelection = handoff::capture,
                )
            owner.refresh()
            assertEquals(2, reads)
            assertEquals(listOf(INVITE), owner.invites)
        }

    /** A selection that keeps advancing during every read stops after a bounded number of attempts. */
    @Test
    fun selectionChurnCannotSpinTheRefresh() =
        runTest {
            val handoff = AccountSwitchLocalSnapshotHandoff()
            var reads = 0
            val owner =
                owner(
                    read = {
                        reads++
                        handoff.beginRequest("other")
                        listOf(INVITE)
                    },
                    accountSelection = handoff::capture,
                )
            owner.refresh()
            assertEquals(3, reads)
            assertTrue(owner.invites.isEmpty())
        }

    /** A switch that activates another account is not re-read for the account it left. */
    @Test
    fun switchAwayDoesNotReread() =
        runTest {
            var selection = 0L
            var owns = true
            var reads = 0
            val owner =
                owner(
                    read = {
                        reads++
                        selection++
                        owns = false
                        listOf(INVITE)
                    },
                    accountSelection = { selection },
                    ownsAccount = { owns },
                )
            owner.refresh()
            assertEquals(1, reads)
            assertTrue(owner.invites.isEmpty())
        }

    /** Signing out or wiping an account closes its holder; signing in again binds a fresh, empty one. */
    @Test
    fun forgettingAnAccountClosesItsHolderAndSignInStartsFresh() =
        runTest {
            val registry = PendingExternalTreeInviteOwners()
            val runtime = Any()
            val wiped = registry.get(ACCOUNT, 1, runtime) { owner(read = { listOf(INVITE) }) }
            val other = registry.get("bob", 1, runtime) { owner(read = { listOf(SECOND) }) }
            wiped.refresh()
            other.refresh()

            registry.forgetAccount(ACCOUNT)

            assertFalse(wiped.isOpen)
            assertTrue(wiped.invites.isEmpty())
            wiped.refresh()
            assertTrue(wiped.invites.isEmpty())
            assertTrue(other.isOpen)
            assertSame(other, registry.get("bob", 1, runtime) { error("Must keep the other account's holder") })
            val signedIn = registry.get(ACCOUNT, 1, runtime) { owner(read = { emptyList() }) }
            assertNotSame(wiped, signedIn)
            assertTrue(signedIn.isOpen)
            assertTrue(signedIn.invites.isEmpty())
        }

    /** Clearing the runtime closes every holder, and the next lookup creates a new one. */
    @Test
    fun clearClosesEveryHolder() =
        runTest {
            val registry = PendingExternalTreeInviteOwners()
            val runtime = Any()
            val holders =
                listOf(ACCOUNT, "bob").map { ref ->
                    registry.get(ref, 1, runtime) { owner(read = { listOf(INVITE) }) }.also { it.refresh() }
                }

            registry.clear()

            holders.forEach {
                assertFalse(it.isOpen)
                assertTrue(it.invites.isEmpty())
            }
            assertNotSame(holders[0], registry.get(ACCOUNT, 1, runtime) { owner(read = { emptyList() }) })
        }

    /** A closed holder is never handed back, even if a caller still keys it by the same account and runtime. */
    @Test
    fun closedHolderIsReplaced() {
        val registry = PendingExternalTreeInviteOwners()
        val runtime = Any()
        val closed = registry.get(ACCOUNT, 1, runtime) { owner(read = { emptyList() }) }
        closed.close()
        assertNotSame(closed, registry.get(ACCOUNT, 1, runtime) { owner(read = { emptyList() }) })
    }

    /** Embedded isolates, overrides, controls and line breaks cannot escape a host's isolate. */
    @Test
    fun hostLabelStripsBidiControlsAndWhitespaceBeforeIsolating() {
        val hosts =
            listOf(
                ExternalTreeInviteHostFfi(ascii = "evil\u2069.example", unicode = "evil\u2069.example"),
                ExternalTreeInviteHostFfi(ascii = " xn--abc\u202E.example\n", unicode = "\u202Eabc\r\n.example\t"),
                ExternalTreeInviteHostFfi(ascii = "ok\u0007.example", unicode = "ok\u200B.example"),
            )
        assertEquals(
            "\u2066evil.example\u2069, \u2066abc.example\u2069 (\u2066xn--abc.example\u2069), \u2066ok.example\u2069",
            externalTreeInviteHostLabel(hosts),
        )
    }

    /** A case-only difference is the same host and shows its ASCII form once. */
    @Test
    fun hostLabelTreatsCaseOnlyDifferencesAsOneName() {
        val hosts = listOf(ExternalTreeInviteHostFfi(ascii = "media.example", unicode = "Media.Example"))
        assertEquals("\u2066media.example\u2069", externalTreeInviteHostLabel(hosts))
    }

    /** Repeated hosts, including ones that only match after sanitizing, are named once. */
    @Test
    fun hostLabelNamesDuplicateHostsOnce() {
        val hosts =
            listOf(
                ExternalTreeInviteHostFfi(ascii = "media.example", unicode = "media.example"),
                ExternalTreeInviteHostFfi(ascii = "media.example", unicode = "MEDIA.example"),
                ExternalTreeInviteHostFfi(ascii = " media.example\u200E", unicode = ""),
                ExternalTreeInviteHostFfi(ascii = "other.example", unicode = "other.example"),
            )
        assertEquals("\u2066media.example\u2069, \u2066other.example\u2069", externalTreeInviteHostLabel(hosts))
    }

    /** No hosts, or only blank and invisible names, yields an empty label for the card's fallback sentence. */
    @Test
    fun hostLabelIsEmptyWithoutAPrintableHost() {
        assertEquals("", externalTreeInviteHostLabel(emptyList()))
        val blank =
            listOf(
                ExternalTreeInviteHostFfi(ascii = "", unicode = " "),
                ExternalTreeInviteHostFfi(ascii = "\u2066\u2069\n", unicode = "\u202E\t\u200B"),
            )
        assertEquals("", externalTreeInviteHostLabel(blank))
    }
}
