package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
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
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationEngineIdentity
import dev.ipf.whitenoise.android.translation.TranslationTrust
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Stops any translation request the composer left running. */
    @After
    fun tearDown() {
        scope.cancel()
    }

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

    /** Starting and cancelling an edit leaves the draft's Keep choice; the edit has its own and is cleaned. */
    @Test
    fun anEditHasItsOwnKeepChoiceAndCancellingItRestoresTheDraftChoice() {
        val sent = mutableListOf<String>()
        val editing = mutableStateOf<String?>(null)
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { text, _ -> sent += text },
                        initialDraft = TextFieldValue(typed),
                        editingMessageId = editing.value,
                        editingInitialText = "fix https://youtu.be/v?si=1",
                    )
                }
            }
        }
        composeRule.onNodeWithTag(COMPOSER_TRACKING_LINKS_ACTION_TAG).performClick()
        composeRule.runOnIdle { editing.value = "message" }
        composeRule.onNodeWithText("Tracking removed from 1 link").assertIsDisplayed()
        send()
        composeRule.runOnIdle { editing.value = null }
        composeRule.onNodeWithText("Sending 1 link as typed").assertIsDisplayed()
        send()
        assertEquals(listOf("fix https://youtu.be/v", typed), sent)
    }

    /** An accepted send clears Keep with the draft, even when new text arrives before the next composition. */
    @Test
    fun acceptedSendResetsKeepBeforeTheNextDraft() {
        val sent = mutableListOf<String>()
        val textState = ComposerTextState(TextFieldValue(typed))
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { text, accepted ->
                            sent += text
                            accepted()
                            // The next message is typed before any composition sees the cleared field.
                            if (sent.size == 1) textState.updateValue(TextFieldValue(typed))
                        },
                        initialDraft = TextFieldValue(typed),
                        textState = textState,
                    )
                }
            }
        }
        composeRule.onNodeWithTag(COMPOSER_TRACKING_LINKS_ACTION_TAG).performClick()
        send()
        composeRule.onNodeWithText("Tracking removed from 1 link").assertIsDisplayed()
        send()
        assertEquals(listOf(typed, cleaned), sent)
    }

    /** A caption whose settlement already emptied the field still clears Keep before the next draft. */
    @Test
    fun acceptedCaptionResetsKeepAfterSettlementClearsTheField() {
        val captions = mutableListOf<String>()
        val textState = ComposerTextState(TextFieldValue(typed))
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { _, _ -> error("A staged attachment sends through the media path") },
                        initialDraft = TextFieldValue(typed),
                        hasPendingAttachments = true,
                        onSendAttachments = { text, result ->
                            captions += text
                            // The caption settlement clears the field before the composer hears of the acceptance.
                            textState.clearAccepted(textState.acceptanceToken())
                            result(true)
                            if (captions.size == 1) textState.updateValue(TextFieldValue(typed))
                        },
                        textState = textState,
                    )
                }
            }
        }
        composeRule.onNodeWithTag(COMPOSER_TRACKING_LINKS_ACTION_TAG).performClick()
        send()
        composeRule.onNodeWithText("Tracking removed from 1 link").assertIsDisplayed()
        send()
        assertEquals(listOf(typed, cleaned), captions)
    }

    /** Clearing an edit's text and cancelling the edit leaves the draft's Keep choice. */
    @Test
    fun cancellingAClearedEditKeepsTheDraftChoice() {
        val sent = mutableListOf<String>()
        val editing = mutableStateOf<String?>(null)
        val textState = ComposerTextState(TextFieldValue(typed))
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { text, _ -> sent += text },
                        initialDraft = TextFieldValue(typed),
                        editingMessageId = editing.value,
                        editingInitialText = "fix https://youtu.be/v?si=1",
                        textState = textState,
                    )
                }
            }
        }
        composeRule.onNodeWithTag(COMPOSER_TRACKING_LINKS_ACTION_TAG).performClick()
        composeRule.runOnIdle { editing.value = "message" }
        composeRule.runOnIdle { textState.updateValue(TextFieldValue("")) }
        composeRule.runOnIdle { editing.value = null }
        composeRule.onNodeWithText("Sending 1 link as typed").assertIsDisplayed()
        send()
        assertEquals(listOf(typed), sent)
    }

    /** In translate mode the notice counts the links in the translation, which is the text Send cleans. */
    @Test
    fun noticeCountsTheLinksInTheTranslationThatSendCleans() {
        val sent = mutableListOf<String>()
        val translation =
            ComposerTranslationState(
                scope = scope,
                engine = { linkAddingEngine },
                ownerCurrent = { true },
                initialTarget = "de",
                settleMillis = 0L,
            ).also { it.toggle() }
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { text, accepted ->
                            sent += text
                            accepted()
                        },
                        initialDraft = TextFieldValue("Hello"),
                        composerTranslation = translation,
                    )
                }
            }
        }
        var frames = 0
        while (!composeRule.runOnIdle { translation.result != null && !translation.pending }) {
            check(frames++ < MAX_FRAMES) { "The translation did not finish" }
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeByFrame()
        }
        composeRule.onNodeWithText("Tracking removed from 1 link").assertIsDisplayed()
        send()
        composeRule.runOnIdle { assertEquals(listOf("Hallo https://example.com/"), sent) }
    }

    /** A local engine whose translation adds a tracked link. */
    private val linkAddingEngine =
        object : TranslationEngine {
            override val identity = TranslationEngineIdentity("local", "verified", 1)
            override val trust = TranslationTrust.LOCAL

            override suspend fun translate(
                text: String,
                source: String,
                target: String,
            ): String = "Hallo https://example.com/?utm_source=x"
        }

    private companion object {
        const val MAX_FRAMES = 60
    }
}
