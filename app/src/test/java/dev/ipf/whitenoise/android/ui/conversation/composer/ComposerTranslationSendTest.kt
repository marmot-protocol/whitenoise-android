package dev.ipf.whitenoise.android.ui.conversation.composer

import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.GENERATION_RESTART_DELAY_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/** Drives the real composer Send paths with translate mode on, so only a ready translation can leave. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerTranslationSendTest : ComposerTranslationSendTestCase() {
    /** Send is absent while the translation is pending (a ring holds its place), then delivers the translation. */
    @Test
    fun plainTextSendWaitsForAndDeliversTheTranslation() {
        val gate = CompletableDeferred<Unit>()
        val translation = translateMode(beforeResult = { gate.await() })
        render(translation)
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        composeRule.waitUntil { translation.pending }
        send.assertDoesNotExist()
        composeRule.onNodeWithTag("composer.send.progress").assertExists()
        composeRule.onNodeWithTag("composer.send.slot").assertExists()
        assertTrue(sent.isEmpty())

        gate.complete(Unit)
        awaitMain { !translation.pending }
        composeRule.onNodeWithTag("composer.send.progress").assertDoesNotExist()
        send.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(listOf("de:Hello"), sent) }
    }

    /** A failed translation leaves neither Send nor a ring; the slot stays reserved. */
    @Test
    fun failedTranslationKeepsSendHidden() {
        val translation = translateMode(beforeResult = { error("offline") })
        render(translation)
        awaitMain { translation.failure != null }
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertDoesNotExist()
        composeRule.onNodeWithTag("composer.send.progress").assertDoesNotExist()
        composeRule.onNodeWithTag("composer.send.slot").assertExists()
        assertTrue(sent.isEmpty())
    }

    /** Translate mode without a target shows no Send and no ring. */
    @Test
    fun noTargetKeepsSendHiddenWithoutRing() {
        val translation = translateMode(initialTarget = null)
        render(translation)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertDoesNotExist()
        composeRule.onNodeWithTag("composer.send.progress").assertDoesNotExist()
        composeRule.onNodeWithTag("composer.send.slot").assertExists()
    }

    /** A reply goes through the same gate and carries the translation. */
    @Test
    fun replySendsTheTranslation() {
        val translation = translateMode()
        render(translation, replyingTo = timelineAppMessage(REPLY_MESSAGE_ID))
        composeRule.waitUntil { translation.outgoingFor(DRAFT) != null }
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        composeRule.runOnIdle { assertEquals(listOf("de:Hello"), sent) }
    }

    /** An attachment caption is translated before it reaches the attachment send path. */
    @Test
    fun attachmentCaptionSendsTheTranslation() {
        val translation = translateMode()
        render(translation, attachments = true)
        composeRule.waitUntil { translation.outgoingFor(DRAFT) != null }
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        composeRule.runOnIdle { assertEquals(listOf("de:Hello"), sent) }
    }

    /** The keyboard's Send action is gated like the button: nothing while pending, then the translation. */
    @Test
    fun imeSendWaitsForAndDeliversTheTranslation() {
        val gate = CompletableDeferred<Unit>()
        val translation = translateMode(beforeResult = { gate.await() })
        render(translation)
        val editor = composeRule.onNode(draftEditor)
        composeRule.waitUntil { translation.pending }
        editor.performImeAction()
        assertTrue(sent.isEmpty())

        gate.complete(Unit)
        awaitMain { !translation.pending }
        editor.performImeAction()
        composeRule.runOnIdle { assertEquals(listOf("de:Hello"), sent) }
    }

    /** Both Send entry points require the recipient preview for the outgoing translation. */
    @Test
    fun agentPreviewMustSettleForTheCurrentTranslationBeforeEitherSendAction() {
        val translation = translateMode()
        val preview = mutableStateOf(ComposerAgentRecipientPreview(DRAFT, emptyList()) { true })
        render(translation, agentRecipientPreview = { preview.value })
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        val editor = composeRule.onNode(draftEditor)
        composeRule.waitUntil { translation.outgoingFor(DRAFT) == "de:Hello" }

        editor.performImeAction()
        composeRule.runOnIdle {
            assertTrue(sent.isEmpty())
            preview.value = ComposerAgentRecipientPreview("de:Hello", null) { true }
        }
        send.performClick()
        editor.performImeAction()
        composeRule.runOnIdle {
            assertTrue(sent.isEmpty())
            preview.value = ComposerAgentRecipientPreview("de:Hello", listOf("codex")) { true }
        }

        composeRule.onNodeWithText("Addressed to", substring = true).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(listOf("de:Hello"), sent) }
    }

    /**
     * A keyboard Send on the translation that waits only for the model check's read, with no recipient preview, is for
     * that translation. Closing translate mode during the read ends it, so the source text never goes out in its place.
     */
    @Test
    fun closingTranslateModeWhileTheModelCheckReadsSendsNothing() {
        val translation = translateMode()
        render(
            translation,
            agentModelGate = { outgoing ->
                // The source text's recipients are known at once, the translation's are still being read.
                composerModelSendCheckFor(outgoing, emptySet<String>().takeIf { outgoing == DRAFT }, 0L) { true }
            },
        )
        composeRule.waitUntil { translation.outgoingFor(DRAFT) == "de:Hello" }
        composeRule.onNode(draftEditor).performImeAction()
        composeRule.runOnIdle {
            assertTrue(sent.isEmpty())
            translation.close()
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertEquals("the source text never goes out", emptyList<String>(), sent) }
    }

    /** The preview stays idle during capture and refreshes the full editable draft after Paste. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun dictationPasteKeepsTranslateModeAndRefreshesTheDraft() {
        var calls = 0
        val translation = translateMode(beforeResult = { calls += 1 })
        val editor = ComposerTextState(TextFieldValue(DRAFT, TextRange(DRAFT.length)))
        val platform = TestDictationPlatform()
        val controller = dictationController(platform, editor)
        render(translation, dictationController = controller, textState = editor)
        composeRule.waitUntil { translation.outgoingFor(DRAFT) != null }

        composeRule.runOnIdle {
            assertTrue(controller.requestStart(ACCOUNT, GROUP, editor.valueState.value))
            platform.listener.onReady()
            editor.updateValue(TextFieldValue("Hello there", TextRange(DRAFT.length)))
        }
        composeRule.onNodeWithTag("composer.translation").assertExists()
        composeRule.onNodeWithTag("composer.translation.language").assertIsNotEnabled()
        composeRule
            .onNodeWithTag("composer.translation.afterDictation")
            .captureRoboImage("src/test/snapshots/composer_translation_during_dictation.png")
        composeRule.runOnIdle {
            assertTrue(translation.active)
            assertEquals(1, calls)
            editor.updateValue(TextFieldValue(DRAFT, TextRange(DRAFT.length)))
            controller.paste()
        }
        composeRule.onNodeWithTag("composer.translation").assertExists()
        composeRule.runOnIdle {
            platform.listener.onResult("dictated")
            assertEquals("Hello dictated", editor.valueState.value.text)
            assertEquals(ConversationDictationState.Idle, controller.state)
        }
        awaitMain { translation.outgoingFor("Hello dictated") == "de:Hello dictated" }
        composeRule.onNodeWithTag("composer.translation.language").assertIsEnabled()
        composeRule
            .onNodeWithTag("composer.translation.afterDictation")
            .captureRoboImage("src/test/snapshots/composer_translation_after_dictation_paste.png")
        composeRule.runOnIdle {
            editor.updateValue(TextFieldValue("Hello dictated later"))
        }
        awaitMain { translation.outgoingFor("Hello dictated later") == "de:Hello dictated later" }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun voiceNoteStaysAlignedBelowTheTranslationRow() {
        val voice =
            VoiceRecordingController(
                context = context,
                outputDirectory = context.cacheDir,
                scope = scope,
                onPermissionRequest = { true },
                onRecordingComplete = { _, _ -> },
                onError = {},
            )
        try {
            render(translateMode(), textState = ComposerTextState(TextFieldValue()), voice = voice)
            val microphone =
                composeRule
                    .onNodeWithContentDescription(context.getString(R.string.voice_message_record))
                    .fetchSemanticsNode()
                    .boundsInRoot
            val emoji =
                composeRule
                    .onNodeWithContentDescription(context.getString(R.string.open_emoji_picker))
                    .fetchSemanticsNode()
                    .boundsInRoot
            val translation = composeRule.onNodeWithTag("composer.translation").fetchSemanticsNode().boundsInRoot
            assertEquals(emoji.center.y, microphone.center.y, 1f)
            assertTrue(microphone.top >= translation.bottom)
            composeRule
                .onNodeWithTag("composer.translation.afterDictation")
                .captureRoboImage("src/test/snapshots/composer_translation_voice_note.png")
        } finally {
            voice.release()
        }
    }

    /** Turning Translate on after Paste starts with the text already in the editor. */
    @Test
    fun translateModeCanStartAfterDictationPaste() {
        val translation = translateMode().also { it.close() }
        val editor = ComposerTextState(TextFieldValue(DRAFT, TextRange(DRAFT.length)))
        val platform = TestDictationPlatform()
        val controller = dictationController(platform, editor)
        render(translation, dictationController = controller, textState = editor)

        composeRule.runOnIdle {
            assertTrue(controller.requestStart(ACCOUNT, GROUP, editor.valueState.value))
            platform.listener.onReady()
            controller.paste()
            platform.listener.onResult("dictated")
            assertEquals("Hello dictated", editor.valueState.value.text)
            assertEquals(ConversationDictationState.Idle, controller.state)
            translation.toggle()
        }
        awaitMain { translation.outgoingFor("Hello dictated") == "de:Hello dictated" }
    }

    /** One Send per recording, even while the translator is slow or was reset during capture. */
    @Test
    fun dictationSendWaitsForTranslationAndDoesNotRepeatIt() {
        val allowTranslation = CompletableDeferred<Unit>()
        var calls = 0
        val translation =
            translateMode(
                beforeResult = {
                    calls += 1
                    if (calls > 1) allowTranslation.await()
                },
            )
        val editor = ComposerTextState(TextFieldValue(DRAFT, TextRange(DRAFT.length)))
        val platform = TestDictationPlatform()
        val controller =
            dictationController(platform, editor) { request ->
                request.beginDispatch().also { if (it) sent += request.payload }
            }
        render(translation, dictationController = controller, textState = editor)
        composeRule.waitUntil { translation.outgoingFor(DRAFT) == "de:Hello" }

        val dictate = composeRule.onNodeWithContentDescription(context.getString(R.string.dictate_text))
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        dictate.performClick()
        composeRule.runOnIdle {
            platform.listener.onReady()
            translation.invalidate()
        }
        send.assertIsEnabled().performClick()
        composeRule.runOnIdle { platform.listener.onResult("dictated") }
        awaitMain { calls == 2 }
        // The send can still be taken back here, so its button stays live without starting a second one.
        send.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertTrue(sent.isEmpty()) }
        allowTranslation.complete(Unit)
        awaitMain { sent.size == 1 }
        composeRule.runOnIdle {
            assertEquals(ConversationDictationState.Idle, controller.state)
            assertEquals("", editor.valueState.value.text)
        }

        val firstListener = platform.listener
        dictate.performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(GENERATION_RESTART_DELAY_MILLIS))
        composeRule.runOnIdle {
            assertNotSame(firstListener, platform.listener)
            platform.listener.onReady()
        }
        send.assertIsEnabled().performClick()
        composeRule.runOnIdle { platform.listener.onResult("next") }
        awaitMain { sent.size == 2 }
        composeRule.runOnIdle {
            assertEquals(3, calls)
            assertEquals(listOf("de:Hello dictated", "de:next"), sent)
        }
    }
}
