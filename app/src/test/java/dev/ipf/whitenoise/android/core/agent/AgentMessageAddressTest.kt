package dev.ipf.whitenoise.android.core.agent

import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAnswerRecipient
import dev.ipf.whitenoise.android.ui.conversation.agent.agentDraftInserted
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** A missing agent mention goes first and leaves the draft's Markdown structure intact. */
class AgentMessageAddressTest {
    /** The mention leads the text, written as `@npub` like a mention the picker inserts. */
    @Test
    fun mentionGoesFirstAsThePickerWritesIt() {
        assertEquals("@$NPUB please check the build", prependAgentMention("please check the build", NPUB))
    }

    /** A message that opens with a Markdown block gets a blank line after the mention, so the block still renders. */
    @Test
    fun leadingBlockKeepsItsOwnLine() {
        val blocks =
            listOf("```kotlin\nval x = 1\n```", "> quoted", "- item", "12. step", "# Title", "    indented") +
                listOf("***\nnext", "- - -", "___")
        blocks.forEach { text ->
            assertEquals("@$NPUB\n\n$text", prependAgentMention(text, NPUB))
        }
        listOf("-1 is fine", "#tag", "1.5 times", "--- not a break", "**bold**").forEach { text ->
            assertEquals("@$NPUB $text", prependAgentMention(text, NPUB))
        }
    }

    /** Inserting an answer includes the agent it was drafted for. */
    @Test
    fun answerDraftIncludesItsRecipient() =
        runBlocking {
            val draft =
                requireNotNull(
                    agentDraftInserted(
                        text = "Use the second plan",
                        current = "",
                        recipient = AgentAnswerRecipient(NPUB) { false },
                    ),
                )
            assertEquals("@$NPUB Use the second plan", draft)
        }

    private companion object {
        const val NPUB = "npub1agent0000000000000000000000000000000000000000000000000000"
    }
}
