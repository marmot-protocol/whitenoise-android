package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.core.agent.leadingAgentMentionNpub
import dev.ipf.whitenoise.android.core.canonicalNpubHex
import dev.ipf.whitenoise.android.state.ComposerShortcut

/** The composer's transient slash-command state: shortcut-opened, dismissed, and live list visibility. */
@Stable
internal class ComposerAgentCommandState {
    /** Exact draft text the Commands shortcut opened the list over; cleared on any subsequent text edit. */
    var openedOver by mutableStateOf<String?>(null)

    /** Exact draft text whose typed `/prefix` list the user explicitly dismissed; cleared on any edit. */
    var dismissedOver by mutableStateOf<String?>(null)

    /** Whether the slash-command list is currently rendered; read only by the Commands toolbar button. */
    var listOpen by mutableStateOf(false)

    /** Whether the draft's bare `/` was typed by the Commands shortcut, so dismissing the list takes it back out. */
    private var insertedSlash by mutableStateOf(false)

    /** Clears transient open/dismissed anchors once the draft diverges so stale state never resurrects. */
    fun syncDraft(text: String) {
        if (openedOver != null && openedOver != text) openedOver = null
        if (dismissedOver != null && dismissedOver != text) dismissedOver = null
        if (insertedSlash && text != "/") insertedSlash = false
    }

    /** Retires any open or dismissed command list state (e.g. edit mode, voice capture, or overlay swap). */
    fun close() {
        openedOver = null
        dismissedOver = null
        listOpen = false
        insertedSlash = false
    }

    /**
     * Dismisses an open slash-command list; returns true if consumed. A `/` the shortcut typed into an empty draft is
     * removed through [apply], so dismissing returns the composer to how it was before the tap.
     */
    fun dismiss(
        field: TextFieldValue,
        apply: (TextFieldValue) -> Unit = {},
    ): Boolean {
        if (insertedSlash && field.text == "/") {
            close()
            apply(TextFieldValue("", TextRange(0)))
            return true
        }
        val query =
            if (field.selection.collapsed) {
                AgentCommandComposer.activeQuery(field.text, field.selection.start)
            } else {
                null
            }
        val consumed =
            when {
                openedOver == field.text -> {
                    openedOver = null
                    if (query != null) dismissedOver = field.text
                    true
                }
                query != null && dismissedOver != field.text && listOpen -> {
                    dismissedOver = field.text
                    true
                }
                else -> false
            }
        listOpen = false
        return consumed
    }

    /** Whether tapping the Commands shortcut with [field] opens the list rather than closing it. */
    fun opensOnShortcut(field: TextFieldValue): Boolean = field.text.isEmpty() || !listOpen

    /**
     * Toggles the Commands shortcut based on actual list visibility ([listOpen]). Returns `true` when opening the
     * list and `false` when closing it.
     * - Empty draft: inserts `/` and opens the list.
     * - List currently visible: closes it as Back does, removing a `/` this shortcut typed and keeping a typed one,
     *   and suppresses the underlying typed query for this exact text so the list never snaps back open.
     * - List not visible (including Manual/FullScreen mode, unmatched `/prefix`, dismissed prefix, or non-collapsed
     *   selection): collapses any selection, clears dismissal, and opens the full list.
     */
    fun onShortcut(
        field: TextFieldValue,
        apply: (TextFieldValue) -> Unit,
    ): Boolean {
        val opening = opensOnShortcut(field)
        when {
            field.text.isEmpty() -> {
                close()
                insertedSlash = true
                apply(TextFieldValue("/", TextRange(1)))
            }
            !opening -> dismiss(field, apply)
            else -> {
                if (!field.selection.collapsed) {
                    apply(field.copy(selection = TextRange(field.selection.end)))
                }
                dismissedOver = null
                openedOver = field.text
            }
        }
        return opening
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
 * The list for [field]: every command when opened by the shortcut, or matches for a leading `/word` the caret is in
 * unless explicitly dismissed for this exact text. A pick replaces an active slash prefix in either mode. Null without
 * commands, with a selection, or without matches.
 */
internal fun composerAgentCommandList(
    commands: List<AgentCommandSet>,
    field: TextFieldValue,
    openedOver: String?,
    dismissedOver: String? = null,
    mentionCandidates: List<MentionComposer.Candidate>? = null,
): ComposerAgentCommandList? =
    composerSanitizedAgentCommandList(
        ComposerCommandCatalog(commands),
        field,
        openedOver,
        dismissedOver,
        mentionCandidates,
    )

/** Keeps agent identities even if sanitizing their advertised commands leaves no rows. */
internal class ComposerCommandCatalog(
    commands: List<AgentCommandSet>,
) {
    val knownAgentIds = commands.mapTo(HashSet()) { it.agentPubkeyHex.lowercase() }
    val sanitized = AgentCommandComposer.sanitizeSets(commands)
}

/**
 * Only the mentioned agent's commands when the draft already starts with that agent's mention, so a pick never swaps
 * the agent the user addressed for another; every agent's commands otherwise.
 */
private fun addressedAgentCommands(
    catalog: ComposerCommandCatalog,
    text: String,
    mentionCandidates: List<MentionComposer.Candidate>?,
): List<AgentCommandSet> {
    val leadingNpub = leadingAgentMentionNpub(text)
    if (mentionCandidates == null || leadingNpub == null) return catalog.sanitized
    val mentionedMember = mentionCandidates.firstOrNull { it.npub == leadingNpub }
    val agentId = mentionedMember?.accountIdHex?.lowercase() ?: canonicalNpubHex(leadingNpub)
    return when {
        agentId == null || agentId !in catalog.knownAgentIds -> catalog.sanitized
        mentionedMember == null -> emptyList()
        else -> catalog.sanitized.filter { it.agentPubkeyHex.equals(agentId, ignoreCase = true) }
    }
}

internal fun hasScopedAgentCommands(
    commands: List<AgentCommandSet>,
    text: String,
    mentionCandidates: List<MentionComposer.Candidate>?,
): Boolean = addressedAgentCommands(ComposerCommandCatalog(commands), text, mentionCandidates).isNotEmpty()

/** Builds the list from the cached catalog. [mentionCandidates] is null in a direct chat. */
internal fun composerSanitizedAgentCommandList(
    catalog: ComposerCommandCatalog,
    field: TextFieldValue,
    openedOver: String?,
    dismissedOver: String? = null,
    mentionCandidates: List<MentionComposer.Candidate>? = null,
): ComposerAgentCommandList? {
    if (catalog.sanitized.isEmpty() || !field.selection.collapsed) return null
    val query = AgentCommandComposer.activeQuery(field.text, field.selection.start)
    val shown = addressedAgentCommands(catalog, field.text, mentionCandidates)
    val grouped = shown.size > 1
    val list =
        when {
            openedOver == field.text -> ComposerAgentCommandList(shown, query != null, grouped)
            dismissedOver == field.text -> null
            query != null ->
                ComposerAgentCommandList(AgentCommandComposer.filterSanitized(query, shown), true, grouped)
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
 * The Commands toolbar action. It keeps one identity per command state, so the toolbar bindings stay equal across
 * keystrokes, and reads the current draft when it runs, even if the Plus menu queued it before a new draft replaced
 * the old one. Opening leaves the keyboard as it is: [onBeforeOpen] closes competing input such as
 * the emoji pane and returns the composer to automatic sizing so the list is visible, then an empty draft gets `/` and
 * the list opens. Picking a command focuses the field for its arguments. Closing is never gated by [canOpen].
 */
@Composable
internal fun rememberComposerCommandsShortcut(
    state: ComposerAgentCommandState,
    textState: ComposerTextState,
    canOpen: () -> Boolean = { true },
    onBeforeOpen: () -> Unit = {},
    apply: (TextFieldValue) -> Unit,
): () -> Unit {
    val latestTextState by rememberUpdatedState(textState)
    val latestApply by rememberUpdatedState(apply)
    val latestCanOpen by rememberUpdatedState(canOpen)
    val latestBeforeOpen by rememberUpdatedState(onBeforeOpen)
    return remember(state) {
        {
            val current = latestTextState.valueState.value
            val opening = state.opensOnShortcut(current)
            if (!opening || latestCanOpen()) {
                if (opening) latestBeforeOpen()
                state.onShortcut(current) { latestApply(it) }
            }
        }
    }
}

/**
 * Retires transient slash-command state when a competing surface or transaction takes over, and handles Back while
 * the keyboard is closed so the command list never remains stranded above the composer.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ComposerAgentCommandLifecycle(
    state: ComposerAgentCommandState,
    textState: ComposerTextState,
    suppressed: Boolean,
    apply: (TextFieldValue) -> Unit,
) {
    LaunchedEffect(state, suppressed) {
        if (suppressed) state.close()
    }
    BackHandler(enabled = !suppressed && state.listOpen) {
        state.dismiss(textState.valueState.value, apply)
    }
}

/** Whether slash commands are suppressed by a competing composer mode, overlay, or Back dismissal. */
internal fun composerCommandsSuppressed(
    editing: Boolean,
    voicePhase: VoiceComposerPhase,
    emojiPickerOpen: Boolean,
    attachmentSheetOpen: Boolean,
    dismissInProgress: Boolean,
): Boolean = emojiPickerOpen || attachmentSheetOpen || composerCommandsBlocked(editing, voicePhase, dismissInProgress)

internal fun composerCommandsBlocked(
    editing: Boolean,
    voicePhase: VoiceComposerPhase,
    dismissInProgress: Boolean,
): Boolean = editing || voicePhase != VoiceComposerPhase.Idle || dismissInProgress

/** Dismisses the composer via [onComposerPreImeBack], or clears focus and hides the software keyboard directly. */
internal fun dismissComposerPreIme(
    onComposerPreImeBack: (() -> Unit)?,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
) {
    if (onComposerPreImeBack != null) {
        onComposerPreImeBack()
    } else {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
}

/** Routes pre-IME Back: closes an active popup first, otherwise dismisses an open command list, or the composer. */
internal fun handleComposerPreImeBack(
    closePopup: (() -> Unit)?,
    agentCommandState: ComposerAgentCommandState,
    draft: TextFieldValue,
    applyDraft: (TextFieldValue) -> Unit,
    dismissComposer: () -> Unit,
) {
    when {
        closePopup != null -> closePopup()
        agentCommandState.dismiss(draft, applyDraft) -> Unit
        else -> dismissComposer()
    }
}
