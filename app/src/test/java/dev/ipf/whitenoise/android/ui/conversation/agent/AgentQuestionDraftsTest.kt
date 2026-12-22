package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How much [AgentQuestionDrafts] keeps for questions no card shows. */
class AgentQuestionDraftsTest {
    private val drafts = AgentQuestionDrafts(maxDrafts = 2, maxCharacters = 10)

    /** Past the count limit the answer unseen for longest goes, however recently it was first typed. */
    @Test
    fun oldestUnseenAnswerGoesFirst() {
        type("a", "1")
        type("b", "2")
        type("a", "3")
        type("c", "4")

        assertEquals("3", text("a"))
        assertEquals("", text("b"))
        assertEquals("4", text("c"))
    }

    /** Long answers count by their characters, so a few cannot fill memory. */
    @Test
    fun charactersAreBounded() {
        type("a", "123456")
        type("b", "123456")
        assertEquals("", text("a"))
        assertEquals("123456", text("b"))

        type("c", "12345678901")
        assertEquals("", text("c"))
    }

    /** An answer on screen is never dropped to make room, and untouched cards take none. */
    @Test
    fun answersOnScreenAndEmptyCardsDoNotCount() {
        val shown = drafts.draftFor(key("shown"))
        val hide = drafts.show(key("shown"), shown)
        shown.field(QUESTION).setTextAndPlaceCursorAtEnd("12345678901")
        type("a", "1")
        type("b", "2")
        type("empty", "")

        assertEquals("12345678901", text("shown"))
        assertEquals("1", text("a"))
        hide()
    }

    /** An account forgotten while its card is still up does not get the answer back when the card goes. */
    @Test
    fun forgottenAnswerStaysForgottenWhenItsCardGoes() {
        val draft = drafts.draftFor(key("a"))
        val hide = drafts.show(key("a"), draft)
        draft.field(QUESTION).setTextAndPlaceCursorAtEnd("late")

        drafts.forgetAccount(ACCOUNT)
        hide()

        assertTrue(drafts.draftFor(key("a")).isEmpty)
    }

    /** A message removed after its card asked for the answer, but before the card appears, does not get it back. */
    @Test
    fun answerForgottenBeforeItsCardAppearsStaysForgotten() {
        type("a", "kept")
        val draft = drafts.draftFor(key("a"))

        drafts.forgetQuestion(ACCOUNT, "group", "a")
        val hide = drafts.show(key("a"), draft)
        hide()

        assertEquals("", text("a"))
    }

    /** Shows the question at [rowId], enters [text] and hides it again. */
    private fun type(
        rowId: String,
        text: String,
    ) {
        val draft = drafts.draftFor(key(rowId))
        val hide = drafts.show(key(rowId), draft)
        draft.field(QUESTION).setTextAndPlaceCursorAtEnd(text)
        hide()
    }

    /** The text kept for the question at [rowId]. */
    private fun text(rowId: String): String =
        drafts
            .draftFor(key(rowId))
            .field(QUESTION)
            .text
            .toString()

    /** The question at [rowId] in one chat. */
    private fun key(rowId: String) = AgentQuestionKey(ACCOUNT, "group", rowId)

    private companion object {
        const val ACCOUNT = "alice"
        const val QUESTION = "note"
    }
}
