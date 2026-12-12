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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationAvatarPreWarmTriggerTest {
    @Test
    fun identityBitmapFollowsTheConversationKind() {
        val sender = pixel()
        val group = pixel()
        val warmed = PreWarmedNotificationAvatars(null, null, senderAvatarBitmap = sender, groupAvatarBitmap = group)
        assertSame(sender, warmed.conversationBitmap(isDm = true))
        assertSame(group, warmed.conversationBitmap(isDm = false))
        val senderOnly = PreWarmedNotificationAvatars(null, null, senderAvatarBitmap = sender)
        assertNull("a group never borrows the sender's face", senderOnly.conversationBitmap(isDm = false))
    }

    @Test
    fun storedChatListPictureComesBeforeTheSenderAndGroupPictures() {
        val stored = pixel()
        val warmed = PreWarmedNotificationAvatars(null, null, pixel(), pixel(), storedConversationBitmap = stored)
        assertSame(stored, warmed.conversationBitmap(isDm = true))
        assertSame(stored, warmed.conversationBitmap(isDm = false))
    }

    @Test
    fun dmPreWarmUsesTheNotificationPayloadBeforeProfileMaterialization() {
        val target = notificationAvatarPreWarmTarget(update(true, "https://example.com/alice.png"), false)
        assertEquals("alice", target.senderAccountIdHex)
        assertEquals("https://example.com/alice.png", target.senderAvatarUrl)
        assertEquals(false, target.resolveGroupAvatar)
        assertEquals(true, target.preWarmRemoteImages)
    }

    @Test
    fun groupPreWarmWarmsTheMemberAndTheGroupAvatar() {
        val target = notificationAvatarPreWarmTarget(update(false, "https://example.com/alice.png"), true)
        assertEquals("alice", target.senderAccountIdHex)
        assertEquals("https://example.com/alice.png", target.senderAvatarUrl)
        assertEquals(true, target.resolveGroupAvatar)
        assertEquals(false, target.preWarmRemoteImages)
    }

    @Test
    fun reactionPreWarmWarmsOnlyThePersonWhoReacted() {
        val target =
            notificationAvatarPreWarmTarget(update(false, "https://example.com/alice.png", reactionEmoji = "👍"), false)
        assertEquals("alice", target.senderAccountIdHex)
        assertEquals("https://example.com/alice.png", target.senderAvatarUrl)
        assertEquals(false, target.resolveGroupAvatar)
    }

    @Test
    fun groupCoordinatorResolvesTheMemberAndTheGroup() =
        runBlocking {
            var senderReads = 0
            var groupReads = 0
            val coordinator =
                NotificationAvatarCoordinator(
                    appLocked = { false },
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
            val warmed = coordinator.preWarm(update(false, "https://example.com/payload.png"), engineMuted = false)
            assertEquals(1, senderReads)
            assertEquals(1, groupReads)
            assertEquals("https://example.com/member.png", warmed.senderAvatarUrl)
            coordinator.preWarm(update(false, "https://example.com/payload.png", reactionEmoji = "👍"), false)
            assertEquals("a reaction resolves its reactor", 2, senderReads)
            assertEquals("and never the group", 1, groupReads)
        }

    @Test
    fun lateSourcesKeepSenderPicturesForEveryConversation() {
        val picture = pixel()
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

    @Test
    fun preWarmEligibilityRequiresAPostableMessagingNotification() {
        val message = update(isDm = true, pictureUrl = null)
        assertTrue(shouldPreWarmNotificationAvatars(message, shouldPost = true, canPost = true))
        assertFalse(shouldPreWarmNotificationAvatars(message, shouldPost = false, canPost = true))
        assertFalse(shouldPreWarmNotificationAvatars(message, shouldPost = true, canPost = false))
        assertFalse(shouldPreWarmNotificationAvatars(update(true, null, isFromSelf = true), true, true))
        assertTrue(
            "a reaction card warms the person who reacted (#3635)",
            shouldPreWarmNotificationAvatars(update(true, null, reactionEmoji = "👍"), true, true),
        )
        assertFalse(
            shouldPreWarmNotificationAvatars(update(false, null, NotificationTriggerFfi.GROUP_INVITE), true, true),
        )
    }

    private fun pixel() = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

    private fun update(
        isDm: Boolean,
        pictureUrl: String?,
        trigger: NotificationTriggerFfi = NotificationTriggerFfi.NEW_MESSAGE,
        reactionEmoji: String? = null,
        isFromSelf: Boolean = false,
    ) = stateBNotificationUpdate().copy(
        notificationKey = "message:account-a:message-a",
        trigger = trigger,
        accountIdHex = "account-id-a",
        groupIdHex = "group-a",
        isDm = isDm,
        messageIdHex = "message-a",
        sender = NotificationUserFfi("alice", "Alice", pictureUrl),
        receiver = NotificationUserFfi("bob", "Bob", null),
        previewText = "hello",
        reactionEmoji = reactionEmoji,
        isFromSelf = isFromSelf,
    )
}
