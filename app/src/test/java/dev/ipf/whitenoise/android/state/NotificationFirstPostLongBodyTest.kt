package dev.ipf.whitenoise.android.state

import android.app.Notification
import android.graphics.Bitmap
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.LongBodies
import dev.ipf.whitenoise.android.notifications.MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS
import dev.ipf.whitenoise.android.notifications.notificationUpdate
import dev.ipf.whitenoise.android.ui.MARKDOWN_PREVIEW_MAX_LENGTH
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** #1901: a long body is cut only by the per-message bound, never by the chat list's preview budget. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationFirstPostLongBodyTest {
    @Test
    fun longBodyPostsWholeInsteadOfStoppingAtTheChatListBudget() =
        runBlocking {
            val body = LongBodies.plain(MARKDOWN_PREVIEW_MAX_LENGTH * 3)
            assertEquals(body, postedBody(body))
        }

    @Test
    fun bodyPastTheSafetyBoundIsCutAtTheBound() =
        runBlocking {
            val body = LongBodies.plain(MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS + 500)
            val posted = postedBody(body)
            assertEquals(MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS, LongBodies.codePoints(posted))
            assertTrue(body.startsWith(posted))
        }

    @Test
    fun supplementaryCodePointsKeepTheFullBound() =
        runBlocking {
            val body = "🙂".repeat(MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS)
            assertEquals(body, postedBody(body))
        }

    @Test
    fun longBodyConversationKeepsTheConversationIdentityImage() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            context.grantPostNotificationsPermission()
            val manager = context.notifManager()
            manager.cancelAll()
            val presenter = LocalNotificationPresenter(context, groupReconciliation = {}).also { it.ensureChannels() }
            val body = LongBodies.plain(MARKDOWN_PREVIEW_MAX_LENGTH * 3)
            val picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            val posted =
                presenter.show(
                    notificationUpdate(isDm = true),
                    previewTextOverride = postedBody(body),
                    conversationAvatarBitmap = picture,
                    senderAvatarBitmap = picture,
                    shortNpub = { "npub" },
                )
            assertTrue(posted)
            val card =
                manager.activeNotifications
                    .single { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
                    .notification
            assertEquals(body, card.messagingTexts().single())
            assertEquals(body, card.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertNotNull(card.getLargeIcon())
        }

    private suspend fun postedBody(body: String): String {
        val context = RuntimeEnvironment.getApplication()
        val source = fakeNotificationContentSource(parseMarkdown = ::plainTextMarkdown)
        NotificationBootstrapTestFixture(context = context, previewText = body).use { fixture ->
            val content =
                createNotificationContentResolutionServices(context = context, source = source)
                    .firstPost
                    .resolve(fixture.update, localOnly = true)
            val presentation = notificationContentPresentation(context, fixture.update, content) { "npub" }
            return checkNotNull(presentation.content).body
        }
    }
}
