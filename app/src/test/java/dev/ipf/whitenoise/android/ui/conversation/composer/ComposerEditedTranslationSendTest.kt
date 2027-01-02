package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.translation.TranslationException
import dev.ipf.whitenoise.android.translation.TranslationFailure
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationProvider
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Drives the real composer Send paths after the person edited the translation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerEditedTranslationSendTest : ComposerTranslationSendTestCase() {
    /** The model and recipient checks read the edited translation, and Send delivers exactly that and then drops it. */
    @Test
    fun checksReadAndSendDeliversTheEditedTranslation() {
        val translation = translateMode()
        val checked = mutableListOf<String>()
        val addressed = mutableListOf<String>()
        render(
            translation,
            agentModelGate = { outgoing ->
                checked += outgoing
                ComposerModelSendCheck(outgoing, allowed = true)
            },
            agentRecipientPreview = { outgoing ->
                addressed += outgoing
                ComposerAgentRecipientPreview(outgoing, emptyList()) { true }
            },
        )
        editTranslation(translation, EDITED)
        composeRule.onNode(draftEditor and hasText(DRAFT)).assertExists()
        composeRule.runOnIdle {
            assertEquals(EDITED, checked.last())
            assertEquals(EDITED, addressed.last())
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(EDITED), sent)
            assertEquals("sent with its trailing space", listOf(true), sentExactly)
            assertNull("the next message starts without the edit", translation.edit)
        }
    }

    /** An attachment sent as a reply carries the edited translation as its caption. */
    @Test
    fun attachmentReplyCarriesTheEditedTranslation() {
        val translation = translateMode()
        render(translation, replyingTo = timelineAppMessage(REPLY_MESSAGE_ID), attachments = true)
        editTranslation(translation, EDITED)
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(EDITED), sent)
            assertEquals("sent with its trailing space", listOf(true), sentExactly)
        }
    }

    /** After the original changes, neither Send sends anything until the edit is kept, even without an original. */
    @Test
    fun anOutdatedEditWaitsForTheChoiceToKeepIt() {
        val translation = translateMode()
        render(translation)
        editTranslation(translation, EDITED)
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        for (original in listOf("Hello there", "")) {
            composeRule.onNode(draftEditor).performTextReplacement(original)
            send.assertDoesNotExist()
            composeRule.onNode(draftEditor).performImeAction()
            composeRule.runOnIdle { assertTrue(sent.isEmpty()) }
            composeRule.onNodeWithTag("composer.translation.keep").performClick()
            send.assertIsEnabled()
        }
        send.performClick()
        composeRule.runOnIdle { assertEquals(listOf(EDITED), sent) }
    }

    /** A failed retry keeps its recovery action even after the original once again matches the edit. */
    @Test
    fun aFailedRetryKeepsItsRecoveryActionWhenThePreviewIsInvalidated() {
        var installed = true
        val translation =
            translateMode {
                if (!installed) throw TranslationException(TranslationFailure.MISSING_ENGINE)
            }
        render(translation)
        editTranslation(translation, EDITED)
        composeRule.onNode(draftEditor).performTextReplacement("Hello again")
        composeRule.runOnIdle { installed = false }
        composeRule.onNodeWithTag("composer.translation.again").performClick()
        awaitMain { translation.failure == TranslationFailure.MISSING_ENGINE }
        composeRule.onNode(draftEditor).performTextReplacement(DRAFT)
        composeRule.runOnIdle { translation.invalidate() }

        composeRule
            .onNodeWithTag("composer.translation.notice")
            .assertTextContains(context.getString(R.string.translation_composer_missing_engine))
        composeRule.onNodeWithTag("translation.engine").assertExists()
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertDoesNotExist()
        composeRule.onNode(draftEditor).performImeAction()
        composeRule.runOnIdle { assertTrue(sent.isEmpty()) }

        composeRule.onNodeWithTag("composer.translation.keep").performClick()
        composeRule.onNodeWithTag("translation.engine").assertDoesNotExist()
        send.performClick()
        composeRule.runOnIdle { assertEquals(listOf(EDITED), sent) }
    }

    @Test
    fun switchingProvidersRetainsTheEditWithoutTheOldRecoveryAction() {
        val preferences = TranslationPreferences(context)
        var installed = true
        val translation =
            translateMode {
                if (!installed) throw TranslationException(TranslationFailure.MISSING_ENGINE)
            }
        render(translation)
        editTranslation(translation, EDITED)
        composeRule.onNode(draftEditor).performTextReplacement("Hello again")
        composeRule.runOnIdle { installed = false }
        composeRule.onNodeWithTag("composer.translation.again").performClick()
        awaitMain { translation.failure == TranslationFailure.MISSING_ENGINE }
        composeRule.onNode(draftEditor).performTextReplacement(DRAFT)
        composeRule.onNodeWithTag("translation.engine").assertExists()
        composeRule.runOnIdle {
            preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
            translation.providerChanged()
        }

        composeRule.onNodeWithTag("translation.engine").assertDoesNotExist()
        composeRule.onNodeWithTag("composer.translation.notice").assertDoesNotExist()
        composeRule.onNodeWithTag("composer.translation.again").assertExists()
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertDoesNotExist()
        composeRule.onNode(draftEditor).performImeAction()
        composeRule.runOnIdle { assertTrue(sent.isEmpty()) }
        composeRule.onNodeWithTag("composer.translation.keep").performClick()
        send.performClick()
        composeRule.runOnIdle { assertEquals(listOf(EDITED), sent) }
    }

    /** A cleared translation does not fall back to the original, and Translate again brings the translation back. */
    @Test
    fun aClearedTranslationOffersOnlyTranslateAgain() {
        val translation = translateMode()
        render(translation)
        editTranslation(translation, "")
        val send = composeRule.onNodeWithContentDescription(context.getString(R.string.send))
        send.assertDoesNotExist()
        composeRule.onNode(draftEditor).performImeAction()
        composeRule.runOnIdle { assertTrue(sent.isEmpty()) }
        composeRule.onNodeWithTag("composer.translation.keep").assertDoesNotExist()
        composeRule.onNodeWithTag("composer.translation.again").performClick()
        awaitMain { translation.outgoingFor(DRAFT) == "de:Hello" }
        send.performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("de:Hello"), sent)
            assertEquals("the engine's own text is not exact", listOf(false), sentExactly)
        }
    }

    /** Send in dictation adds the words to the original and waits, because the edit no longer matches it. */
    @Test
    fun dictationSendWithAnEditJoinsTheOriginalInstead() {
        val translation = translateMode()
        val editor = ComposerTextState(TextFieldValue(DRAFT, TextRange(DRAFT.length)), unsavedEdits = edits)
        val platform = TestDictationPlatform()
        val controller =
            dictationController(platform, editor) { request ->
                request.beginDispatch().also { if (it) sent += request.payload }
            }
        render(translation, dictationController = controller, textState = editor)
        editTranslation(translation, EDITED)
        composeRule.onNodeWithContentDescription(context.getString(R.string.dictate_text)).performClick()
        composeRule.runOnIdle { platform.listener.onReady() }
        composeRule.onNodeWithTag(TRANSLATION).assertTextContains(EDITED)
        composeRule.runOnIdle {
            controller.send()
            platform.listener.onResult("dictated")
        }
        awaitMain { controller.state == ConversationDictationState.Idle }
        composeRule.runOnIdle {
            assertTrue(sent.isEmpty())
            assertEquals("Hello dictated", editor.valueState.value.text)
            assertEquals(EDITED, translation.edit?.text)
            assertTrue(translation.editOutdated("Hello dictated"))
        }
    }

    /** Deleting into a mention removes all of it, so a broken mention never leaves. The rest of the text stays. */
    @Test
    fun deletingIntoAMentionRemovesItWhole() {
        val npub = "npub1" + "a".repeat(58)
        val draft = "Ask @$npub today"
        val translation = translateMode()
        render(translation, textState = ComposerTextState(TextFieldValue(draft), unsavedEdits = edits))
        awaitMain { translation.outgoingFor(draft) == "de:$draft" }
        val cut = "de:Ask @${npub.dropLast(1)} today"
        composeRule.onNodeWithTag(TRANSLATION).performTextReplacement(cut)
        composeRule.runOnIdle { assertEquals("de:Ask  today", translation.edit?.text) }
    }
}
