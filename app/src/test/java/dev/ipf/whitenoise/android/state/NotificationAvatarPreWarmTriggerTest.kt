package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUserFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which avatars a notification warms before posting, and which warmed bitmap becomes the card's identity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationAvatarPreWarmTriggerTest {
    /** #3311: a direct chat's identity image is the sender's picture, and a group's comes only from the group. */
    @Test
    fun identityBitmapFollowsTheConversationKind() {
        val sender = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val group = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val warmed = PreWarmedNotificationAvatars(null, null, senderAvatarBitmap = sender, groupAvatarBitmap = group)
        assertSame(sender, warmed.conversationBitmap(isDm = true))
        assertSame(group, warmed.conversationBitmap(isDm = false))
        val senderOnly = PreWarmedNotificationAvatars(null, null, senderAvatarBitmap = sender)
        assertNull("a group never borrows the sender's face", senderOnly.conversationBitmap(isDm = false))
    }

    /** #3635: the picture the chat list shows for the row comes first, for a direct chat as for a group. */
    @Test
    fun storedChatListPictureComesBeforeTheSenderAndGroupPictures() {
        val stored = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val sender = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val group = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val warmed = PreWarmedNotificationAvatars(null, null, sender, group, storedConversationBitmap = stored)
        assertSame(stored, warmed.conversationBitmap(isDm = true))
        assertSame(stored, warmed.conversationBitmap(isDm = false))
    }

    @Test
    fun dmPreWarmUsesTheNotificationPayloadBeforeProfileMaterialization() {
        val target =
            notificationAvatarPreWarmTarget(
                update = update(isDm = true, pictureUrl = "https://example.com/alice.png"),
                remoteAvatarFetchLocked = false,
            )
        assertEquals("alice", target.senderAccountIdHex)
        assertEquals("https://example.com/alice.png", target.senderAvatarUrl)
        assertEquals(false, target.resolveGroupAvatar)
        assertEquals(true, target.preWarmRemoteImages)
    }

    /** #3635: a group message warms its member's picture as well as the group's. */
    @Test
    fun groupPreWarmWarmsTheMemberAndTheGroupAvatar() {
        val target =
            notificationAvatarPreWarmTarget(
                update = update(isDm = false, pictureUrl = "https://example.com/alice.png"),
                remoteAvatarFetchLocked = true,
            )
        assertEquals("alice", target.senderAccountIdHex)
        assertEquals("https://example.com/alice.png", target.senderAvatarUrl)
        assertEquals(true, target.resolveGroupAvatar)
        assertEquals(false, target.preWarmRemoteImages)
    }

    /** #3635: a reaction card draws only the person who reacted, so its warmup skips the group picture. */
    @Test
    fun reactionPreWarmWarmsOnlyThePersonWhoReacted() {
        val target =
            notificationAvatarPreWarmTarget(
                update = update(isDm = false, pictureUrl = "https://example.com/alice.png", reactionEmoji = "👍"),
                remoteAvatarFetchLocked = false,
            )
        assertEquals("alice", target.senderAccountIdHex)
        assertEquals("https://example.com/alice.png", target.senderAvatarUrl)
        assertEquals(false, target.resolveGroupAvatar)
    }

    /** Group post-write warmup resolves both the member's profile picture and the group's. */
    @Test
    fun groupCoordinatorResolvesTheMemberAndTheGroup() =
        runBlocking {
            var senderReads = 0
            var groupReads = 0
            val coordinator =
                NotificationAvatarCoordinator(
                    remoteAvatarFetchLocked = { false },
                    shouldPost = { _, _ -> true },
                    canPost = { true },
                    senderAvatarUrl = {
                        senderReads += 1
                        "https://example.com/member.png"
                    },
                    groupAvatarUrl = {
                        groupReads += 1
                        null
                    },
                )
            val groupMessage = update(isDm = false, pictureUrl = "https://example.com/payload.png")
            val warmed = coordinator.preWarm(groupMessage, engineMuted = false)
            assertEquals(1, senderReads)
            assertEquals(1, groupReads)
            assertEquals("https://example.com/member.png", warmed.senderAvatarUrl)
            val reaction = update(isDm = false, pictureUrl = "https://example.com/payload.png", reactionEmoji = "👍")
            coordinator.preWarm(reaction, engineMuted = false)
            assertEquals("a reaction resolves its reactor", 2, senderReads)
            assertEquals("and never the group", 1, groupReads)
        }

    /** Locked coordinator resolves neither sender nor group URLs and returns no remote URLs (#5394). */
    @Test
    fun lockedCoordinatorSkipsSenderAndGroupRemoteResolution() =
        runBlocking {
            var senderReads = 0
            var groupReads = 0
            val coordinator =
                NotificationAvatarCoordinator(
                    remoteAvatarFetchLocked = { true },
                    shouldPost = { _, _ -> true },
                    canPost = { true },
                    senderAvatarUrl = {
                        senderReads += 1
                        "https://example.com/member.png"
                    },
                    groupAvatarUrl = {
                        groupReads += 1
                        "https://example.com/group.png"
                    },
                )
            val warmed =
                coordinator.preWarm(
                    update(isDm = false, pictureUrl = "https://example.com/payload.png"),
                    engineMuted = false,
                )
            assertEquals(0, senderReads)
            assertEquals(0, groupReads)
            assertNull(warmed.senderAvatarUrl)
            assertNull(warmed.groupAvatarUrl)
        }

    /** Locking mid-prewarm prevents subsequent group lookup and strips remote URLs from the result (#5394). */
    @Test
    fun midFlightLockDropsRemoteUrlsAndSkipsRemainingLookups() =
        runBlocking {
            var locked = false
            var groupReads = 0
            val coordinator =
                NotificationAvatarCoordinator(
                    remoteAvatarFetchLocked = { locked },
                    shouldPost = { _, _ -> true },
                    canPost = { true },
                    senderAvatarUrl = {
                        locked = true
                        "https://example.com/member.png"
                    },
                    groupAvatarUrl = {
                        groupReads += 1
                        "https://example.com/group.png"
                    },
                )
            val warmed =
                coordinator.preWarm(
                    update(isDm = false, pictureUrl = null),
                    engineMuted = false,
                )
            assertEquals(0, groupReads)
            assertNull(warmed.senderAvatarUrl)
            assertNull(warmed.groupAvatarUrl)
        }

    /** #3635: every card's late work keeps its sender picture, and a reaction card has no conversation slot. */
    @Test
    fun lateSourcesKeepSenderPicturesForEveryConversation() {
        val picture = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val ready = PreWarmedNotificationAvatars(null, null, senderAvatarBitmap = picture)
        val warmed = PreWarmedNotificationAvatars("https://example.com/member.png", "https://example.com/group.png")
        val group = ready.lateIdentitySources(warmed, isDm = false)
        assertSame(picture, group.senderBitmap)
        assertEquals(warmed.senderAvatarUrl, group.senderUrl)
        assertNull("a group never borrows the sender's face", group.conversationBitmap)
        assertEquals(warmed.groupAvatarUrl, group.conversationUrl)
        val reaction = ready.lateIdentitySources(warmed, isDm = false, reactorOnly = true)
        assertSame(picture, reaction.senderBitmap)
        assertEquals(warmed.senderAvatarUrl, reaction.senderUrl)
        assertNull(reaction.conversationBitmap)
        assertNull(reaction.conversationUrl)
        val dm = ready.lateIdentitySources(warmed, isDm = true)
        assertSame(picture, dm.senderBitmap)
        assertSame(picture, dm.conversationBitmap)
        assertEquals(warmed.senderAvatarUrl, dm.senderUrl)
        assertEquals(warmed.senderAvatarUrl, dm.conversationUrl)
    }

    /** Only another person's postable message or reaction warms pictures; self, invites and blocked posts never do. */
    @Test
    fun preWarmEligibilityRequiresAPostableMessagingNotification() {
        val message = update(isDm = true, pictureUrl = null)
        assertTrue(shouldPreWarmNotificationAvatars(message, shouldPost = true, canPost = true))
        assertFalse(shouldPreWarmNotificationAvatars(message, shouldPost = false, canPost = true))
        assertFalse(shouldPreWarmNotificationAvatars(message, shouldPost = true, canPost = false))
        assertFalse(
            shouldPreWarmNotificationAvatars(
                update(isDm = true, pictureUrl = null, isFromSelf = true),
                shouldPost = true,
                canPost = true,
            ),
        )
        assertTrue(
            "a reaction card warms the person who reacted (#3635)",
            shouldPreWarmNotificationAvatars(
                update(isDm = true, pictureUrl = null, reactionEmoji = "👍"),
                shouldPost = true,
                canPost = true,
            ),
        )
        assertFalse(
            shouldPreWarmNotificationAvatars(
                update(isDm = false, pictureUrl = null, trigger = NotificationTriggerFfi.GROUP_INVITE),
                shouldPost = true,
                canPost = true,
            ),
        )
    }

    /** Builds a notification update with the given DM flag, picture, trigger, reaction and sender. */
    private fun update(
        isDm: Boolean,
        pictureUrl: String?,
        trigger: NotificationTriggerFfi = NotificationTriggerFfi.NEW_MESSAGE,
        reactionEmoji: String? = null,
        isFromSelf: Boolean = false,
    ) = stateBNotificationUpdate().copy(
        notificationKey = "message:account-a:message-a",
        trigger = trigger,
        trafficClass = dev.ipf.marmotkit.NotificationTrafficClassFfi.STANDARD,
        accountIdHex = "account-id-a",
        groupIdHex = "group-a",
        isDm = isDm,
        messageIdHex = "message-a",
        sender = NotificationUserFfi(accountIdHex = "alice", displayName = "Alice", pictureUrl = pictureUrl),
        receiver = NotificationUserFfi(accountIdHex = "bob", displayName = "Bob", pictureUrl = null),
        previewText = "hello",
        reactionEmoji = reactionEmoji,
        isFromSelf = isFromSelf,
    )
}
