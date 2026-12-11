package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.state.ComposerShortcut

/** The composer's transient slash-command state: the draft text the Commands shortcut opened the list over. */
@Stable
internal class ComposerAgentCommandState {
    /** Any edit makes the draft differ from this text, which closes a list the shortcut opened. */
    var openedOver by mutableStateOf<String?>(null)

    /**
     * The Commands shortcut: an empty draft gets a `/`, which opens the list as typing it does. Over existing text it
     * opens the list without changing the text, or closes the list it opened.
     */
    fun onShortcut(
        field: TextFieldValue,
        apply: (TextFieldValue) -> Unit,
    ) {
        if (field.text.isEmpty()) {
            openedOver = null
            apply(TextFieldValue("/", TextRange(1)))
        } else {
            openedOver = field.text.takeIf { it != openedOver }
        }
    }
}

/** The commands the list shows, and whether a pick replaces the typed `/word` or goes in front of the text. */
internal data class ComposerAgentCommandList(
    val matches: List<AgentCommandSet>,
    val replaceTyped: Boolean,
    /** Several agents: rows are grouped under each agent's name. */
    val grouped: Boolean,
) {
    /** The draft after picking [command]; in a group the agent is mentioned too, so it reads the command. */
    fun pick(
        text: String,
        set: AgentCommandSet,
        command: AgentSessionCommand,
        mentionCandidates: List<MentionComposer.Candidate>,
    ): TextFieldValue {
        val mention = mentionCandidates.firstOrNull { it.accountIdHex.equals(set.agentPubkeyHex, ignoreCase = true) }
        val insertion = AgentCommandComposer.insert(text, replaceTyped, command, mention)
        return TextFieldValue(insertion.text, TextRange(insertion.selection))
    }
}

/**
 * The list for [field]: every command when opened by the shortcut, or matches for a leading `/word` the caret is in.
 * A pick replaces an active slash prefix in either mode. Null without commands, with a selection, or without matches.
 */
internal fun composerAgentCommandList(
    commands: List<AgentCommandSet>,
    field: TextFieldValue,
    openedOver: String?,
): ComposerAgentCommandList? {
    val sanitized = AgentCommandComposer.sanitizeSets(commands)
    return composerSanitizedAgentCommandList(sanitized, field, openedOver)
}

/** Builds the composer command list from already-sanitized [commands] without re-sanitizing on every keystroke. */
internal fun composerSanitizedAgentCommandList(
    commands: List<AgentCommandSet>,
    field: TextFieldValue,
    openedOver: String?,
): ComposerAgentCommandList? {
    if (commands.isEmpty() || !field.selection.collapsed) return null
    val query = AgentCommandComposer.activeQuery(field.text, field.selection.start)
    val grouped = commands.size > 1
    val list =
        when {
            openedOver == field.text -> ComposerAgentCommandList(commands, query != null, grouped)
            query != null ->
                ComposerAgentCommandList(AgentCommandComposer.filterSanitized(query, commands), true, grouped)
            else -> null
        }
    return list?.takeIf { it.matches.isNotEmpty() }
}

/** The Commands shortcut appears only where an agent's session lists commands, and is never offered while editing. */
internal fun composerAgentCommandShortcuts(
    commands: List<AgentCommandSet>,
    editing: Boolean,
): Set<ComposerShortcut> =
    if (!editing && commands.any { set -> set.commands.any { AgentCommandComposer.isValidCommandName(it.name) } }) {
        setOf(ComposerShortcut.Commands)
    } else {
        emptySet()
    }

/**
 * The Commands toolbar action. It keeps one identity per draft, so the toolbar bindings stay equal across keystrokes,
 * and reads the draft when tapped. Focusing the field keeps or brings up the keyboard under the list.
 */
@Composable
internal fun rememberComposerCommandsShortcut(
    state: ComposerAgentCommandState,
    textState: ComposerTextState,
    focus: FocusRequester,
    apply: (TextFieldValue) -> Unit,
): () -> Unit {
    val latestApply by rememberUpdatedState(apply)
    return remember(state, textState, focus) {
        {
            state.onShortcut(textState.valueState.value) { latestApply(it) }
            runCatching { focus.requestFocus() }
        }
    }
}
