package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.state.GroupInviteNotificationIdentityRefreshStore.RefreshCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GroupInviteNotificationIdentityRefreshStoreTest {
    @Test
    fun refreshStoreDoesNotRetainProtocolNotificationUpdates() {
        val retainedFieldTypes =
            GroupInviteNotificationIdentityRefreshStore::class.java.declaredClasses
                .flatMap { it.declaredFields.toList() }
                .map { it.type }
        assertFalse(NotificationUpdateFfi::class.java in retainedFieldTypes)
    }

    @Test
    fun resolvedProfileSelectsOnlyMatchingInviteAndDoesNotRepeatAfterRefresh() {
        val (store, aliceInvite) = storeWithAlice()
        store.rememberPosted(identity(update("bob-invite", "Bob")), displayedName = null)
        val candidate = store.refreshCandidates("alice", resolvedName = "Alice").single()
        assertEquals(identity(aliceInvite), candidate.identity)
        assertTrue(store.refreshCandidates("ALICE", resolvedName = "Alice").isEmpty())
        store.forget(candidate)
        assertTrue(store.refreshCandidates("ALICE", resolvedName = "Alice").isEmpty())
    }

    @Test
    fun coordinatorFailureHandsTheSharedStorePermitToTheProfileLane() =
        runTest {
            val store = GroupInviteNotificationIdentityRefreshStore()
            val invite = update("alice-invite", "Alice")
            val sharedPermit = NotificationLateCorrectionPermit()
            store.rememberPosted(
                identity = identity(invite),
                displayedName = null,
                postEpoch = 11L,
                accountCacheEpoch = 12L,
                engineMuted = true,
                lateCorrectionPermit = sharedPermit,
            )
            val candidate = refreshCandidate(store)
            assertTrue(sharedPermit.acquire())
            val profileClaim = async { candidate.lateCorrectionPermit.acquire() }
            runCurrent()
            assertFalse(profileClaim.isCompleted)
            sharedPermit.complete(written = false)
            runCurrent()
            assertTrue(profileClaim.await())
            candidate.lateCorrectionPermit.complete(written = true)
            assertEquals(11L, candidate.postEpoch)
            assertEquals(12L, candidate.accountCacheEpoch)
            assertTrue(candidate.engineMuted)
        }

    @Test
    fun profileSuccessConsumesTheSharedStorePermitBeforeContent() =
        runTest {
            val store = GroupInviteNotificationIdentityRefreshStore()
            val sharedPermit = NotificationLateCorrectionPermit()
            store.rememberPosted(identity(update("alice-invite", "Alice")), null, lateCorrectionPermit = sharedPermit)
            val candidate = refreshCandidate(store)
            assertTrue(candidate.lateCorrectionPermit.acquire())
            val contentClaim = async { sharedPermit.acquire() }
            runCurrent()
            assertFalse(contentClaim.isCompleted)
            candidate.lateCorrectionPermit.complete(written = true)
            runCurrent()
            assertFalse(contentClaim.await())
        }

    @Test
    fun accountCacheClearDropsPendingInviteIdentityAndClaims() {
        val (store, invite) = storeWithAlice()
        assertRefreshCandidate(store, invite)
        store.clear()
        assertTrue(store.claimPendingRefreshes().isEmpty())
        assertTrue(store.refreshCandidates("Alice", resolvedName = "Alice").isEmpty())
    }

    @Test
    fun repostingTheSameInviteKeySupersedesAnOlderRefreshCandidate() {
        val (store, invite) = storeWithAlice()
        val oldCandidate = store.refreshCandidates("Alice", resolvedName = "Alice v1").single()
        store.rememberPosted(identity(invite), displayedName = "Alice v1")
        val newCandidate = store.refreshCandidates("Alice", resolvedName = "Alice v2").single()
        assertFalse(store.isCurrent(oldCandidate))
        assertTrue(store.isCurrent(newCandidate))
        store.release(oldCandidate)
        store.forget(oldCandidate)
        assertTrue(store.isCurrent(newCandidate))
        assertTrue(store.claimPendingRefreshes().isEmpty())
    }

    @Test
    fun failedRefreshCanBeRetried() {
        val (store, invite) = storeWithAlice()
        store.release(refreshCandidate(store))
        assertRefreshCandidate(store, invite)
    }

    @Test
    fun thrownRefreshReleasesClaimForRetry() =
        runTest {
            val (store, invite) = storeWithAlice()
            val candidate = refreshCandidate(store)
            val failure = runCatching { store.runClaimedRefresh(candidate) { error("lookup failed") } }
            assertTrue(failure.exceptionOrNull() is IllegalStateException)
            assertRefreshCandidate(store, invite)
        }

    @Test
    fun cancelledRefreshReleasesClaimForRetry() =
        runTest {
            val (store, invite) = storeWithAlice()
            val candidate = refreshCandidate(store)
            val failure =
                runCatching { store.runClaimedRefresh(candidate) { throw CancellationException("refresh cancelled") } }
            assertTrue(failure.exceptionOrNull() is CancellationException)
            assertRefreshCandidate(store, invite)
        }

    @Test
    fun normallyCompletedRefreshKeepsTheBlocksExplicitRetryDisposition() =
        runTest {
            val (store, invite) = storeWithAlice()
            val candidate = refreshCandidate(store)
            store.runClaimedRefresh(candidate) { store.release(candidate) }
            assertRefreshCandidate(store, invite)
        }

    @Test
    fun nonInviteUpdatesAreNeverTracked() {
        val nonInvite = update("message", "Alice").copy(trigger = NotificationTriggerFfi.NEW_MESSAGE)
        assertTrue(
            postedGroupInviteIdentity(nonInvite, posted = true, redactContent = false, displayedName = null) == null,
        )
    }

    private fun storeWithAlice(): Pair<GroupInviteNotificationIdentityRefreshStore, NotificationUpdateFfi> {
        val store = GroupInviteNotificationIdentityRefreshStore()
        val invite = update("alice-invite", "Alice")
        store.rememberPosted(identity(invite), displayedName = null)
        return store to invite
    }

    private fun assertRefreshCandidate(
        store: GroupInviteNotificationIdentityRefreshStore,
        invite: NotificationUpdateFfi,
    ) {
        assertEquals(
            listOf(identity(invite)),
            store.refreshCandidates("Alice", resolvedName = "Alice").map { it.identity },
        )
    }

    private fun refreshCandidate(store: GroupInviteNotificationIdentityRefreshStore): RefreshCandidate =
        store.refreshCandidates("Alice", resolvedName = "Alice").single()

    private fun identity(update: NotificationUpdateFfi): GroupInviteNotificationIdentity =
        requireNotNull(
            postedGroupInviteIdentity(update = update, posted = true, redactContent = false, displayedName = null),
        ).identity

    private fun update(
        notificationKey: String,
        senderAccountIdHex: String,
    ) = stateBNotificationUpdate().copy(
        notificationKey = notificationKey,
        conversationKey = "conversation:account:group",
        trigger = NotificationTriggerFfi.GROUP_INVITE,
        accountRef = "account",
        accountIdHex = "self",
        groupIdHex = "group",
        sender = NotificationUserFfi(senderAccountIdHex, displayName = null, pictureUrl = null),
    )
}
