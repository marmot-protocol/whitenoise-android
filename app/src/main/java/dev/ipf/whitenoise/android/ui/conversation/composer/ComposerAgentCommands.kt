package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandComposer
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The composer's transient slash-command state: shortcut-opened, dismissed, and live list visibility. */
@Stable
internal class ComposerAgentCommandState {
    /** Exact draft text the Commands shortcut opened the list over; cleared on any subsequent text edit. */
    var openedOver by mutableStateOf<String?>(null)

    /** Exact draft text whose typed `/prefix` list the user explicitly dismissed; cleared on any edit. */
    var dismissedOver by mutableStateOf<String?>(null)

    /** Whether the slash-command list is currently rendered; read only by the Commands toolbar button. */
    var listOpen by mutableStateOf(false)

    /** Clears transient open/dismissed anchors once the draft text diverges so backspacing never resurrects them. */
    fun syncDraft(text: String) {
        if (openedOver != null && openedOver != text) openedOver = null
        if (dismissedOver != null && dismissedOver != text) dismissedOver = null
    }

    /** Retires any open or dismissed command list state (e.g. entering edit mode, voice capture, or overlay swap). */
    fun close() {
        openedOver = null
        dismissedOver = null
        listOpen = false
    }

    /** Dismisses an open slash-command list without altering the draft text; returns true if it consumed the action. */
    fun dismiss(field: TextFieldValue): Boolean {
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
     * - List currently visible over bare `/`: removes `/` and closes the list.
     * - List currently visible over any other text (including `/prefix` or `@npub1... /`): dismisses it cleanly and
     *   suppresses the underlying typed query for this exact text so the list never snaps back open.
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
                apply(TextFieldValue("/", TextRange(1)))
            }
            !opening && field.text == "/" && field.selection.collapsed -> {
                close()
                apply(TextFieldValue("", TextRange(0)))
            }
            !opening -> dismiss(field)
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
): ComposerAgentCommandList? {
    val sanitized = AgentCommandComposer.sanitizeSets(commands)
    return composerSanitizedAgentCommandList(sanitized, field, openedOver, dismissedOver)
}

/** Builds the composer command list from already-sanitized [commands] without re-sanitizing on every keystroke. */
internal fun composerSanitizedAgentCommandList(
    commands: List<AgentCommandSet>,
    field: TextFieldValue,
    openedOver: String?,
    dismissedOver: String? = null,
): ComposerAgentCommandList? {
    if (commands.isEmpty() || !field.selection.collapsed) return null
    val query = AgentCommandComposer.activeQuery(field.text, field.selection.start)
    val grouped = commands.size > 1
    val list =
        when {
            openedOver == field.text -> ComposerAgentCommandList(commands, query != null, grouped)
            dismissedOver == field.text -> null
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
 * and reads the draft when tapped. Opening clears competing overlays, returns to automatic composer sizing so the
 * list is visible, focuses the field, and brings up the keyboard. When the software keyboard is closed with motion
 * enabled, it raises the keyboard first and opens the command palette on the exact frame the keyboard starts rising so
 * all three animate as one unified motion.
 */
@Composable
@Suppress("LongParameterList", "LongMethod")
internal fun rememberComposerCommandsShortcut(
    state: ComposerAgentCommandState,
    textState: ComposerTextState,
    focus: FocusRequester,
    emojiPickerOpen: () -> Boolean = { false },
    imePaneHeights: () -> Pair<Dp, Dp> = { 0.dp to 0.dp },
    onDismissAttachments: () -> Unit = {},
    onRestoreKeyboardFromEmojiPane: () -> Unit = {},
    onImePendingChange: (Boolean) -> Unit = {},
    keyboardController: SoftwareKeyboardController? = null,
    onBeforeOpen: () -> Unit = {},
    apply: (TextFieldValue) -> Unit,
): () -> Unit {
    val motionEnabled = rememberSystemAnimationsEnabled()
    val hardwareKeyboard = LocalConfiguration.current.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    val latestMotion by rememberUpdatedState(motionEnabled)
    val latestHardwareKeyboard by rememberUpdatedState(hardwareKeyboard)
    val latestApply by rememberUpdatedState(apply)
    val latestEmojiOpen by rememberUpdatedState(emojiPickerOpen)
    val latestImeHeights by rememberUpdatedState(imePaneHeights)
    val latestDismissAttachments by rememberUpdatedState(onDismissAttachments)
    val latestRestoreKeyboard by rememberUpdatedState(onRestoreKeyboardFromEmojiPane)
    val latestImePending by rememberUpdatedState(onImePendingChange)
    val latestKeyboard by rememberUpdatedState(keyboardController)
    val latestBeforeOpen by rememberUpdatedState(onBeforeOpen)
    var pendingOpen by remember(state, textState) { mutableStateOf(false) }
    val pendingDraft = remember(state, textState) { arrayOf<TextFieldValue?>(null) }
    LaunchedEffect(pendingOpen) {
        if (!pendingOpen) return@LaunchedEffect
        val cancelledByEmoji =
            withTimeoutOrNull(COMPOSER_COMMANDS_IME_PENDING_TIMEOUT_MILLIS) {
                snapshotFlow {
                    val (target, live) = latestImeHeights()
                    latestEmojiOpen() || target > 0.dp || live > 0.dp
                }.first { it }
                latestEmojiOpen()
            } == true
        pendingOpen = false
        latestImePending(false)
        val expected = pendingDraft[0]
        pendingDraft[0] = null
        if (!cancelledByEmoji && expected != null && textState.valueState.value == expected) {
            if (state.onShortcut(expected) { latestApply(it) }) latestBeforeOpen()
        }
    }
    return remember(state, textState, focus) {
        {
            if (pendingOpen) {
                pendingOpen = false
                pendingDraft[0] = null
                latestImePending(false)
            } else {
                val current = textState.valueState.value
                val opening = state.opensOnShortcut(current)
                val (targetIme, liveIme) = latestImeHeights()
                val deferUntilIme =
                    shouldDeferCommandsOpenUntilImeRise(
                        motionEnabled = latestMotion,
                        emojiPickerOpen = latestEmojiOpen(),
                        liveImePaneHeight = liveIme,
                        targetImePaneHeight = targetIme,
                        keyboardControllerAvailable = latestKeyboard != null,
                        hardwareKeyboardActive = latestHardwareKeyboard,
                        opening = opening,
                    )
                if (deferUntilIme) {
                    pendingDraft[0] = current
                    pendingOpen = true
                    openComposerCommandsInput(
                        emojiPickerOpen = false,
                        targetImePaneHeight = 0.dp,
                        onDismissAttachments = latestDismissAttachments,
                        onRestoreKeyboardFromEmojiPane = latestRestoreKeyboard,
                        onMarkImePending = { latestImePending(true) },
                        focus = focus,
                        keyboardController = latestKeyboard,
                    )
                } else if (state.onShortcut(current) { latestApply(it) }) {
                    latestBeforeOpen()
                    openComposerCommandsInput(
                        emojiPickerOpen = latestEmojiOpen(),
                        targetImePaneHeight = targetIme,
                        onDismissAttachments = latestDismissAttachments,
                        onRestoreKeyboardFromEmojiPane = latestRestoreKeyboard,
                        onMarkImePending = { latestImePending(true) },
                        focus = focus,
                        keyboardController = latestKeyboard,
                    )
                } else {
                    latestImePending(false)
                }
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
) {
    LaunchedEffect(state, suppressed) {
        if (suppressed) state.close()
    }
    BackHandler(enabled = !suppressed && state.listOpen) {
        state.dismiss(textState.valueState.value)
    }
}
