package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.core.agent.MAX_AGENT_SESSION_COMMANDS
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Composer list state, grouping, shortcut visibility and saved settings for agent commands. */
class ComposerAgentCommandsTest {
    private val compact = AgentSessionCommand("compact", "", null)
    private val model = AgentSessionCommand("model", "<name>", null)
    private val claude = AgentCommandSet("aa", "Claude", listOf(compact, model))
    private val codex = AgentCommandSet("bb", "Codex", listOf(model))
    private val members =
        listOf(
            MentionComposer.Candidate(accountIdHex = "cc", npub = "npub1person", displayName = "Ana"),
            MentionComposer.Candidate(accountIdHex = "BB", npub = "npub1codex", displayName = "Codex"),
        )

    /** A draft holding [text] with the caret at its end. */
    private fun typed(text: String) = TextFieldValue(text, TextRange(text.length))

    /** Without an agent session `/` opens no list. */
    @Test
    fun withoutAnAgentSessionSlashStaysLiteral() {
        assertNull(composerAgentCommandList(emptyList(), typed("/"), openedOver = null))
        assertNull(composerAgentCommandList(emptyList(), typed("hello"), openedOver = "hello"))
        assertEquals(emptySet<ComposerShortcut>(), composerAgentCommandShortcuts(emptyList(), editing = false))
    }

    @Test
    fun typedSlashFiltersAndClosesWithoutMatchesOrAfterTheFirstWord() {
        val list = checkNotNull(composerAgentCommandList(listOf(claude), typed("/mo"), openedOver = null))
        assertEquals(listOf(model), list.matches.single().commands)
        assertTrue(list.replaceTyped)
        assertFalse(list.grouped)
        assertNull(composerAgentCommandList(listOf(claude), typed("/zz"), openedOver = null))
        assertNull(composerAgentCommandList(listOf(claude), typed("/model x"), openedOver = null))
        assertNull(composerAgentCommandList(listOf(claude), TextFieldValue("/mo", TextRange(0, 3)), null))
    }

    /** Several agents each get their own group of rows. */
    @Test
    fun severalAgentsGroupTheirRows() {
        val list = checkNotNull(composerAgentCommandList(listOf(claude, codex), typed("/"), openedOver = null))
        assertTrue(list.grouped)
        assertEquals(listOf("Claude", "Codex"), list.matches.map { it.agentName })
    }

    @Test
    fun shortcutInsertsSlashOnAnEmptyDraftAndOpensOverExistingTextWithoutChangingIt() {
        val state = ComposerAgentCommandState()
        var applied: TextFieldValue? = null
        state.onShortcut(TextFieldValue("")) { applied = it }
        assertEquals(typed("/"), applied)
        assertNotNullList(composerAgentCommandList(listOf(claude), typed("/"), state.openedOver))

        applied = null
        state.onShortcut(typed("tidy up")) { applied = it }
        assertNull(applied)
        val list = checkNotNull(composerAgentCommandList(listOf(claude), typed("tidy up"), state.openedOver))
        state.listOpen = true
        assertFalse(list.replaceTyped)
        assertEquals("/compact tidy up", list.pick("tidy up", claude, compact, emptyList()).text)
        // Any edit closes the list; a second tap over the same text closes it too.
        assertNull(composerAgentCommandList(listOf(claude), typed("tidy up!"), state.openedOver))
        state.onShortcut(typed("tidy up")) { applied = it }
        assertNull(composerAgentCommandList(listOf(claude), typed("tidy up"), state.openedOver))
    }

    @Test
    fun shortcutOpensEveryCommandOverAnUnmatchedPrefix() {
        val commands = listOf(claude)
        val field = typed("/zz")
        val state = ComposerAgentCommandState()
        assertNull(composerAgentCommandList(commands, field, state.openedOver))

        state.onShortcut(field) { error("Opening the list should preserve the draft") }
        val list = checkNotNull(composerAgentCommandList(commands, field, state.openedOver))
        state.listOpen = true
        assertEquals(commands, list.matches)
        assertEquals(typed("/compact "), list.pick(field.text, claude, compact, emptyList()))

        state.onShortcut(field) { error("Closing the list should preserve the draft") }
        assertNull(composerAgentCommandList(commands, field, state.openedOver, state.dismissedOver))
    }

    /** A group pick mentions the picked agent the same way the mention picker does. */
    @Test
    fun groupPickMentionsThatAgentLikeTheMentionPicker() {
        val list = checkNotNull(composerAgentCommandList(listOf(claude, codex), typed("/mo"), openedOver = null))
        val picked = list.pick("/mo", codex, model, members)
        assertEquals("@npub1codex /model ", picked.text)
        assertEquals(TextRange(picked.text.length), picked.selection)
        // In a direct chat no candidates are passed, so only the command is inserted.
        assertEquals("/model ", list.pick("/mo", codex, model, emptyList()).text)
    }

    /** A draft that already mentions an agent lists only that agent's commands, so a pick keeps the mention. */
    @Test
    fun mentionedAgentListsOnlyItsOwnCommandsAndKeepsTheMention() {
        val addressed = typed("@npub1codex /")
        val list = checkNotNull(composerAgentCommandList(listOf(claude, codex), addressed, null, null, members))
        assertFalse(list.grouped)
        assertEquals(listOf("Codex"), list.matches.map { it.agentName })
        assertEquals("@npub1codex /model ", list.pick(addressed.text, codex, model, members).text)
        // A person or an unknown mention up front does not narrow the list.
        val person = composerAgentCommandList(listOf(claude, codex), typed("@npub1person /"), null, null, members)
        assertEquals(listOf("Claude", "Codex"), checkNotNull(person).matches.map { it.agentName })
        val unknown = composerAgentCommandList(listOf(claude, codex), typed("@npub1nobody /"), null, null, members)
        assertTrue(checkNotNull(unknown).grouped)

        for (text in listOf("@npub1codex ", "@npub1codex", "@npub1codex\n", "@npub1codex\n/")) {
            val draft = typed(text)
            val shortcut = composerAgentCommandList(listOf(claude, codex), draft, text, null, members)
            assertEquals(listOf(codex), checkNotNull(shortcut).matches)
            assertEquals("@npub1codex /model ", shortcut.pick(text, codex, model, members).text)
        }
        val onNextLine = composerAgentCommandList(listOf(claude, codex), typed("@npub1codex\n/"), null, null, members)
        assertEquals(listOf(codex), checkNotNull(onNextLine).matches)
    }

    /** A known agent without usable commands keeps other agents from taking over its mention. */
    @Test
    fun knownAgentWithoutCommandsNeverOffersAnotherAgentsRows() {
        val field = typed("@npub1codex /")
        val mentionOnly = typed("@npub1codex")
        for (unavailable in listOf(emptyList(), listOf(AgentSessionCommand("invalid name", "", null)))) {
            val commands = listOf(claude, codex.copy(commands = unavailable))
            assertNull(composerAgentCommandList(commands, field, null, null, members))
            assertNull(composerAgentCommandList(commands, field, field.text, null, members))
            assertNull(composerAgentCommandList(commands, mentionOnly, mentionOnly.text, null, members))
        }
    }

    /** A known agent without a roster entry keeps its draft mention and offers no pick. */
    @Test
    fun departedAgentCannotBeReplacedInAnExistingDraft() {
        val departedNpub = "npub1hwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwasxw04hu"
        val departed = AgentCommandSet("bb".repeat(32), "", emptyList())
        val field = typed("@$departedNpub /")
        val commands = listOf(claude, departed)
        assertNull(composerAgentCommandList(commands, field, null, null, emptyList()))
        assertNull(composerAgentCommandList(commands, field, field.text, null, emptyList()))
        assertEquals(listOf(claude), checkNotNull(composerAgentCommandList(commands, field, null)).matches)
        val unknown = composerAgentCommandList(listOf(claude), field, null, null, members)
        assertEquals(listOf(claude), checkNotNull(unknown).matches)
    }

    @Test
    fun shortcutIsOfferedOnlyWithAnAgentAndNeverWhileEditing() {
        assertEquals(setOf(ComposerShortcut.Commands), composerAgentCommandShortcuts(listOf(claude), editing = false))
        assertEquals(emptySet<ComposerShortcut>(), composerAgentCommandShortcuts(listOf(claude), editing = true))
    }

    /** An unpinned Commands action is reachable from the Plus menu; a pinned one is not repeated there. */
    @Test
    fun plusMenuOffersCommandsOnlyWhileUnpinned() {
        val menu = ComposerMenuTextShortcuts(onCommands = {})
        assertTrue(ComposerShortcut.Commands in composerMenuTextShortcuts)
        assertNotNull(menu.onlyHidden(setOf(ComposerShortcut.Commands)).onCommands)
        assertNull(menu.onlyHidden(emptySet()).onCommands)
    }

    /** The shortcut is off by default and survives saved settings and their migration. */
    @Test
    fun shortcutIsOffByDefaultAndSurvivesSavedSettings() {
        assertFalse(ComposerShortcut.Commands in ComposerToolbarSettings().shortcuts)
        assertTrue(ComposerShortcut.Commands in ComposerShortcut.entries)
        val older =
            ComposerToolbarSettings.decode("""{"version":4,"shortcuts":["more","emoji"],"rightShortcuts":[]}""")
        assertEquals(listOf(ComposerShortcut.Agent, ComposerShortcut.More, ComposerShortcut.Emoji), older.shortcuts)
        val olderWithCommands =
            ComposerToolbarSettings.decode("""{"version":4,"shortcuts":["more","commands"],"rightShortcuts":[]}""")
        assertEquals(
            listOf(ComposerShortcut.Agent, ComposerShortcut.More, ComposerShortcut.Commands),
            olderWithCommands.shortcuts,
        )
        val chosen = ComposerToolbarSettings(listOf(ComposerShortcut.More, ComposerShortcut.Commands))
        assertEquals(chosen.shortcuts, ComposerToolbarSettings.decode(chosen.encode()).shortcuts)
        // An unknown shortcut in a supported record leaves the known shortcuts intact.
        val withUnknown =
            ComposerToolbarSettings.decode(
                """{"version":5,"shortcuts":["more","future","commands"],"rightShortcuts":["future"]}""",
            )
        assertEquals(chosen.shortcuts, withUnknown.shortcuts)
    }

    /** Unsafe programmatic commands are dropped from shortcut-opened lists and hide the shortcut when none remain. */
    @Test
    fun unsafeProgrammaticCommandsAreSanitizedAcrossShortcutAndListModes() {
        val onlyUnsafe =
            AgentCommandSet(
                agentPubkeyHex = "aa",
                agentName = "Claude",
                commands =
                    listOf(
                        AgentSessionCommand("bad cmd", "", null),
                        AgentSessionCommand("/leading", "", null),
                        AgentSessionCommand("@npub1victim", "", null),
                    ),
            )
        assertEquals(emptySet<ComposerShortcut>(), composerAgentCommandShortcuts(listOf(onlyUnsafe), editing = false))
        assertNull(composerAgentCommandList(listOf(onlyUnsafe), typed("hello"), openedOver = "hello"))

        val mixed = onlyUnsafe.copy(commands = onlyUnsafe.commands + compact)
        val opened = checkNotNull(composerAgentCommandList(listOf(mixed), typed("hello"), openedOver = "hello"))
        assertEquals(listOf(compact), opened.matches.single().commands)
    }

    /** UI suggestion rows stay bounded at 64 fairly across agents while filtering reaches all 256 commands. */
    @Test
    fun renderedSuggestionRowsAreCappedWhileFilteringSearchesBeyondSixtyFourCommands() {
        val largeSet =
            AgentCommandSet(
                agentPubkeyHex = "aa",
                agentName = "Claude",
                commands = List(MAX_AGENT_SESSION_COMMANDS) { index -> AgentSessionCommand("skill$index", "", null) },
            )

        // Filtering finds commands up to the 256-command session cap.
        val filtered = checkNotNull(composerAgentCommandList(listOf(largeSet), typed("/skill255"), openedOver = null))
        assertEquals(
            listOf("skill255"),
            filtered.matches
                .single()
                .commands
                .map { it.name },
        )

        // Unfiltered single-agent list renders at most MAX_VISIBLE_AGENT_COMMAND_ROWS rows.
        val boundedSingle = boundedAgentCommandSuggestionSets(listOf(largeSet))
        assertEquals(MAX_VISIBLE_AGENT_COMMAND_ROWS, boundedSingle.single().commands.size)
        assertEquals(
            "skill0",
            boundedSingle
                .single()
                .commands
                .first()
                .name,
        )
        assertEquals(
            "skill${MAX_VISIBLE_AGENT_COMMAND_ROWS - 1}",
            boundedSingle
                .single()
                .commands
                .last()
                .name,
        )

        // Both agents remain visible under the 64-row cap even when the first agent has >= 64 commands.
        val secondAgent =
            AgentCommandSet("bb", "Codex", List(50) { index -> AgentSessionCommand("b$index", "", null) })
        val boundedPair = boundedAgentCommandSuggestionSets(listOf(largeSet, secondAgent))
        assertEquals(listOf("Claude", "Codex"), boundedPair.map { it.agentName })
        assertEquals(listOf(32, 32), boundedPair.map { it.commands.size })
        assertEquals(MAX_VISIBLE_AGENT_COMMAND_ROWS, boundedPair.sumOf { it.commands.size })
        // Filtering across both agents still reaches the 256th command on agent 1 and tail commands on agent 2.
        val filteredPair =
            checkNotNull(composerAgentCommandList(listOf(largeSet, secondAgent), typed("/skill255"), openedOver = null))
        assertEquals(listOf("Claude"), filteredPair.matches.map { it.agentName })
        assertEquals(
            listOf("skill255"),
            filteredPair.matches
                .single()
                .commands
                .map { it.name },
        )
    }

    /** Multi-agent row budgeting redistributes unused rows fairly and caps total visible agents at 64. */
    @Test
    fun multiAgentSuggestionBudgetRedistributesUnusedRowsAndCapsAgentCount() {
        val smallAgent =
            AgentCommandSet("aa", "Alpha", List(5) { index -> AgentSessionCommand("a$index", "", null) })
        val secondLarge =
            AgentCommandSet("bb", "Beta", List(100) { index -> AgentSessionCommand("b$index", "", null) })
        val thirdLarge =
            AgentCommandSet("cc", "Gamma", List(100) { index -> AgentSessionCommand("c$index", "", null) })
        val boundedTriple = boundedAgentCommandSuggestionSets(listOf(smallAgent, secondLarge, thirdLarge))
        assertEquals(listOf("Alpha", "Beta", "Gamma"), boundedTriple.map { it.agentName })
        assertEquals(listOf(5, 30, 29), boundedTriple.map { it.commands.size })
        assertEquals(MAX_VISIBLE_AGENT_COMMAND_ROWS, boundedTriple.sumOf { it.commands.size })

        // More agents than the row budget keeps the first 64 agents with one command each.
        val manyAgents =
            List(MAX_VISIBLE_AGENT_COMMAND_ROWS + 6) { index ->
                AgentCommandSet(
                    agentPubkeyHex = index.toString(16).padStart(2, '0'),
                    agentName = "Agent$index",
                    commands = listOf(AgentSessionCommand("cmd$index", "", null), compact),
                )
            }
        val boundedMany = boundedAgentCommandSuggestionSets(manyAgents)
        assertEquals(MAX_VISIBLE_AGENT_COMMAND_ROWS, boundedMany.size)
        assertTrue(boundedMany.all { it.commands.size == 1 })
    }

    @Test
    fun shortcutTogglesBareSlashManualModeAndActiveMentions() {
        val commands = listOf(claude)
        val state = ComposerAgentCommandState()
        var draft = TextFieldValue("")

        // Empty -> inserts `/`; when list is visible over bare `/`, tapping again removes `/` and closes.
        assertTrue(state.onShortcut(draft) { draft = it })
        assertEquals(typed("/"), draft)
        state.listOpen = composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver) != null
        assertTrue(state.listOpen)
        assertFalse(state.onShortcut(draft) { draft = it })
        assertEquals(TextFieldValue("", TextRange(0)), draft)
        assertFalse(state.listOpen)

        // Manual/FullScreen mode (listOpen = false): tapping `/` over `/mo` opens instead of closing.
        draft = typed("/mo")
        state.listOpen = false
        assertTrue(state.onShortcut(draft) { draft = it })
        assertEquals(typed("/mo"), draft)
        assertNotNullList(composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver))
        state.close()
        assertFalse(state.listOpen)

        // Over a `/` the user typed, tapping again closes the list but keeps their `/`.
        draft = typed("/")
        assertTrue(state.onShortcut(draft) { draft = it })
        assertEquals(typed("/"), draft)
        state.listOpen = composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver) != null
        assertTrue(state.listOpen)
        assertFalse(state.onShortcut(draft) { draft = it })
        assertEquals(typed("/"), draft)
        assertFalse(state.listOpen)
        assertNull(composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver))
        state.close()

        // Opening over an active `@mention` query sets openedOver so commands take priority over mentions.
        draft = typed("@ali")
        state.syncDraft(draft.text)
        assertTrue(state.onShortcut(draft) { draft = it })
        assertEquals("@ali", state.openedOver)
        assertNotNullList(composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver))
        state.close()
    }

    @Test
    fun shortcutDismissesTypedPrefixLeadingMentionAndSelectionCleanly() {
        val commands = listOf(claude)
        val state = ComposerAgentCommandState()

        // Active typed `/mo` cycle: close -> reopen full list -> close again (must NOT reopen filtered `/mo`!).
        var draft = typed("/mo")
        state.listOpen = composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver) != null
        assertFalse(state.onShortcut(draft) { draft = it })
        assertNull(composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver))
        assertTrue(state.onShortcut(draft) { draft = it })
        val reopened = composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver)
        state.listOpen = reopened != null
        assertEquals(commands, reopened?.matches)
        assertFalse(state.onShortcut(draft) { draft = it })
        assertNull(composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver))

        // Back dismissal on a shortcut-opened list over `/mo` also suppresses the underlying typed query.
        assertTrue(state.onShortcut(draft) { draft = it })
        state.listOpen = true
        assertTrue(state.dismiss(draft))
        assertNull(composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver))

        // Leading `@npub1... /` with list open closes on a single tap.
        draft = typed("@npub1codex /")
        state.syncDraft(draft.text)
        state.listOpen = composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver) != null
        assertTrue(state.listOpen)
        assertFalse(state.onShortcut(draft) { draft = it })
        assertNull(composerAgentCommandList(commands, draft, state.openedOver, state.dismissedOver))

        // Editing away and backspacing to the original text never resurrects stale anchors.
        state.syncDraft("@npub1codex /m")
        assertNull(state.openedOver)
        assertNull(state.dismissedOver)

        // Non-collapsed selection collapses so tapping `/` always shows the list immediately.
        var selected = TextFieldValue("hello world", TextRange(0, 5))
        state.syncDraft(selected.text)
        state.listOpen = false
        assertTrue(state.onShortcut(selected) { selected = it })
        assertTrue(selected.selection.collapsed)
        assertNotNullList(composerAgentCommandList(commands, selected, state.openedOver, state.dismissedOver))
    }

    /** Asserts that a command list is open. */
    private fun assertNotNullList(list: ComposerAgentCommandList?) = assertTrue(list != null)
}
