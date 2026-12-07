package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import androidx.core.app.NotificationCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.toBitmap
import dev.ipf.marmotkit.NotificationUpdateFfi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #4719 and #4720: a group card carries no large icon, on its first post, with carried history, after a late picture
 * and when Android refuses its shortcut. Its conversation shortcut alone draws the group picture, and a long newest
 * message reaches Android whole behind the history it stacks on. What SystemUI then draws is covered on a device by
 * `NotificationConversationAvatarAndroidTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationGroupCardPictureTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    /** Starts every scenario from an empty tray and shortcut inventory with notifications allowed. */
    @Before
    fun setUp() {
        manager.cancelAll()
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** The first group card leaves the group picture to its shortcut and still records its identity for a refresh. */
    @Test
    fun firstGroupCardCarriesNoLargeIconAndItsShortcutDrawsTheGroupPicture() {
        show(presenter(), group("first"), conversation = solid(Color.BLUE), sender = solid(Color.GREEN))

        val card = liveCard()
        assertNull("a group card carries no second picture", card.getLargeIcon())
        assertEquals(Color.BLUE, pixel(publishedShortcutIcon(context, checkNotNull(card.shortcutId))))
        assertNotNull("the identity is still recorded for a late picture", card.recordedIdentityInputs())
    }

    /** A second message stacked on carried history keeps the picture in the shortcut only. */
    @Test
    fun stackedGroupCardCarriesNoLargeIcon() {
        val presenter = presenter()
        show(presenter, group("first"), conversation = solid(Color.BLUE), sender = solid(Color.GREEN))
        show(presenter, group("second"), conversation = solid(Color.BLUE), sender = solid(Color.GREEN))

        val card = liveCard()
        assertEquals(2, messages(card).size)
        assertNull(card.getLargeIcon())
        assertEquals(Color.BLUE, pixel(publishedShortcutIcon(context, checkNotNull(card.shortcutId))))
    }

    /**
     * A refused shortcut leaves the group card without a picture rather than with a trailing one: the first card
     * and the next one stacked on it both post, in the group template, with their text.
     */
    @Test
    fun refusedShortcutStillPostsTheGroupCardWithoutALargeIcon() {
        val presenter = presenter(shortcutPublisher = { error("shortcut refused") })
        show(presenter, group("first"), conversation = solid(Color.BLUE), sender = solid(Color.GREEN))

        val first = liveCard()
        assertNull("no trailing picture takes the message's width", first.getLargeIcon())
        assertTrue(ShortcutManagerCompat.getDynamicShortcuts(context).isEmpty())
        assertEquals(listOf("hi"), messages(first))

        show(presenter, group("second"), conversation = solid(Color.BLUE), sender = solid(Color.GREEN), body = "again")

        val stacked = liveCard()
        assertNull(stacked.getLargeIcon())
        assertEquals(listOf("hi", "again"), messages(stacked))
        assertTrue(style(stacked).isGroupConversation)
    }

    /** A group picture that arrives late reaches the shortcut, and the rewritten card still carries no large icon. */
    @Test
    fun lateGroupPictureReachesTheShortcutAndNeverTheCard() =
        runTest {
            val presenter = presenter()
            show(presenter, group("first"))
            val late: suspend () -> Bitmap? = { solid(Color.MAGENTA) }
            val sources = NotificationIdentityPictureSources(null, null, null, null, conversationLoader = late)

            assertTrue(refreshLateIdentity(presenter, group("first"), sources))

            val card = liveCard()
            assertNull(card.getLargeIcon())
            assertEquals(Color.MAGENTA, pixel(publishedShortcutIcon(context, checkNotNull(card.shortcutId))))
        }

    /** A direct chat keeps its peer's picture on the card, where the single-peer template never draws it trailing. */
    @Test
    fun directChatCardKeepsItsLargeIcon() {
        val update = notificationUpdate(isDm = true, notificationKey = KEY, conversationKey = CONVERSATION)
        show(presenter(), update, conversation = solid(Color.RED), sender = solid(Color.RED))

        assertEquals(Color.RED, pixel(checkNotNull(liveCard().getLargeIcon())))
    }

    /**
     * #4720: a long newest message behind a long older one reaches Android last and whole up to the message bound,
     * where the platform gives the newest entry its room first, and the older message stays in the stack.
     */
    @Test
    fun longNewestMessageReachesAndroidUpToTheBoundBehindItsHistory() {
        val older = "Older unread context. ".repeat(LONG_REPEATS).trim()
        val newest = "Newest unread message. ".repeat(OVER_BOUND_REPEATS).trim()
        val presenter = presenter()
        show(presenter, group("first"), conversation = solid(Color.BLUE), body = older)
        show(presenter, group("second"), conversation = solid(Color.BLUE), body = newest)

        val stack = messages(liveCard())
        assertEquals(listOf(older, boundedNotificationMessageText(newest)), stack)
        val shown = stack.last()
        assertEquals(MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS, shown.codePointCount(0, shown.length))
        assertTrue("the fixture exceeds the bound", newest.length > shown.length)
    }

    /** Runs one late identity refresh of the fixture group card with [sources]. */
    private suspend fun refreshLateIdentity(
        presenter: LocalNotificationPresenter,
        update: NotificationUpdateFfi,
        sources: NotificationIdentityPictureSources,
    ): Boolean =
        presenter.refreshLateIdentityImage(
            update = update,
            content =
                checkNotNull(
                    LocalNotificationFormatter.content(
                        update,
                        context,
                        previewTextOverride = "hi",
                        shortNpub = { "npub1test" },
                    ),
                ),
            pictures = sources,
            directShareEligible = false,
            isRefreshCurrent = { true },
        )

    /** Builds a presenter that posts to the platform and publishes shortcuts through [shortcutPublisher]. */
    private fun presenter(
        shortcutPublisher: (ShortcutInfoCompat) -> Unit = { ShortcutManagerCompat.pushDynamicShortcut(context, it) },
    ): LocalNotificationPresenter =
        LocalNotificationPresenter(
            context = context,
            groupReconciliation = {},
            shortcutPublisher = shortcutPublisher,
            cachedAvatarBitmap = { null },
            avatarBitmapResolver = { null },
            enrichmentLauncher = { error("ready pictures must not launch enrichment") },
        ).also { it.ensureChannels() }

    /** Posts one message with the given ready pictures and body. */
    private fun show(
        presenter: LocalNotificationPresenter,
        update: NotificationUpdateFfi,
        conversation: Bitmap? = null,
        sender: Bitmap? = null,
        body: String = "hi",
    ) {
        assertTrue(
            runBlocking {
                presenter.show(
                    update,
                    previewTextOverride = body,
                    conversationAvatarBitmap = conversation,
                    senderAvatarBitmap = sender,
                    shortNpub = { "npub1test" },
                )
            },
        )
    }

    /** The only live message card, ignoring the group summary. */
    private fun liveCard(): Notification =
        manager.activeNotifications
            .single { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            .notification

    /** The card's conversation template. */
    private fun style(card: Notification): NotificationCompat.MessagingStyle {
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(card)
        return checkNotNull(style) { "the card has no conversation template" }
    }

    /** The card's message texts, oldest first. */
    private fun messages(card: Notification): List<String> = style(card).messages.map { it.text.toString() }

    /** The top-left pixel of [icon]. */
    private fun pixel(icon: Icon): Int = checkNotNull(icon.loadDrawable(context)).toBitmap().getPixel(0, 0)

    /** A group message with its own id in the fixture conversation. */
    private fun group(messageId: String): NotificationUpdateFfi =
        notificationUpdate(
            isDm = false,
            messageIdHex = messageId,
            notificationKey = KEY,
            conversationKey = CONVERSATION,
        )

    /** A small single-color bitmap whose pixels identify which picture reached the card or its shortcut. */
    private fun solid(color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(PICTURE_PX, PICTURE_PX, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return bitmap
    }

    private companion object {
        const val KEY = "key"
        const val CONVERSATION = "conv"
        const val PICTURE_PX = 8
        const val LONG_REPEATS = 30
        const val OVER_BOUND_REPEATS = 60
    }
}
