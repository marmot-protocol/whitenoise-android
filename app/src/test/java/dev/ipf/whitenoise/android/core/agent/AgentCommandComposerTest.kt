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

    /** Programmatically built commands with unsafe names are filtered out and refused by insertion. */
    @Test
    fun unsafeProgrammaticCommandsAreDroppedAndNeverInserted() {
        val unsafeCommands =
            listOf(
                AgentSessionCommand("bad cmd", "", null),
                AgentSessionCommand("bad\ncmd", "", null),
                AgentSessionCommand("@npub1victim", "", null),
                AgentSessionCommand("/slash", "", null),
                AgentSessionCommand("ctrl\u0007", "", null),
                AgentSessionCommand("a".repeat(65), "", null),
            )
        val dirtySet =
            AgentCommandSet(
                agentPubkeyHex = "aa",
                agentName = "Claude",
                commands = unsafeCommands + AgentSessionCommand("ok", "a\nb", "c\nd"),
            )

        val filtered = AgentCommandComposer.filter("", listOf(dirtySet))
        assertEquals(listOf(AgentSessionCommand("ok", "a b", "c d")), filtered.single().commands)

        unsafeCommands.forEach { bad ->
            val insertion =
                AgentCommandComposer.insert(
                    text = "draft text",
                    replaceTyped = false,
                    command = bad,
                    mention = agent,
                )
            assertEquals("draft text", insertion.text)
            assertEquals("draft text".length, insertion.selection)
        }
    }

    /** Sessions with more than 64 commands stay filterable up to the 256-command cap. */
    @Test
    fun filteringSearchesAllSanitizedCommandsUpToTheSessionCap() {
        assertEquals(256, MAX_AGENT_SESSION_COMMANDS)
        val commands =
            List(MAX_AGENT_SESSION_COMMANDS + 10) { index ->
                AgentSessionCommand("skill$index", "", null)
            }
        val many = AgentCommandSet(agentPubkeyHex = "aa", agentName = "Claude", commands = commands)

        val sanitized = AgentCommandComposer.sanitizeSets(listOf(many)).single().commands
        assertEquals(MAX_AGENT_SESSION_COMMANDS, sanitized.size)
        assertEquals(
            listOf("skill200"),
            AgentCommandComposer
                .filter("skill200", listOf(many))
                .single()
                .commands
                .map { it.name },
        )
        assertEquals(emptyList<AgentCommandSet>(), AgentCommandComposer.filter("skill256", listOf(many)))
    }

    /** A leading group mention followed by `/` still filters and replaces the slash token in place. */
    @Test
    fun leadingMentionPrefixSupportsSlashFilteringAndInPlaceReplacement() {
        val other = MentionComposer.Candidate(accountIdHex = "bb", npub = "npub1codex", displayName = "Codex")
        assertEquals("", AgentCommandComposer.activeQuery("@npub1agent /", 13))
        assertEquals("co", AgentCommandComposer.activeQuery("@npub1agent /com", 15))
        assertNull(AgentCommandComposer.activeQuery("@npub1agent /com", 6))
        assertNull(AgentCommandComposer.activeQuery("@npub1agent /compact now", 24))

        val sameAgent = AgentCommandComposer.insert("@npub1agent /co", true, compact, agent)
        assertEquals("@npub1agent /compact ", sameAgent.text)
        assertEquals(sameAgent.text.length, sameAgent.selection)

        val switchedAgent = AgentCommandComposer.insert("@npub1agent /mo", true, model, other)
        assertEquals("@npub1codex /model ", switchedAgent.text)
        assertEquals(switchedAgent.text.length, switchedAgent.selection)
        // Moving the caret back inside the switched command still recognizes the query and replaces it cleanly.
        assertEquals("mo", AgentCommandComposer.activeQuery(switchedAgent.text, "@npub1codex /mo".length))
        val replacedAgain = AgentCommandComposer.insert(switchedAgent.text, true, compact, other)
        assertEquals("@npub1codex /compact ", replacedAgain.text)

        val overLeadingMention = AgentCommandComposer.insert("@npub1agent keep it brief", false, compact, agent)
        assertEquals("@npub1agent /compact keep it brief", overLeadingMention.text)
        assertEquals("@npub1agent /compact ".length, overLeadingMention.selection)
    }
}
