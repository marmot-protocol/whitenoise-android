package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic key observations for owner and trust-boundary tests. */
internal fun observedPeerKey() =
    PeerPqKeyAlertFfi(
        accountIdHex = "a".repeat(64),
        observedPqKeyHashHex = "b".repeat(64),
        pinnedPqKeyHashHex = "c".repeat(64),
        groupIdHex = "d".repeat(64),
        leafIndex = 1u,
        source = PeerPqKeyAlertSourceFfi.COMMIT,
        firstSeenAt = 10uL,
    )

/** Exercise the same selection and write fence used by profiles and conversations. */
class PeerKeyChangesTest {
    private val change = observedPeerKey()
    private val invitation = change.copy(source = PeerPqKeyAlertSourceFfi.WELCOME, groupIdHex = "e".repeat(64))
    private val notice = PeerKeyNotice(change, false)

    /** A held invite must remain reachable even through a profile or an unrelated earlier observation. */
    @Test
    fun respectsScopesAndProtectsWelcome() {
        val alerts = listOf(change, invitation)
        assertEquals(PeerKeyNotice(invitation, true), alerts.noticeFor(null, change.accountIdHex))
        assertEquals(PeerKeyNotice(change, true), alerts.noticeFor(change.groupIdHex, null))
        assertNull(alerts.noticeFor("another group", change.accountIdHex))
        assertNull(alerts.noticeFor(null, "another person"))
    }

    /** A KeyPackage is used only to invite, so its alert belongs to the contact and never to a chat with them. */
    @Test
    fun invitationOnlyAlertStaysOnTheContactProfile() {
        val inviteOnly = change.copy(source = PeerPqKeyAlertSourceFfi.KEY_PACKAGE, groupIdHex = null)
        val peer = change.accountIdHex
        assertNull(listOf(inviteOnly).noticeFor("dm", peer))
        assertEquals(PeerKeyNotice(inviteOnly, true), listOf(inviteOnly).noticeFor(null, peer))
        for (inChat in listOf(change, change.copy(source = PeerPqKeyAlertSourceFfi.WELCOME))) {
            assertEquals(inChat, listOf(inviteOnly, inChat).noticeFor(change.groupIdHex, peer)?.alert)
        }
    }

    /** MDK hides a peer/hash across all routes, including KeyPackages and re-reported Welcome leaves. */
    @Test
    fun onlyJoinedCommitAlertsMayBeDismissed() =
        runTest {
            val direct = change.copy(source = PeerPqKeyAlertSourceFfi.KEY_PACKAGE, groupIdHex = null)
            val alerts = listOf(change, direct)
            assertEquals(PeerKeyNotice(change, true), alerts.noticeFor(null, direct.accountIdHex))
            assertEquals(PeerKeyNotice(change, true), alerts.reviewableNotice(change.groupIdHex, null) { true })
            val unavailable = listOf(change).reviewableNotice(change.groupIdHex, null) { false }
            assertEquals(PeerKeyNotice(change, true), unavailable)
            var writes = 0
            val hidden =
                notice.decide(PeerKeyDecision.DISMISS, { true }, { listOf(change) }, { true }) { _, _ ->
                    writes++
                }
            assertTrue(hidden)
            assertEquals(1, writes)
        }

    /** A transient roster failure on the second lookup must preserve the prompt on every route. */
    @Test
    fun unavailableGroupPreventsHidingEvenAtConfirmation() =
        runTest {
            val current = listOf(change)
            val unreadable: suspend (String) -> Boolean = { error("unavailable group") }
            val presentation = current.reviewableNotice(change.groupIdHex, null, unreadable)
            assertEquals(PeerKeyNotice(change, true), presentation)
            val saved =
                notice.decide(PeerKeyDecision.DISMISS, { true }, { current }, unreadable) { _, _ ->
                    error("dismissal escaped")
                }
            assertFalse(saved)
        }

    /** A changed owner or a different observation during the read must never invoke a write. */
    @Test
    fun dialogCannotApproveAnObsoleteKey() =
        runTest {
            var owns = true
            val fail: suspend (String, String?) -> Unit = { _, _ -> error("stale decision escaped") }
            val replaced = change.copy(observedPqKeyHashHex = null)
            assertFalse(notice.decide(PeerKeyDecision.CONFIRM, { owns }, { listOf(replaced) }, write = fail))
            assertFalse(notice.decide(PeerKeyDecision.DISMISS, { owns }, { listOf(change, invitation) }, write = fail))
            assertFalse(
                notice.decide(PeerKeyDecision.CONFIRM, { owns }, {
                    owns = false
                    listOf(change)
                }, write = fail),
            )
            assertFalse(notice.decide(PeerKeyDecision.CONFIRM, { owns }, { error("wrong account") }, write = fail))
        }

    /** Null explicitly identifies loss of a proof. Never substitute the previously pinned hash. */
    @Test
    fun approvalUsesOnlyTheExactObservation() =
        runTest {
            val writes = mutableListOf<Pair<String, String?>>()
            for (alert in listOf(change, change.copy(observedPqKeyHashHex = null))) {
                val observation = PeerKeyNotice(alert, false)
                val accepted =
                    observation.decide(PeerKeyDecision.CONFIRM, { true }, { listOf(alert) }) { peer, hash ->
                        writes += peer to hash
                    }
                assertTrue(accepted)
            }
            val peer = change.accountIdHex
            assertEquals(listOf(peer to change.observedPqKeyHashHex, peer to null), writes)
        }
}
