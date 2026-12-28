package dev.ipf.whitenoise.android.state

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The composer replaced by a new one, as after the lock, over the edits its controller keeps. */
@RunWith(RobolectricTestRunner::class)
class ConversationUnsavedEditsTest {
    private val edits = ConversationUnsavedEdits()

    /** Only the edit in progress continues. The ordinary draft stays separate and returns when that edit ends. */
    @Test fun aNewComposerContinuesTheEditAndKeepsTheOrdinaryDraft() {
        edits.messageId = "one"
        composer().apply {
            beginEdit("one", "First")
            updateValueFromUser(TextFieldValue("First, revised", TextRange(5), composition = TextRange(0, 5)))
        }
        val remounted = composer()
        remounted.beginEdit("one", "First")
        assertEquals(TextFieldValue("First, revised", TextRange(5)), remounted.valueState.value)
        remounted.finishEdit()
        assertEquals(DRAFT, remounted.valueState.value)
        assertEquals("the returning draft is not a revision", "First, revised", edits.messageRevision("one")?.text)
    }

    /** Moving to another message drops the first revision, for the new edit and for a later return to the first. */
    @Test fun aDifferentEditDropsTheRevision() {
        edits.messageId = "one"
        val composer = composer()
        composer.beginEdit("one", "First")
        composer.updateValueFromUser(TextFieldValue("First, revised"))
        edits.messageId = "two"
        composer.beginEdit("two", "Second")
        assertEquals("Second", composer.valueState.value.text)
        edits.messageId = "one"
        composer.beginEdit("one", "First")
        assertEquals("First", composer.valueState.value.text)
    }

    /** Typing that lands after the edit was sent or cancelled, before the composer left edit mode, is not kept. */
    @Test fun typingAfterTheEditEndedIsNotKept() {
        edits.messageId = "one"
        val composer = composer()
        composer.beginEdit("one", "First")
        edits.messageId = null
        composer.updateValueFromUser(TextFieldValue("Too late"))
        edits.messageId = "one"
        assertNull(edits.messageRevision("one"))
    }

    /** A send that settles late empties the composer it came from, not the edit its replacement continued. */
    @Test fun aLateSendInAReplacedComposerKeepsTheNewerRevision() {
        val replaced = composer()
        replaced.updateValueFromUser(TextFieldValue("First"))
        val settleSend = replaced.captureCaptionSettlementOwnership()
        edits.messageId = "one"
        replaced.beginEdit("one", "First")
        val current = composer()
        current.beginEdit("one", "First")
        current.updateValueFromUser(TextFieldValue("First, revised"))
        assertTrue("the late send still owns its own composer", settleSend())
        assertEquals("First, revised", edits.messageRevision("one")?.text)
    }

    /** A finished send drops the edited translation it delivered, never one the person has changed since. */
    @Test fun aFinishedSendDropsOnlyTheTranslationItDelivered() {
        for (changedSince in listOf(false, true)) {
            val composer = composer()
            val sent = ComposerTranslationEdit(DRAFT.text, "de", "Edited")
            edits.translation = sent
            val settleSend = composer.captureCaptionSettlementOwnership()
            if (changedSince) edits.translation = sent.copy(text = "Edited again")
            assertTrue(settleSend())
            assertEquals(if (changedSince) "Edited again" else null, edits.translation?.text)
        }
    }

    /** A send accepted after the person changed the translation leaves the original and that change in place. */
    @Test fun anAcceptedSendKeepsATranslationChangedSince() {
        for (changedSince in listOf(true, false)) {
            val composer = composer()
            edits.changeTranslation(ComposerTranslationEdit(DRAFT.text, "de", "Edited"))
            val sent = composer.acceptanceToken()
            if (changedSince) edits.changeTranslation(ComposerTranslationEdit(DRAFT.text, "de", "Edited again"))
            assertEquals(!changedSince, composer.clearAccepted(sent))
            assertEquals(if (changedSince) DRAFT.text else "", composer.valueState.value.text)
            assertEquals(if (changedSince) "Edited again" else null, edits.translation?.text)
        }
    }

    /** A returning group editor keeps its opened values, so another admin's change does not look like an edit. */
    @Test fun aReturningGroupEditorKeepsTheValuesItOpenedWith() {
        val opened = conversationTimelineTestGroup().copy(description = "Opened")
        val controller = ConversationController(appState = conversationAppState("account"), initialGroup = opened)
        controller.openGroupEdit().name.setTextAndPlaceCursorAtEnd("Typed name")
        controller.group = opened.copy(description = "Changed by another admin")
        val returned = controller.openGroupEdit()
        assertEquals("Typed name", returned.name.text.toString())
        assertEquals("Opened", returned.openedDescription)
        assertEquals("Opened", returned.description.text.toString())
        controller.onCleared()
    }

    /** A composer over the same kept edits, starting from the ordinary draft. */
    private fun composer() = ComposerTextState(DRAFT, unsavedEdits = edits)

    private companion object {
        val DRAFT = TextFieldValue("Ordinary draft", TextRange(3))
    }
}
