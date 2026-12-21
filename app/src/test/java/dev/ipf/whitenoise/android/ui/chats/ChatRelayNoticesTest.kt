package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.RelayListPresenceFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.relayListChange
import dev.ipf.whitenoise.android.state.relayListChanges
import dev.ipf.whitenoise.android.ui.settings.RelayOperationState
import dev.ipf.whitenoise.android.ui.settings.health
import dev.ipf.whitenoise.android.ui.settings.healthRow
import dev.ipf.whitenoise.android.ui.settings.warning
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The UI uses native read results, whether a subscription or explicit fetch updated them. */
class ChatRelayNoticesTest {
    @Test
    fun criticalWarningFollowsNativeEvidence() =
        runTest {
            val notices = ChatRelayNotices(now = { 0L })
            notices.readHealth { null }
            assertFalse(notices.critical)
            val single = health(warnings = listOf(warning(RelayWarningKindFfi.SINGLE_INBOX_RELAY)))
            notices.readHealth { RelayHealthObservation(single) }
            assertFalse(notices.critical)
            val critical = warning(RelayWarningKindFfi.INBOX_LIST_EMPTY, RelayWarningSeverityFfi.CRITICAL)
            notices.readHealth { RelayHealthObservation(health(warnings = listOf(critical))) }
            assertTrue(notices.critical)
            notices.readHealth { null }
            assertTrue(notices.critical)
            notices.readHealth { RelayHealthObservation(health()) }
            assertFalse(notices.critical)
        }

    @Test
    fun warnsOnLiveChangesAndAcknowledgesOnlyTheReviewedChange() =
        runTest {
            val notices = ChatRelayNotices(now = { 0L })
            notices.readHealth { RelayHealthObservation(original) }
            assertTrue(notices.pendingChanges.isEmpty())
            notices.readHealth { RelayHealthObservation(updated) }
            assertEquals(listOf(inboxChange), notices.pendingChanges)
            notices.openReview()
            assertEquals(listOf(inboxChange), notices.review)
            notices.readHealth { RelayHealthObservation(updated) }
            assertTrue(notices.pendingChanges.isEmpty())
            notices.closeReview()
            assertNull(notices.review)
        }

    @Test
    fun keepsBothStepsOfAnUnreviewedReplacementAndClearsAnUndoneChange() =
        runTest {
            val notices = ChatRelayNotices(now = { 0L })
            val withoutBackup = original.copy(rows = original.rows.filter { it.url != BACKUP })
            notices.readHealth { RelayHealthObservation(original) }
            notices.readHealth { RelayHealthObservation(withoutBackup) }
            notices.readHealth { RelayHealthObservation(updated) }
            assertEquals(listOf(inboxChange), notices.pendingChanges)
            notices.readHealth { RelayHealthObservation(original) }
            assertTrue(notices.pendingChanges.isEmpty())
        }

    @Test
    fun localEditDoesNotSuppressAnExternalChangeToTheOtherList() =
        runTest {
            val notices = ChatRelayNotices(now = { 0L })
            val localEdit = mapOf(RelayListKind.Inbox to inboxChange)
            val outsideEdit = healthRow(REPLACEMENT, roles = listOf(RelayRoleFfi.READ))
            notices.readHealth { RelayHealthObservation(original) }
            val bothEdited = updated.copy(rows = updated.rows - profileReader + outsideEdit)
            notices.readHealth { RelayHealthObservation(bothEdited, localEdit) }
            assertEquals(
                listOf(RelayListChange(RelayListKind.Nip65, setOf(REPLACEMENT), setOf(PROFILE))),
                notices.pendingChanges,
            )

            notices.openReview()
            val inboxReverted = bothEdited.copy(rows = original.rows - profileReader + outsideEdit)
            notices.readHealth { RelayHealthObservation(inboxReverted) }
            assertEquals(
                listOf(RelayListChange(RelayListKind.Inbox, setOf(BACKUP), setOf(REPLACEMENT))),
                notices.pendingChanges,
            )
        }

    @Test
    fun localEditsDoNotHideAChangeToTheSameList() =
        runTest {
            val notices = ChatRelayNotices(now = { 0L })
            val operations = RelayOperationState()
            notices.readHealth { RelayHealthObservation(original) }
            // After another client replaced BACKUP, Settings adds a different relay and removes PRIMARY.
            // The directory preserves the explicit default port, while the publish result omits it.
            relayListChange(
                RelayListKind.Inbox,
                setOf(PRIMARY, "$REPLACEMENT:443"),
                setOf(PRIMARY, REPLACEMENT, LOCAL),
            )?.let(operations::recordListEdit)
            operations.recordListEdit(RelayListChange(RelayListKind.Inbox, emptySet(), setOf(PRIMARY)))
            val bothEdited = health(rows = listOf(healthRow(REPLACEMENT), healthRow(LOCAL), profileReader))
            notices.readHealth { RelayHealthObservation(bothEdited, operations.localEdits) }
            assertEquals(listOf(inboxChange), notices.pendingChanges)

            notices.openReview()
            // A later remote edit to an address previously changed by Settings is still announced.
            val remoteUndo = health(rows = listOf(healthRow(PRIMARY), healthRow(REPLACEMENT), profileReader))
            notices.readHealth { RelayHealthObservation(remoteUndo) }
            assertEquals(
                listOf(RelayListChange(RelayListKind.Inbox, setOf(PRIMARY), setOf(LOCAL))),
                notices.pendingChanges,
            )
        }

    @Test
    fun accountSwitchRetainsUnreadChangesAndRefreshCooldown() =
        runTest {
            val owner = ChatRelayNoticesOwner(now = { 0L })
            val accounts = listOf("alice", "bob")
            owner.retainAccounts("alice", accounts, runtime = 1)
            val alice = owner.forAccount("alice", runtime = 1)
            alice.readHealth { RelayHealthObservation(original) }
            alice.readHealth { RelayHealthObservation(updated) }
            alice.refreshIfDue { true }

            owner.retainAccounts("bob", accounts, runtime = 1)
            val bob = owner.forAccount("bob", runtime = 1)
            assertTrue(bob.pendingChanges.isEmpty())
            assertTrue(bob.refreshDue())

            owner.retainAccounts("alice", accounts, runtime = 1)
            val returning = owner.forAccount("alice", runtime = 1)
            returning.readHealth { RelayHealthObservation(updated) }
            assertEquals(listOf(inboxChange), returning.pendingChanges)
            assertFalse(returning.refreshDue())
            returning.openReview()

            owner.retainAccounts("bob", accounts, runtime = 1)
            assertNull(owner.forAccount("alice", runtime = 1).review)
        }

    @Test
    fun accountRemovedOrRuntimeReplacedClearsRefreshCooldown() =
        runTest {
            val owner = ChatRelayNoticesOwner(now = { 0L })
            owner.forAccount("alice", runtime = 1).refreshIfDue { true }
            owner.forAccount("bob", runtime = 1).refreshIfDue { true }

            owner.retainAccounts("bob", listOf("bob"), runtime = 1)
            assertTrue(owner.forAccount("alice", runtime = 1).refreshDue())
            assertFalse(owner.forAccount("bob", runtime = 1).refreshDue())
            assertTrue(owner.forAccount("bob", runtime = 2).refreshDue())
        }

    @Test
    fun failedRefreshCanRetrySoonerThanSuccessfulRefresh() =
        runTest {
            var elapsed = 0L
            val notices = ChatRelayNotices(now = { elapsed })
            notices.refreshIfDue { false }
            elapsed = 119_999L
            assertFalse(notices.refreshDue())
            elapsed++
            assertTrue(notices.refreshDue())
            notices.refreshIfDue { true }
            elapsed += 15 * 60_000L - 1
            notices.refreshIfDue { error("too soon") }
            assertFalse(notices.refreshDue())
            elapsed++
            assertTrue(notices.refreshDue())
        }

    @Test
    fun treatsRootQuerySpellingsAsEquivalentAndDetectsQueryChanges() {
        val withoutSlash = health(rows = listOf(healthRow("$PRIMARY:443?view=1")))
        val withSlash = health(rows = listOf(healthRow("$PRIMARY/?view=1")))
        val newQuery = health(rows = listOf(healthRow("$PRIMARY/?view=2")))

        assertTrue(relayListChanges(withoutSlash, withSlash).isEmpty())
        assertEquals(
            listOf(RelayListChange(RelayListKind.Inbox, setOf("$PRIMARY?view=2"), setOf("$PRIMARY?view=1"))),
            relayListChanges(withSlash, newQuery),
        )
    }

    @Test
    fun comparesPublishedEmptyInboxAndAllProfileRolesWithoutTreatingDiscoveryAsAChange() {
        val reordered = health(rows = original.rows.reversed() + original.rows.first())
        assertTrue(relayListChanges(original, reordered).isEmpty())
        val rootWithSlash = original.copy(rows = original.rows - healthRow(PRIMARY) + healthRow("$PRIMARY/"))
        assertTrue(relayListChanges(original, rootWithSlash).isEmpty())
        val withPath = health(rows = listOf(healthRow("$PRIMARY/inbox")))
        val withExplicitPort = health(rows = listOf(healthRow("$PRIMARY:443/inbox")))
        assertTrue(relayListChanges(withPath, withExplicitPort).isEmpty())
        val withPathAndSlash = health(rows = listOf(healthRow("$PRIMARY/inbox/")))
        assertEquals(1, relayListChanges(withPath, withPathAndSlash).size)
        val unknownInbox = original.copy(inboxList = RelayListPresenceFfi.UNKNOWN, rows = listOf(profileReader))
        assertTrue(relayListChanges(unknownInbox, original).isEmpty())
        assertTrue(relayListChanges(original, unknownInbox).isEmpty())
        val profileWriter = profileReader.copy(roles = listOf(RelayRoleFfi.WRITE))
        val roleOnly = original.copy(rows = original.rows - profileReader + profileWriter)
        assertTrue(relayListChanges(original, roleOnly).isEmpty())
        val replacementReader = healthRow(REPLACEMENT, roles = listOf(RelayRoleFfi.READ))
        val clearedInboxWithNewReadRelay = health(rows = listOf(replacementReader))
        assertEquals(
            listOf(
                RelayListChange(RelayListKind.Inbox, emptySet(), setOf(PRIMARY, BACKUP)),
                RelayListChange(RelayListKind.Nip65, setOf(REPLACEMENT), setOf(PROFILE)),
            ),
            relayListChanges(original, clearedInboxWithNewReadRelay),
        )
    }

    private companion object {
        const val PRIMARY = "wss://primary.example.com"
        const val BACKUP = "wss://backup.example.com"
        const val REPLACEMENT = "wss://replacement.example.com"
        const val PROFILE = "wss://profile.example.com"
        const val LOCAL = "wss://local-edit.example.com"
        val profileReader = healthRow(PROFILE, roles = listOf(RelayRoleFfi.READ))
        val original = health(rows = listOf(healthRow(PRIMARY), healthRow(BACKUP), profileReader))
        val updated = health(rows = listOf(healthRow(PRIMARY), healthRow(REPLACEMENT), profileReader))
        val inboxChange = RelayListChange(RelayListKind.Inbox, setOf(REPLACEMENT), setOf(BACKUP))
    }
}
