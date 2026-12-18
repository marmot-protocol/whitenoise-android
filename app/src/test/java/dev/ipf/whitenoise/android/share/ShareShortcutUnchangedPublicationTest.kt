package dev.ipf.whitenoise.android.share

import android.graphics.Bitmap
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.notifications.ConversationShortcutWrites
import dev.ipf.whitenoise.android.notifications.InFlightConversationShortcuts
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.PictureIdentity
import dev.ipf.whitenoise.android.notifications.ShortcutFingerprint
import dev.ipf.whitenoise.android.notifications.ShortcutPublicationReceipt
import dev.ipf.whitenoise.android.notifications.clearRevokedConversationShortcutsForAccount
import dev.ipf.whitenoise.android.notifications.directShareConversationShortcutId
import dev.ipf.whitenoise.android.notifications.setEnabled
import dev.ipf.whitenoise.android.notifications.shortcutFingerprint
import dev.ipf.whitenoise.android.state.ChatListItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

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
            dynamicShortcuts = platform::read,
            cardShortcutIds = { platform.cards },
            unchangedInputWindowMillis = 0,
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
        assertEquals(
            listOf("g2", "g1").map { directShareConversationShortcutId(ACCOUNT, it) },
            platform.held.map { it.id },
        )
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
        val readsBeforeSkip = platform.reads
        publish(chats("g1"))
        assertEquals("one dynamic-set read serves retention and the skip", 1, platform.reads - readsBeforeSkip)
        platform.cards = emptySet()
        publish(chats("g1"))

        assertEquals(3, platform.writes)
    }

    /** A write Android rejects, as a rate-limited one, is not remembered, so the next refresh retries it. */
    @Test
    fun rejectedWriteIsRetriedByTheNextRefresh() {
        publish(chats("g1"))
        platform.accepts = false
        publish(listOf(chat("g1", pending = false, name = "Renamed")))
        platform.accepts = true
        publish(listOf(chat("g1", pending = false, name = "Renamed")))

        assertEquals(3, platform.writes)
        assertEquals("Renamed", platform.held.single().longLabel)
    }

    /** A dynamic shortcut this process did not publish, added by another path, is replaced by the next refresh. */
    @Test
    fun extraShortcutOnThePlatformPublishesAgain() {
        publish(chats("g1"))
        platform.held += cardShortcut("other-group")
        publish(chats("g1"))

        assertEquals(2, platform.writes)
    }

    /** An account switch or a sign-out forgets what was published, so the next identical refresh publishes again. */
    @Test
    fun accountSwitchAndSignOutForgetThePublication() {
        publish(chats("g1"))
        InFlightConversationShortcuts.forgetAllPublished()
        publish(chats("g1"))
        clearRevokedConversationShortcutsForAccount(context, ACCOUNT, includeUnscopedLegacy = false)
        publish(chats("g1"))

        assertEquals(3, platform.writes)
    }

    /** A remembered picture whose reference is cleared, as a collected one's is, never matches again. */
    @Test
    fun clearedPictureReferenceForcesARepublish() {
        val receipt = ShortcutPublicationReceipt<ShortcutFingerprint>(ConversationShortcutWrites::shared)
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val shortcut = cardShortcut("g1")
        val reference = WeakReference<Any>(bitmap)
        receipt.record(shortcutFingerprint(shortcut, null).copy(picture = PictureIdentity(reference)))
        assertTrue("the same live picture matches", receipt.matches(shortcutFingerprint(shortcut, bitmap)))

        reference.clear()

        assertFalse("a cleared picture matches nothing", receipt.matches(shortcutFingerprint(shortcut, bitmap)))
    }

    /**
     * What the publisher remembers holds only plain values, reaching a chat's decoded picture through nothing but a
     * weak reference, so it never keeps the picture or any shortcut alive outside the avatar cache's budget.
     */
    @Test
    fun rememberedPublicationHoldsNoPictureOrPlatformObject() {
        picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        publish(chats("g1"))

        val receipt = ShareShortcutPublisher::class.java.getDeclaredField("receipt").apply { isAccessible = true }
        val strong = strongPlatformObjects(receipt.get(publisher))
        assertEquals("objects the receipt keeps alive", emptyList<String>(), strong)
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

    /**
     * Android and AndroidX objects [root] reaches through strong references, walking this app's classes, collections,
     * maps and arrays but never into a `java.lang.ref.Reference`.
     */
    private fun strongPlatformObjects(
        root: Any?,
        seen: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap()),
    ): List<String> =
        when {
            root == null || root is Reference<*> || !seen.add(root) -> emptyList()
            root.javaClass.name.startsWith("android") -> listOf(root.javaClass.name)
            else -> strongChildren(root).flatMap { strongPlatformObjects(it, seen) }
        }

    /** The values [root] holds directly: elements, keys and values, or the instance fields of this app's classes. */
    private fun strongChildren(root: Any): List<Any?> =
        when {
            root is Collection<*> -> root.toList()
            root is Map<*, *> -> root.keys.toList() + root.values
            root is Array<*> -> root.toList()
            root.javaClass.name.startsWith("dev.ipf.") || root is Pair<*, *> ->
                generateSequence<Class<*>>(root.javaClass) { it.superclass }
                    .flatMap { it.declaredFields.asSequence() }
                    .filterNot { Modifier.isStatic(it.modifiers) }
                    .map { field -> field.apply { isAccessible = true }.get(root) }
                    .toList()
            else -> emptyList()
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

    /** Android's dynamic shortcut inventory as the publisher sees it, counting each read and replacement. */
    private class FakeDynamicShortcuts {
        var held = emptyList<ShortcutInfoCompat>()
        var cards = emptySet<String>()
        var accepts = true
        var writes = 0
        var reads = 0

        /** Replaces the held set, as `setDynamicShortcuts` does, unless Android is rejecting writes. */
        fun set(shortcuts: List<ShortcutInfoCompat>): Boolean {
            writes++
            if (accepts) held = shortcuts
            return accepts
        }

        /** Reads the held set, as `getDynamicShortcuts` does. */
        fun read(): List<ShortcutInfoCompat> {
            reads++
            return held
        }
    }

    private companion object {
        const val ACCOUNT = "acct"
    }
}
