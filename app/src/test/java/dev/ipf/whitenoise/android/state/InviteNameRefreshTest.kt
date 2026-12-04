package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NotificationUpdateFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** The invite-name refresh's own decisions: when a posted invite is rewritten, deferred, retried or forgotten. */
class InviteNameRefreshTest {
    private val identity =
        GroupInviteNotificationIdentity(
            notificationKey = "invite:account-a:group-a",
            accountRef = "account-a",
            groupIdHex = "group-a",
            groupName = "Group",
            senderAccountIdHex = "alice",
            receiverAccountIdHex = "self",
            receiverDisplayName = "Me",
        )

    /** A resolved name rewrites the posted invite once, and a later name finds nothing left to correct. */
    @Test
    fun aResolvedNameRewritesTheInviteOnce() {
        val host = FakeHost()
        val refresh = host.refreshWithPostedInvite()

        refresh.schedule("alice", named("Alice"))
        refresh.schedule("alice", named("Alicia"))

        assertEquals(listOf("Alice"), host.rewrites)
    }

    /** A name for a different sender leaves the invite alone. */
    @Test
    fun anotherSendersNameIsIgnored() {
        val host = FakeHost()
        host.refreshWithPostedInvite().schedule("bob", named("Bob"))

        assertEquals(emptyList<String?>(), host.rewrites)
    }

    /** A name that resolves behind the app lock waits, and is written once the lock lifts. */
    @Test
    fun aLockedRefreshWaitsForUnlock() {
        val host = FakeHost(locked = true)
        val refresh = host.refreshWithPostedInvite()

        refresh.schedule("alice", named("Alice"))
        assertEquals(emptyList<String?>(), host.rewrites)

        host.locked = false
        refresh.resumePending()
        assertEquals(listOf("Alice"), host.rewrites)
    }

    /** An invite whose card left the tray, or whose generation ended, is forgotten without a write. */
    @Test
    fun aStaleInviteIsForgotten() {
        val gone = FakeHost(cardActive = false)
        gone.refreshWithPostedInvite().schedule("alice", named("Alice"))
        val ended = FakeHost(postCurrent = false)
        ended.refreshWithPostedInvite().schedule("alice", named("Alice"))

        assertEquals(emptyList<String?>(), gone.rewrites + ended.rewrites)
    }

    /** An invite whose enrichment is no longer allowed is forgotten, so unlocking later writes nothing. */
    @Test
    fun aDisallowedEnrichmentIsForgotten() {
        val host = FakeHost(enrichmentAllowed = false)
        val refresh = host.refreshWithPostedInvite()

        refresh.schedule("alice", named("Alice"))
        host.enrichmentAllowed = true
        refresh.resumePending()

        assertEquals(emptyList<String?>(), host.rewrites)
    }

    /** A rewrite the platform refused while the card still shows is retried with the next name. */
    @Test
    fun aRefusedRewriteOfALiveCardIsRetried() {
        val host = FakeHost(posts = false)
        val refresh = host.refreshWithPostedInvite()

        refresh.schedule("alice", named("Alice"))
        host.posts = true
        refresh.schedule("alice", named("Alicia"))

        assertEquals(listOf("Alice", "Alicia"), host.rewrites)
    }

    /** A first post that already used the shared late-correction permit leaves no rewrite for the name. */
    @Test
    fun aSpentCorrectionPermitForgetsTheInvite() {
        val host = FakeHost()
        val permit = NotificationLateCorrectionPermit()
        runBlocking { permit.acquire() }
        permit.complete(true)
        val refresh = host.refreshWithPostedInvite(permit)

        refresh.schedule("alice", named("Alice"))

        assertEquals(emptyList<String?>(), host.rewrites)
    }

    /** Clearing at an account-cache boundary forgets every posted invite. */
    @Test
    fun clearingForgetsPostedInvites() {
        val host = FakeHost()
        val refresh = host.refreshWithPostedInvite()

        refresh.clear()
        refresh.schedule("alice", named("Alice"))

        assertEquals(emptyList<String?>(), host.rewrites)
    }

    /** A host whose fences answer from fixed flags, running launched work at once and recording rewrites. */
    private inner class FakeHost(
        var locked: Boolean = false,
        private val cardActive: Boolean = true,
        private val postCurrent: Boolean = true,
        var enrichmentAllowed: Boolean = true,
        var posts: Boolean = true,
    ) : InviteNameRefreshHost {
        val rewrites = mutableListOf<String?>()
        override val screenLocked get() = locked

        /** Runs [block] to completion before returning. */
        override fun launch(block: suspend () -> Unit) = runBlocking { block() }

        /** [postCurrent]. */
        override fun isPostCurrent(
            update: NotificationUpdateFfi,
            postEpoch: Long,
            accountCacheEpoch: Long,
            engineMuted: Boolean,
        ) = postCurrent

        /** [enrichmentAllowed]. */
        override fun isEnrichmentAllowed(
            update: NotificationUpdateFfi,
            postEpoch: Long,
            accountCacheEpoch: Long,
            engineMuted: Boolean,
        ) = enrichmentAllowed

        /** [cardActive]. */
        override fun isInviteCardActive(update: NotificationUpdateFfi) = cardActive

        /** Records [resolvedProfileName] and reports [posts]. */
        override suspend fun rewriteInviteCard(
            update: NotificationUpdateFfi,
            resolvedProfileName: String?,
            postEpoch: Long,
            accountCacheEpoch: Long,
            engineMuted: Boolean,
            isCandidateCurrent: () -> Boolean,
        ): InviteNotificationIdentityRefreshResult {
            rewrites += resolvedProfileName
            return InviteNotificationIdentityRefreshResult(posts, resolvedProfileName, contentRedacted = false)
        }

        /** A refresh holding one posted invite from alice whose name was not yet known. */
        fun refreshWithPostedInvite(permit: NotificationLateCorrectionPermit? = null): InviteNameRefresh =
            InviteNameRefresh(this).also {
                it.rememberPosted(
                    identity,
                    displayedName = null,
                    postEpoch = 1L,
                    accountCacheEpoch = 1L,
                    engineMuted = false,
                    lateCorrectionPermit = permit ?: NotificationLateCorrectionPermit(),
                )
            }
    }

    /** A resolved presentation carrying [name]. */
    private fun named(name: String) = ProfilePresentation(displayName = name, avatarUrl = null)
}
