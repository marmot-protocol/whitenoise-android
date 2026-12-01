package dev.ipf.whitenoise.android.core.agent

import dev.ipf.whitenoise.android.core.MentionComposer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Filtering and insertion rules for agent slash commands in the composer text. */
class AgentCommandComposerTest {
    private val compact = AgentSessionCommand("compact", "", "Summarise the session")
    private val model = AgentSessionCommand("model", "<name>", "Switch model")
    private val clear = AgentSessionCommand("clear", "", null)
    private val autocompact = AgentSessionCommand("autocompact", "on|off", null)
    private val claude = AgentCommandSet("aa", "Claude", listOf(compact, model, clear, autocompact))
    private val codex = AgentCommandSet("bb", "Codex", listOf(AgentSessionCommand("compress", "", null), model))
    private val agent = MentionComposer.Candidate(accountIdHex = "aa", npub = "npub1agent", displayName = "Claude")

    /** The query is the first word after a leading slash, only while the caret is inside it. */
    @Test
    fun queryIsTheFirstWordAfterALeadingSlashWhileTheCaretIsInIt() {
        assertEquals("", AgentCommandComposer.activeQuery("/", 1))
        assertEquals("com", AgentCommandComposer.activeQuery("/com", 4))
        assertEquals("co", AgentCommandComposer.activeQuery("/com", 3))
        assertNull(AgentCommandComposer.activeQuery("/compact now", 12))
        assertNull(AgentCommandComposer.activeQuery("hi /com", 7))
        assertNull(AgentCommandComposer.activeQuery("/com", 0))
        assertNull(AgentCommandComposer.activeQuery("", 0))
    }

    /** Prefix matches come before contains matches, ignoring case. */
    @Test
    fun prefixMatchesComeBeforeContainsMatchesAndIgnoreCase() {
        val matches = AgentCommandComposer.filter("COMPACT", listOf(claude))
        assertEquals(listOf(compact, autocompact), matches.single().commands)
        val c = AgentCommandComposer.filter("c", listOf(claude)).single().commands
        assertEquals(listOf(compact, clear, autocompact), c)
    }

    /** An empty query lists every command; agents without a match drop out. */
    @Test
    fun emptyQueryListsEveryCommandAndAgentsWithoutAMatchAreDropped() {
        assertEquals(listOf(claude, codex), AgentCommandComposer.filter("", listOf(claude, codex)))
        val matches = AgentCommandComposer.filter("comp", listOf(claude, codex))
        assertEquals(listOf("Claude", "Codex"), matches.map { it.agentName })
        assertEquals(emptyList<AgentCommandSet>(), AgentCommandComposer.filter("zzz", listOf(claude, codex)))
    }

    /** A pick replaces the typed prefix and leaves the caret ready for arguments. */
    @Test
    fun pickReplacesTheTypedPrefixAndLeavesTheCaretForArguments() {
        val insertion = AgentCommandComposer.insert("/mo", replaceTyped = true, command = model)
        assertEquals("/model ", insertion.text)
        assertEquals(7, insertion.selection)
        assertEquals("/model gpt", AgentCommandComposer.insert("/mo gpt", true, model).text)
    }

    /** A pick over existing text goes in front of it and keeps the text. */
    @Test
    fun pickInFrontOfExistingTextKeepsTheText() {
        val insertion = AgentCommandComposer.insert("make it shorter", replaceTyped = false, command = compact)
        assertEquals("/compact make it shorter", insertion.text)
        assertEquals("/compact ".length, insertion.selection)
    }

    /** In a group a pick mentions the agent before the command, once. */
    @Test
    fun groupPickMentionsTheAgentBeforeTheCommandOnce() {
        val insertion = AgentCommandComposer.insert("/com", replaceTyped = true, command = compact, mention = agent)
        assertEquals("@npub1agent /compact ", insertion.text)
        assertEquals(insertion.text.length, insertion.selection)
        val alreadyMentioned = AgentCommandComposer.insert("hi @npub1agent", false, compact, agent)
        assertEquals("/compact hi @npub1agent", alreadyMentioned.text)
    }
}
