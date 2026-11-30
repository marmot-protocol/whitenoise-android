package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The composer sends links cleaned by default, says so, and sends them as typed only after Keep. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerTrackingLinksTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val typed = "see https://example.com/a?utm_source=x&id=1 now"
    private val cleaned = "see https://example.com/a?id=1 now"

    private fun setComposer(
        onSend: (String) -> Unit,
        onSendAttachments: ((String, (Boolean) -> Unit) -> Unit)? = null,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { text, _ -> onSend(text) },
                        initialDraft = TextFieldValue(typed),
                        hasPendingAttachments = onSendAttachments != null,
                        onSendAttachments = onSendAttachments,
                    )
                }
            }
        }
    }

    private fun send() = composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()

    @Test
    fun textSendIsCleanedByDefaultAndTheNoticeSaysSo() {
        val sent = mutableListOf<String>()
        setComposer(sent::add)
        composeRule.onNodeWithText("Tracking removed from 1 link").assertIsDisplayed()
        send()
        assertEquals(listOf(cleaned), sent)
    }

    @Test
    fun keepSendsTheOriginalTextAndSaysSo() {
        val sent = mutableListOf<String>()
        setComposer(sent::add)
        composeRule.onNodeWithTag(COMPOSER_TRACKING_LINKS_ACTION_TAG).performClick()
        composeRule.onNodeWithText("Sending 1 link as typed").assertIsDisplayed()
        send()
        assertEquals(listOf(typed), sent)
    }

    @Test
    fun captionIsCleanedAndKeepSendsItAsTyped() {
        val captions = mutableListOf<String>()
        setComposer(
            onSend = { error("A staged attachment sends through the media path") },
            onSendAttachments = { text, result ->
                captions += text
                result(false)
            },
        )
        send()
        composeRule.onNodeWithTag(COMPOSER_TRACKING_LINKS_ACTION_TAG).performClick()
        send()
        assertEquals(listOf(cleaned, typed), captions)
    }
}
