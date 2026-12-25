package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A tap on an enabled Send counts even while the group's recipients are being read, and shows that it is working. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerWaitingTapCoverageTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val textState = ComposerTextState(TextFieldValue(CAPTION, TextRange(CAPTION.length)))
    private var settled by mutableStateOf(false)
    private var sameFiles = true
    private var answerNow = true
    private var answer: ((Boolean) -> Unit)? = null
    private var refreshes = 0
    private var unresolved = 0
    private val sent = mutableListOf<String>()

    /** A tap on files made while the recipients are read goes out once, without a notice. */
    @Test
    fun attachmentTapIsSentOnceTheReadSettles() {
        show(attachments = true)
        tap()
        settle()
        assertEquals(listOf(CAPTION), sent)
        assertEquals("a delivered tap needs no notice", 0, unresolvedAfterTheLimit())
    }

    /** A tap on text alone waits for the recipients in the same way. */
    @Test
    fun textTapIsSentOnceTheReadSettles() {
        show(attachments = false)
        tap()
        settle()
        assertEquals(listOf(CAPTION), sent)
    }

    /** A person who sees nothing taps again. That must neither restart the read nor send twice. */
    @Test
    fun repeatedTapsShareOneReadAndOneSend() {
        show(attachments = true)
        repeat(3) { tap() }
        assertEquals(1, refreshes)
        settle()
        assertEquals(listOf(CAPTION), sent)
    }

    /** The wait has a limit: the person is told once, and a late answer sends nothing. */
    @Test
    fun aReadThatNeverSettlesIsReportedOnce() {
        show(attachments = true)
        tap()
        assertEquals(1, unresolvedAfterTheLimit())
        settle()
        assertEquals("a reported tap no longer sends", emptyList<String>(), sent)
        tap()
        assertEquals("the next tap works", listOf(CAPTION), sent)
    }

    /** The tap was for the text it saw, so other text is never sent by it. */
    @Test
    fun editingTheTextWithdrawsTheTap() {
        show(attachments = true)
        tap()
        composeRule.runOnIdle { textState.updateValue(TextFieldValue("Other")) }
        settle()
        assertEquals(emptyList<String>(), sent)
        assertEquals(0, unresolvedAfterTheLimit())
    }

    /** The tap was for the files it saw, so other files are never sent by it. */
    @Test
    fun changingTheFilesWithdrawsTheTap() {
        show(attachments = true)
        tap()
        sameFiles = false
        settle()
        assertEquals(emptyList<String>(), sent)
    }

    /** The ring appears after a short delay and leaves when the message goes out. */
    @Test
    fun aTapWaitingForItsRecipientsShowsProgress() {
        show(attachments = true)
        tap()
        assertProgress(shown = false)
        waitForProgress()
        assertProgress(shown = true)
        settle()
        assertProgress(shown = false)
        assertEquals(listOf(CAPTION), sent)
    }

    /** The ring also covers a slow send, and a refusal gives Send back. */
    @Test
    fun aSlowAttachmentSendShowsProgressUntilItIsAnswered() {
        settled = true
        answerNow = false
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = true)
        composeRule.runOnIdle { requireNotNull(answer)(false) }
        assertProgress(shown = false)
        send().assertIsEnabled()
    }

    /** A send that is answered at once never flashes the ring. */
    @Test
    fun aQuickSendShowsNoProgress() {
        settled = true
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = false)
    }

    private fun send() = composeRule.onNodeWithContentDescription(context.getString(R.string.send))

    /** Moves time past the delay before the ring appears. */
    private fun waitForProgress() {
        composeRule.mainClock.advanceTimeBy(COMPOSER_SEND_PROGRESS_DELAY_MS + 100)
        composeRule.waitForIdle()
    }

    /** Checks whether the ring takes the place of Send. */
    private fun assertProgress(shown: Boolean) =
        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.sending))
            .assertCountEquals(if (shown) 1 else 0)

    /** Taps Send, which must look enabled. */
    private fun tap() {
        send().assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }

    /** Finishes the recipient read. */
    private fun settle() {
        composeRule.runOnIdle { settled = true }
        composeRule.waitForIdle()
    }

    /** Moves time past the limit of the wait and returns how often the person was told. */
    private fun unresolvedAfterTheLimit(): Int {
        composeRule.mainClock.advanceTimeBy(COMPOSER_WAITING_TAP_MS + 100)
        composeRule.waitForIdle()
        return unresolved
    }

    /** Shows the production composer with a recipient preview the test controls. */
    private fun show(attachments: Boolean) =
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { text, onAccepted ->
                            sent += text
                            onAccepted()
                        },
                        textState = textState,
                        hasPendingAttachments = attachments,
                        onSendAttachments = { prompt, onResult ->
                            sent += prompt.text
                            answer = onResult
                            if (answerNow) onResult(true)
                        },
                        agentRecipientPreview = { draft -> preview(draft, settled) },
                    )
                }
            }
        }

    private fun preview(
        draft: String,
        known: Boolean,
    ) = ComposerAgentRecipientPreview(
        outgoing = draft,
        addressed = emptyList<String>().takeIf { known },
        refresh = { refreshes++ },
        captureTap = { { sameFiles } },
        onUnresolved = { unresolved++ },
        isCurrent = { known },
    )

    private companion object {
        const val CAPTION = "Caption"
    }
}
