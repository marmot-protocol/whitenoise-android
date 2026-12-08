package dev.ipf.whitenoise.android.core.agent

import org.junit.Assert.assertEquals
import org.junit.Test

/** A message sent to the composer's chosen agent starts with that agent's mention, written once. */
class AgentMessageAddressTest {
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

    /** A picked command, alone or after the mention the picker writes for another agent, is sent as is. */
    @Test
    fun commandsAreSentAsPicked() {
        listOf("/compact", "@$OTHER /review now", "nostr:$OTHER  /model fast").forEach { text ->
            assertEquals(text, addressedToAgent(text, NPUB))
        }
        assertEquals("@$NPUB see @$OTHER /notes", addressedToAgent("see @$OTHER /notes", NPUB))
    }

    private companion object {
        const val NPUB = "npub1agent0000000000000000000000000000000000000000000000000000"
        const val OTHER = "npub1other0000000000000000000000000000000000000000000000000000"
    }
}
