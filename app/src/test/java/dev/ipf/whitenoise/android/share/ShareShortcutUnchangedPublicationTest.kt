package dev.ipf.whitenoise.android.share

import android.graphics.Bitmap
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.notifications.ConversationShortcutWrites
import dev.ipf.whitenoise.android.notifications.InFlightConversationShortcuts
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.setEnabled
import dev.ipf.whitenoise.android.state.ChatListItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #4847: every settled chat-list change asks for a Direct Share publication, so a publication whose shortcuts match
 * what this process last handed Android, and that Android still holds, must not call `setDynamicShortcuts` again.
 * Anything that changes what would be published, or what Android holds, must still publish.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShareShortcutUnchangedPublicationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val platform = FakeDynamicShortcuts()
    private var picture: Bitmap? = null
    private val publisher =
        ShareShortcutPublisher(
            context = context,
            maxShortcutCount = { 8 },
            setDynamicShortcuts = platform::set,
            avatarOverride = { _, _ -> (picture != null) to picture },
            existingShortcuts = { platform.held },
            dynamicShortcuts = { platform.held },
            cardShortcutIds = { platform.cards },
        )

    /** Leaves no platform shortcut or kept card publication behind for the next scenario. */
    @After
    fun tearDown() {
        runBlocking { NotificationPreviewPreferences.setEnabled(context, true, scrub = { true }) }
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        InFlightConversationShortcuts.clearForTests()
    }

    /** Two publications from an identical chat list replace the dynamic set once. */
    @Test
    fun identicalChatListPublishesOnce() {
        publish(chats("g1", "g2"))
        publish(chats("g1", "g2"))

        assertEquals(1, platform.writes)
    }

    /** A renamed chat publishes again. */
    @Test
    fun titleChangePublishesAgain() {
        publish(chats("g1", "g2"))
        publish(listOf(chat("g1", pending = false, name = "Renamed"), chat("g2", pending = false)))

        assertEquals(2, platform.writes)
    }

    /** A new recency order publishes again, so the share sheet ranks chats as the chat list does. */
    @Test
    fun orderChangePublishesAgain() {
        publish(chats("g1", "g2"))
        publish(chats("g2", "g1"))

        assertEquals(2, platform.writes)
        assertEquals(listOf("g2", "g1").map { conversationShortcutId(ACCOUNT, it) }, platform.held.map { it.id })
    }

    /** A different picture object for a chat publishes again, even though the readback carries no icon. */
    @Test
    fun avatarIdentityChangePublishesAgain() {
        picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        publish(chats("g1"))
        picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        publish(chats("g1"))

        assertEquals(2, platform.writes)
    }

    /** A live card that starts or stops holding a shortcut changes what must be retained, so it publishes again. */
    @Test
    fun liveCardRetentionChangePublishesAgain() {
        val card = cardShortcut("card-group")
        publish(chats("g1"))
        platform.held += card
        platform.cards = setOf(card.id)
        publish(chats("g1"))
        platform.cards = emptySet()
        publish(chats("g1"))

        assertEquals(3, platform.writes)
    }

    /** A preview-policy change publishes again, so hidden previews turn the shortcuts generic. */
    @Test
    fun previewPolicyChangePublishesAgain() =
        runBlocking {
            publish(chats("g1"))
            NotificationPreviewPreferences.setEnabled(context, false, scrub = { true })
            publish(chats("g1"))

            assertEquals(2, platform.writes)
        }

    /**
     * A notification post that pushes its own copy of a published shortcut, with a picture the readback cannot show,
     * forces the next publication even though the platform still lists the same ids.
     */
    @Test
    fun notificationPushBetweenPublicationsPublishesAgain() {
        publish(chats("g1"))
        assertTrue(ConversationShortcutWrites.push(context, cardShortcut("g1")))
        publish(chats("g1"))

        assertEquals(2, platform.writes)
    }

    /** A shortcut Android no longer holds, removed by another path, is published again. */
    @Test
    fun shortcutMissingFromThePlatformPublishesAgain() {
        publish(chats("g1", "g2"))
        platform.held = platform.held.drop(1)
        publish(chats("g1", "g2"))

        assertEquals(2, platform.writes)
    }

    /** Publishes [chats] for [ACCOUNT] with each chat's group name as its title. */
    private fun publish(chats: List<ChatListItem>) = publisher.publish(ACCOUNT, chats) { it.group.name }

    /** Recent chats in the given order. */
    private fun chats(vararg groupIds: String) = groupIds.map { chat(it, pending = false) }

    /** A conversation shortcut for [groupId] as the card presenter publishes it under the current preview policy. */
    private fun cardShortcut(groupId: String): ShortcutInfoCompat =
        checkNotNull(
            buildShareShortcut(
                context,
                ShareShortcutTarget(ACCOUNT, groupId, groupId),
                previewToken = NotificationPreviewPreferences.capture(context),
            ),
        )

    /** Android's dynamic shortcut inventory as the publisher sees it, counting each replacement of the set. */
    private class FakeDynamicShortcuts {
        var held = emptyList<ShortcutInfoCompat>()
        var cards = emptySet<String>()
        var writes = 0

        /** Replaces the held set, as `setDynamicShortcuts` does. */
        fun set(shortcuts: List<ShortcutInfoCompat>) {
            writes++
            held = shortcuts
        }
    }

    private companion object {
        const val ACCOUNT = "acct"
    }
}
