package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentQuestionPickTest {
    private fun asked(
        id: String = "q",
        multiple: Boolean = false,
        allowText: Boolean = false,
        secret: Boolean = false,
        options: Int = 2,
    ) = AgentQuestion(
        id = id,
        header = null,
        text = "Which?",
        options = List(options) { AgentQuestionOption("o$it", "Option $it", null) },
        multiple = multiple,
        allowText = allowText,
        secret = secret,
    )

    private fun body(vararg questions: AgentQuestion) =
        AgentItemBody.Question(
            answerViaMessage = false,
            questions = questions.toList(),
            answers = null,
        )

    @Test
    fun oneExclusiveQuestionWithOptionsIsAQuickPick() {
        assertTrue(isSingleQuickPick(body(asked())))
    }

    @Test
    fun anyOtherShapeKeepsSend() {
        assertFalse(isSingleQuickPick(body(asked(), asked(id = "r"))))
        assertFalse(isSingleQuickPick(body(asked(multiple = true))))
        assertFalse(isSingleQuickPick(body(asked(allowText = true))))
        assertFalse(isSingleQuickPick(body(asked(secret = true))))
        assertFalse(isSingleQuickPick(body(asked(options = 0))))
        assertFalse(isSingleQuickPick(body()))
    }

    @Test
    fun draftInsertionJoinsOnItsOwnLine() {
        assertEquals("Yes", agentDraftInserted("Yes", ""))
        assertEquals("Yes", agentDraftInserted("Yes", "  \n"))
        assertEquals("hi\nYes", agentDraftInserted("Yes", "hi"))
        assertEquals("hi Yes", agentDraftInserted("Yes", "hi "))
        assertNull(agentDraftInserted("  ", "hi"))
    }

    @Test
    fun insertingFromTheSheetClosesIt() {
        val seen = mutableListOf<String>()
        closingAfterInsert({ seen += "insert:$it" }, { seen += "close" })!!("Yes")
        assertEquals(listOf("insert:Yes", "close"), seen)
        assertNull(closingAfterInsert(null) {})
    }
}
