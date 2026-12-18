package dev.ipf.whitenoise.android.core.agent

import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAnswerRecipient
import dev.ipf.whitenoise.android.ui.conversation.agent.agentDraftInserted
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** A message sent to the composer's chosen agent starts with that agent's mention, written once. */
class AgentMessageAddressTest {
    /** The mention leads the text, written as `@npub` like a mention the picker inserts. */
    @Test
    fun mentionGoesFirstAsThePickerWritesIt() {
        assertEquals("@$NPUB please check the build", addressedToAgent("please check the build", NPUB))
    }

    /** A message that already names the agent anywhere, in any case or with nostr:, is sent as typed. */
    @Test
    fun existingMentionIsNotRepeated() {
        listOf("thanks @$NPUB", "see nostr:$NPUB", "@${NPUB.uppercase()} hi").forEach { text ->
            assertEquals(text, addressedToAgent(text, NPUB))
        }
    }

    /** Without an agent or an npub, or with nothing typed, the text is left alone. */
    @Test
    fun nothingToAddressLeavesTheTextAlone() {
        assertEquals("hello", addressedToAgent("hello", null))
        assertEquals("hello", addressedToAgent("hello", " "))
        assertEquals("  ", addressedToAgent("  ", NPUB))
    }

    /** A command after the mention the picker writes for another agent is sent as is; a bare one gets the mention. */
    @Test
    fun pickedCommandsKeepTheirAgent() {
        listOf("@$OTHER /review now", "nostr:$OTHER  /model fast").forEach { text ->
            assertEquals(text, addressedToAgent(text, NPUB))
        }
        assertEquals("@$NPUB /compact", addressedToAgent("/compact", NPUB))
        assertEquals("@$NPUB /tmp fails", addressedToAgent("/tmp fails", NPUB))
        assertEquals("@$NPUB see @$OTHER /notes", addressedToAgent("see @$OTHER /notes", NPUB))
    }

    /** A message that opens with a Markdown block gets a blank line after the mention, so the block still renders. */
    @Test
    fun leadingBlockKeepsItsOwnLine() {
        val blocks =
            listOf("```kotlin\nval x = 1\n```", "> quoted", "- item", "12. step", "# Title", "    indented") +
                listOf("***\nnext", "- - -", "___")
        blocks.forEach { text ->
            assertEquals("@$NPUB\n\n$text", addressedToAgent(text, NPUB))
        }
        listOf("-1 is fine", "#tag", "1.5 times", "--- not a break", "**bold**").forEach { text ->
            assertEquals("@$NPUB $text", addressedToAgent(text, NPUB))
        }
    }

    /** A path or a longer token that merely contains the npub is ordinary text and still gets the mention. */
    @Test
    fun pathsAndLongerTokensAreNotCommandsOrMentions() {
        assertEquals("@$NPUB /tmp/build.log fails", addressedToAgent("/tmp/build.log fails", NPUB))
        assertEquals("@$NPUB token ${NPUB}xyz", addressedToAgent("token ${NPUB}xyz", NPUB))
    }

    /** An answer drafted for agent A and sent with A chosen keeps one mention; choosing B mentions both. */
    @Test
    fun answerDraftWithChosenAgentDoesNotDuplicateMention() =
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
            assertEquals("@$NPUB Use the second plan", addressedToAgent(draft, NPUB))
            assertEquals("@$OTHER @$NPUB Use the second plan", addressedToAgent(draft, OTHER))
        }

    private companion object {
        const val NPUB = "npub1agent0000000000000000000000000000000000000000000000000000"
        const val OTHER = "npub1other0000000000000000000000000000000000000000000000000000"
    }
}
