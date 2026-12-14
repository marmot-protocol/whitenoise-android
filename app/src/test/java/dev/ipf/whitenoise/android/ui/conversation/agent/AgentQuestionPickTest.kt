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
    fun groupDraftInsertionAddressesAskingAgentOnce() {
        assertEquals("@$AGENT_NPUB Option 0", agentDraftInserted("Option 0", "", AGENT_NPUB))
        assertEquals(
            "@$AGENT_NPUB Option 0\nOption 1",
            agentDraftInserted("Option 1", "@$AGENT_NPUB Option 0", AGENT_NPUB),
        )
        assertEquals(
            "@$AGENT_NPUB Option 0 Option 1",
            agentDraftInserted("Option 1", "@$AGENT_NPUB Option 0 ", AGENT_NPUB),
        )
        assertEquals("@$AGENT_NPUB hi\nOption 0", agentDraftInserted("Option 0", "hi", AGENT_NPUB))
        assertEquals("Option 0", agentDraftInserted("Option 0", "", null))
    }

    @Test
    fun tapOptionAddressesGroupDraftAndKeepsDirectLabelOnly() {
        val question = asked()
        val messageQuestion = body(question).copy(answerViaMessage = true)
        var groupDraft = ""
        tapOption(
            AgentOptionTap(AgentOptionPick.InsertDraft, messageQuestion, question, "o0", emptyMap(), AGENT_NPUB),
            send = {},
            insertDraft = { text, npub -> groupDraft = agentDraftInserted(text, groupDraft, npub) ?: groupDraft },
            select = {},
        )
        assertEquals("@$AGENT_NPUB Option 0", groupDraft)

        tapOption(
            AgentOptionTap(AgentOptionPick.InsertDraft, messageQuestion, question, "o1", emptyMap(), AGENT_NPUB),
            send = {},
            insertDraft = { text, npub -> groupDraft = agentDraftInserted(text, groupDraft, npub) ?: groupDraft },
            select = {},
        )
        assertEquals("@$AGENT_NPUB Option 0\nOption 1", groupDraft)

        var directDraft = ""
        tapOption(
            AgentOptionTap(
                AgentOptionPick.InsertDraft,
                messageQuestion,
                question,
                "o0",
                emptyMap(),
                mentionNpub = null,
            ),
            send = {},
            insertDraft = { text, npub ->
                directDraft = agentDraftInserted(text, directDraft, npub) ?: directDraft
            },
            select = {},
        )
        assertEquals("Option 0", directDraft)
    }

    @Test
    fun insertingFromTheSheetClosesIt() {
        val seen = mutableListOf<String>()
        closingAfterInsert({ text, npub -> seen += "insert:$text:$npub" }, { seen += "close" })!!("Yes", AGENT_NPUB)
        assertEquals(listOf("insert:Yes:$AGENT_NPUB", "close"), seen)
        assertNull(closingAfterInsert(null) {})
    }

    private companion object {
        const val AGENT_NPUB = "npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq600248"
    }
}
