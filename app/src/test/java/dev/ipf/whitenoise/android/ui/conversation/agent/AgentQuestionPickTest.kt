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

    /** The question author gets one leading mention in groups. DMs keep the plain label. */
    @Test
    fun tappedOptionAddressesTheAskingAgentInGroupsOnly() {
        assertEquals("@npub1agent Option 0", tapInto("", "npub1agent"))
        assertEquals("Hello @npub1agent\nOption 0", tapInto("Hello @npub1agent", "npub1agent"))
        assertEquals("Option 0", tapInto("", null))
        assertEquals("Draft Option 0", tapInto("Draft ", null))
        assertNull(tapInto("Draft", ""))
    }

    /** An unrelated mention or a longer npub must not suppress the intended recipient. */
    @Test
    fun keepsDraftFormattingWhenAddingAnAddress() {
        assertEquals("@npub1agent hello\nOption 0", tapInto("hello", "npub1agent"))
        assertEquals("@npub1agent @npub1agent2\nOption 0", tapInto("@npub1agent2", "npub1agent"))
        assertEquals("@npub1agent @npub1other /help\nOption 0", tapInto("@npub1other /help", "npub1agent"))
        assertEquals("@npub1agent\n\n- List\nOption 0", tapInto("- List", "npub1agent"))
        assertEquals("nostr:npub1agent Option 0", tapInto("nostr:npub1agent ", "npub1agent"))
    }

    /** Route a real option tap through draft insertion. Neither selection nor immediate send is allowed. */
    private fun tapInto(
        current: String,
        agentNpub: String?,
    ): String? {
        val question = asked()
        val body = body(question).copy(answerViaMessage = true)
        var draft: String? = null
        tapOption(
            AgentOptionTap(AgentOptionPick.InsertDraft, body, question, "o0", emptyMap()),
            send = { error("An option must not send before review") },
            insertDraft = { draft = agentDraftInserted(it, current, agentNpub) },
            select = { error("An option should fill the composer") },
        )
        return draft
    }

    @Test
    fun insertingFromTheSheetClosesIt() {
        val seen = mutableListOf<String>()
        val insert = closingAfterInsert({ label, address -> seen += "$address:$label" }, { seen += "close" })
        requireNotNull(insert)("Yes", "npub1agent")
        assertEquals(listOf("npub1agent:Yes", "close"), seen)
        assertNull(closingAfterInsert(null) {})
    }
}
