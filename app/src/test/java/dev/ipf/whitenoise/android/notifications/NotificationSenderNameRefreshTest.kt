package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Characterizes the silent contact-nickname sweep over live conversation cards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationSenderNameRefreshTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private var trayReadable = true
    private val presenter =
        LocalNotificationPresenter(
            context,
            enrichmentLauncher = {},
            groupReconciliation = {},
        ) { platform ->
            check(trayReadable) { "tray unavailable" }
            platform.activeNotifications
        }

    /** Starts every case with notification permission, no cards and previews on. */
    @Before
    fun setup() =
        runBlocking {
            Shadows
                .shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            NotificationGroupReconciler.shared(context).close()
            manager.cancelAll()
            context
                .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            context
                .getSharedPreferences("whitenoise.profile_notification_overrides", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            assertTrue(NotificationPreviewPreferences.setEnabled(context, true, scrub = { true }))
            presenter.ensureChannels()
        }

    /** Only the named account's cards are renamed, and the count covers exactly those rewrites. */
    @Test
    fun renamesOnlyTheNamedAccountsCards() =
        runTest {
            post(ACCOUNT_A)
            post(ACCOUNT_B)

            assertEquals(1, presenter.refreshContactSenderName(ACCOUNT_A, SENDER, "Maya"))

            assertEquals("Maya", lastSenderName(ACCOUNT_A))
            assertEquals(ORIGINAL_NAME, lastSenderName(ACCOUNT_B))
        }

    /** A rewritten card carries the account scope its contact picture resolves under, even when it lacked one. */
    @Test
    fun renamedCardCarriesItsContactPictureScope() =
        runTest {
            post(ACCOUNT_A)
            val live = snapshot(ACCOUNT_A)
            val unscoped = live.notification.clone().apply { extras.remove(CONTACT_PICTURE_ACCOUNT_SCOPE_EXTRA) }
            manager.notify(live.tag, live.id, unscoped)
            assertNull(card(ACCOUNT_A).extras.getString(CONTACT_PICTURE_ACCOUNT_SCOPE_EXTRA))

            assertEquals(1, presenter.refreshContactSenderName(ACCOUNT_A, SENDER, "Maya"))

            assertEquals(
                conversationShortcutAccountScope(ACCOUNT_A),
                card(ACCOUNT_A).extras.getString(CONTACT_PICTURE_ACCOUNT_SCOPE_EXTRA),
            )
        }

    /** A blank account, sender or name refreshes nothing. */
    @Test
    fun blankInputsRefreshNothing() =
        runTest {
            post(ACCOUNT_A)

            assertEquals(0, presenter.refreshContactSenderName("", SENDER, "Maya"))
            assertEquals(0, presenter.refreshContactSenderName(ACCOUNT_A, "", "Maya"))
            assertEquals(0, presenter.refreshContactSenderName(ACCOUNT_A, SENDER, ""))

            assertEquals(ORIGINAL_NAME, lastSenderName(ACCOUNT_A))
        }

    /** A refresh superseded before the card lock leaves the card as it was. */
    @Test
    fun supersededRefreshLeavesCardsAlone() =
        runTest {
            post(ACCOUNT_A)

            assertEquals(0, presenter.refreshContactSenderName(ACCOUNT_A, SENDER, "Maya") { false })

            assertEquals(ORIGINAL_NAME, lastSenderName(ACCOUNT_A))
        }

    /** A card with no line from the renamed contact is neither rewritten nor counted. */
    @Test
    fun otherSendersCardIsNotCounted() =
        runTest {
            post(ACCOUNT_A)

            assertEquals(0, presenter.refreshContactSenderName(ACCOUNT_A, "someone-else", "Maya"))

            assertEquals(ORIGINAL_NAME, lastSenderName(ACCOUNT_A))
        }

    /** A tray the platform refuses to list refreshes nothing instead of failing the caller. */
    @Test
    fun unreadableTrayRefreshesNothing() =
        runTest {
            post(ACCOUNT_A)
            trayReadable = false

            assertEquals(0, presenter.refreshContactSenderName(ACCOUNT_A, SENDER, "Maya"))

            trayReadable = true
            assertEquals(ORIGINAL_NAME, lastSenderName(ACCOUNT_A))
        }

    /** Without a custom sound choice for the contact, the sweep never materializes the profile channel store. */
    @Test
    fun noProfileChoiceLeavesProfileChannelsUntouched() =
        runTest {
            post(ACCOUNT_A)
            val refresh =
                NotificationSenderNameRefresh(
                    context = context,
                    publisher = presenter.publisher,
                    cardContent = presenter.cardContent,
                    profileOverrides = { ProfileNotificationOverridePreferences(context) },
                    profileChannels = { error("profile channels read without a choice") },
                    activeNotificationsProvider = { platform -> platform.activeNotifications },
                )

            assertEquals(1, refresh.refresh(ACCOUNT_A, SENDER, "Maya") { true })

            assertEquals("Maya", lastSenderName(ACCOUNT_A))
        }

    /** Posts one rich message card for [account]. */
    private suspend fun post(account: String) {
        assertTrue(presenter.show(update(account), shortNpub = { it }))
    }

    /** Reads [account]'s live message card with its platform tag and id. */
    private fun snapshot(account: String): StatusBarNotification =
        manager.activeNotifications
            .filter { (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 }
            .single { it.tag.orEmpty().startsWith("$account|") }

    /** Reads [account]'s live message card. */
    private fun card(account: String): Notification = snapshot(account).notification

    /** Reads the sender name of [account]'s newest card line. */
    private fun lastSenderName(account: String): String? =
        NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(card(account))
            ?.messages
            ?.last()
            ?.person
            ?.name
            ?.toString()

    /** Builds a new-message update for [account] from [SENDER]. */
    private fun update(account: String) =
        NotificationUpdateFfi(
            notificationKey = "key-$account",
            conversationKey = "conversation-$account",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = account,
            accountIdHex = account,
            groupIdHex = "group-$account",
            groupName = "Group",
            isDm = false,
            isMention = false,
            messageIdHex = "msg-$account",
            sender = NotificationUserFfi(SENDER, ORIGINAL_NAME, null),
            receiver = NotificationUserFfi("self", "Self", null),
            previewText = "Hello",
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = 1000L,
            isFromSelf = false,
            sticker = null,
        )

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val SENDER = "5e1de75e1de75e1de75e1de75e1de75e1de75e1de75e1de75e1de75e1de75e1d"
        const val ORIGINAL_NAME = "Original"
    }
}
