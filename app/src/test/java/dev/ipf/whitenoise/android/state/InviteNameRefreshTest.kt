package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NotificationUpdateFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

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

    @Test
    fun aResolvedNameRewritesTheInviteOnce() {
        val host = FakeHost()
        val refresh = host.refreshWithPostedInvite()
        refresh.schedule("alice", named("Alice"))
        refresh.schedule("alice", named("Alicia"))
        assertEquals(listOf("Alice"), host.rewrites)
    }

    @Test
    fun anotherSendersNameIsIgnored() {
        val host = FakeHost()
        host.refreshWithPostedInvite().schedule("bob", named("Bob"))
        assertEquals(emptyList<String?>(), host.rewrites)
    }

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

    @Test
    fun aStaleInviteIsForgotten() {
        val gone = FakeHost(cardActive = false)
        gone.refreshWithPostedInvite().schedule("alice", named("Alice"))
        val ended = FakeHost(postCurrent = false)
        ended.refreshWithPostedInvite().schedule("alice", named("Alice"))
        assertEquals(emptyList<String?>(), gone.rewrites + ended.rewrites)
    }

    @Test
    fun aDisallowedEnrichmentIsForgotten() {
        val host = FakeHost(enrichmentAllowed = false)
        val refresh = host.refreshWithPostedInvite()
        refresh.schedule("alice", named("Alice"))
        host.enrichmentAllowed = true
        refresh.resumePending()
        assertEquals(emptyList<String?>(), host.rewrites)
    }

    @Test
    fun aRefusedRewriteOfALiveCardIsRetried() {
        val host = FakeHost(posts = false)
        val refresh = host.refreshWithPostedInvite()
        refresh.schedule("alice", named("Alice"))
        host.posts = true
        refresh.schedule("alice", named("Alicia"))
        assertEquals(listOf("Alice", "Alicia"), host.rewrites)
    }

    @Test
    fun aSpentCorrectionPermitForgetsTheInvite() {
        val host = FakeHost()
        val permit = NotificationLateCorrectionPermit()
        runBlocking { permit.acquire() }
        permit.complete(true)
        host.refreshWithPostedInvite(permit).schedule("alice", named("Alice"))
        assertEquals(emptyList<String?>(), host.rewrites)
    }

    @Test
    fun clearingForgetsPostedInvites() {
        val host = FakeHost()
        val refresh = host.refreshWithPostedInvite()
        refresh.clear()
        refresh.schedule("alice", named("Alice"))
        assertEquals(emptyList<String?>(), host.rewrites)
    }

    private inner class FakeHost(
        var locked: Boolean = false,
        private val cardActive: Boolean = true,
        private val postCurrent: Boolean = true,
        var enrichmentAllowed: Boolean = true,
        var posts: Boolean = true,
    ) : InviteNameRefreshHost {
        val rewrites = mutableListOf<String?>()
        override val screenLocked get() = locked

        override fun launch(block: suspend () -> Unit) = runBlocking { block() }

        override fun isPostCurrent(
            update: NotificationUpdateFfi,
            postEpoch: Long,
            accountCacheEpoch: Long,
            engineMuted: Boolean,
        ) = postCurrent

        override fun isEnrichmentAllowed(
            update: NotificationUpdateFfi,
            postEpoch: Long,
            accountCacheEpoch: Long,
            engineMuted: Boolean,
        ) = enrichmentAllowed

        override fun isInviteCardActive(update: NotificationUpdateFfi) = cardActive

        override suspend fun rewriteInviteCard(
            update: NotificationUpdateFfi,
            resolvedProfileName: String?,
            postEpoch: Long,
            accountCacheEpoch: Long,
            engineMuted: Boolean,
            isCandidateCurrent: () -> Boolean,
        ): Boolean {
            rewrites += resolvedProfileName
            return posts
        }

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

    private fun named(name: String) = ProfilePresentation(displayName = name, avatarUrl = null)
}
