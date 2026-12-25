package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** What the app says about a kept recording when the chat it belongs to is not on screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class DictationRecoveryNoticeTest : ComposerExpansionDestructiveLifecycleFixture() {
    private val notices = TransientNotices { NoticeOwner(ACCOUNT_REF, runtime = 1) }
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
