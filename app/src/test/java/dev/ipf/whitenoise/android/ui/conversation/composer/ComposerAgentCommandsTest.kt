package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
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
        assertEquals(commands, list.matches)
        assertEquals(typed("/compact "), list.pick(field.text, claude, compact, emptyList()))

        state.onShortcut(field) { error("Closing the list should preserve the draft") }
        assertNull(composerAgentCommandList(commands, field, state.openedOver))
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

    /** Asserts that a command list is open. */
    private fun assertNotNullList(list: ComposerAgentCommandList?) = assertTrue(list != null)
}
