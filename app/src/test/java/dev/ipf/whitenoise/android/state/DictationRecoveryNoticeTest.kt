package dev.ipf.whitenoise.android.state

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.cancelDictationNotSent
import kotlinx.coroutines.runBlocking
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
internal class DictationRecoveryNoticeTest : ComposerExpansionDestructiveLifecycleFixture() {
    private val notices = TransientNotices { NoticeOwner(ACCOUNT_REF, runtime = 1) }
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val target =
        ConversationDictationTarget(
            accountRef = ACCOUNT_REF,
            groupIdHex = GROUP_ID,
            capturedDraft = TextFieldValue(""),
            capturedDraftRevision = 0L,
            mode = ConversationDictationMode.entries.first(),
        )

    /** Another part of the app says that a recording waits, without the chat's name or its words. */
    @Test
    fun anotherScreenSaysThatARecordingWaitsInItsChat() {
        assertTrue(host().presentDictationRecoveryElsewhere(target))

        val shown = requireNotNull(notices.transient)
        assertEquals(AppText.Resource(R.string.dictation_recovery_title), shown.title)
        assertEquals(AppText.Resource(R.string.dictation_original_conversation), shown.detail)
        assertNull("the notice is not limited to a chat that is closed", shown.conversation)
    }

    /** The open chat offers Retry and Discard itself, so nothing repeats it on top. */
    @Test
    fun theOpenChatNeedsNoNotice() =
        runBlocking {
            val chat = fixture().conversationController

            assertTrue(host(mounted = chat).presentDictationRecoveryElsewhere(target))

            assertNull(notices.transient)
        }

    /** Behind another app or App Lock nobody can read a notice, so it stays unsaid until the next return. */
    @Test
    fun aHiddenAppKeepsTheNoticeForLater() {
        assertFalse(host(foreground = false).presentDictationRecoveryElsewhere(target))
        assertFalse(host(lockScreen = true).presentDictationRecoveryElsewhere(target))
        assertFalse(host(lockPending = true).presentDictationRecoveryElsewhere(target))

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
        mounted: ConversationController? = null,
    ): AppConversationDictationHost =
        Proxy.newProxyInstance(
            AppConversationDictationHost::class.java.classLoader,
            arrayOf(AppConversationDictationHost::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getAppInForeground" -> foreground
                "getAppLockScreenVisible" -> lockScreen
                "getAppLockEvaluationPending" -> lockPending
                "newestMatchingController" -> mounted
                "getNotices" -> notices
                else -> error("Unexpected host call: ${method.name}")
            }
        } as AppConversationDictationHost
}
