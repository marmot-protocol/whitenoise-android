package dev.ipf.whitenoise.android.state

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.cancelDictationNotSent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** What the app says about a kept recording or an unsent message when their chat is not on screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class DictationRecoveryNoticeTest {
    private val notices = TransientNotices { NoticeOwner("account", runtime = 1) }
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val notifications = context.getSystemService(NotificationManager::class.java)

    /** Another part of the app says that a recording waits, without the chat's name or its words. */
    @Test
    fun anotherScreenSaysThatARecordingWaitsInItsChat() {
        assertTrue(host().presentDictationRecoveryElsewhere())

        val shown = requireNotNull(notices.transient)
        assertEquals(AppText.Resource(R.string.dictation_recovery_title), shown.title)
        assertEquals(AppText.Resource(R.string.dictation_original_conversation), shown.detail)
        assertNull("the notice is not limited to a chat that is closed", shown.conversation)
    }

    /** Words whose chat is gone cannot be finished there, so the notice sends nobody to it. */
    @Test
    fun wordsWithoutTheirChatAreNotAnnouncedAsARecordingInIt() {
        assertTrue(host().presentDictationRecoveryElsewhere(chatGone = true))

        val shown = requireNotNull(notices.transient)
        assertEquals(AppText.Resource(R.string.dictation_unsaved_title), shown.title)
        assertEquals(AppText.Resource(R.string.dictation_unsaved_text), shown.detail)
    }

    /** Behind another app or App Lock nobody can read a notice, so it stays unsaid until the next return. */
    @Test
    fun aHiddenAppKeepsTheNoticeForLater() {
        assertFalse(host(foreground = false).presentDictationRecoveryElsewhere())
        assertFalse(host(lockScreen = true).presentDictationRecoveryElsewhere())
        assertFalse(host(lockPending = true).presentDictationRecoveryElsewhere())

        assertNull(notices.transient)
    }

    /** Behind another app or App Lock a notification says that Send sent nothing and where the words are. */
    @Test
    fun aBlockedSendIsReportedOutsideTheApp() {
        for (hidden in listOf(host(foreground = false), host(lockScreen = true), host(lockPending = true))) {
            notifications.cancelAll()

            hidden.presentDictationSendBlocked(context, cause = null)
            hidden.presentDictationSendBlocked(context, cause = null)

            val posted = shadowOf(notifications).allNotifications.single()
            assertEquals("Not sent", posted.extras.getString(Notification.EXTRA_TITLE))
            val text = context.getString(R.string.dictation_not_sent_text)
            assertEquals(text, posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(text, posted.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
            assertEquals("a dictation that is running keeps its sound off", 0, posted.defaults)
        }
        cancelDictationNotSent(context)
        assertTrue("the next dictation removes it", shadowOf(notifications).allNotifications.isEmpty())
    }

    /** A Send that failed because the chat is gone left its words in no chat, so the notification names none. */
    @Test
    fun aBlockedSendWithoutItsChatIsReportedWithoutOne() {
        host(foreground = false).presentDictationSendBlocked(context, cause = null, chatGone = true)

        val posted = shadowOf(notifications).allNotifications.single()
        assertEquals("Not sent", posted.extras.getString(Notification.EXTRA_TITLE))
        val text = context.getString(R.string.dictation_unsaved_text)
        assertEquals(text, posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        cancelDictationNotSent(context)
    }

    /** In front of the person the notice at the top is enough. */
    @Test
    fun aBlockedSendInTheOpenAppStaysAnInAppNotice() {
        host().presentDictationSendBlocked(context, cause = null)

        assertEquals(AppText.Resource(R.string.dictation_send_blocked), notices.transient?.title)
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
    }

    /** The app state dictation reads for this decision; anything else it asked for would fail the test. */
    private fun host(
        foreground: Boolean = true,
        lockScreen: Boolean = false,
        lockPending: Boolean = false,
    ): AppConversationDictationHost =
        Proxy.newProxyInstance(
            AppConversationDictationHost::class.java.classLoader,
            arrayOf(AppConversationDictationHost::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getAppInForeground" -> foreground
                "getAppLockScreenVisible" -> lockScreen
                "getAppLockEvaluationPending" -> lockPending
                "getNotices" -> notices
                else -> error("Unexpected host call: ${method.name}")
            }
        } as AppConversationDictationHost
}
