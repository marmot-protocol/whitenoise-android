package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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

/** The composer's transient slash-command state: the draft text the Commands shortcut opened the list over. */
@Stable
internal class ComposerAgentCommandState {
    /** Any edit makes the draft differ from this text, which closes a list the shortcut opened. */
    var openedOver by mutableStateOf<String?>(null)

    /**
     * The Commands shortcut: an empty draft gets a `/`, which opens the list as typing it does. Over existing text it
     * opens the list without changing the text, or closes the list it opened. Returns true when the list opened.
     */
    fun onShortcut(
        field: TextFieldValue,
        apply: (TextFieldValue) -> Unit,
    ): Boolean {
        if (field.text.isEmpty()) {
            openedOver = null
            apply(TextFieldValue("/", TextRange(1)))
            return true
        }
        val next = field.text.takeIf { it != openedOver }
        openedOver = next
        return next != null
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
    if (commands.isEmpty() || !field.selection.collapsed) return null
    val query = AgentCommandComposer.activeQuery(field.text, field.selection.start)
    val grouped = commands.size > 1
    val list =
        when {
            openedOver == field.text -> ComposerAgentCommandList(commands, query != null, grouped)
            query != null -> ComposerAgentCommandList(AgentCommandComposer.filter(query, commands), true, grouped)
            else -> null
        }
    return list?.takeIf { it.matches.isNotEmpty() }
}

/** The Commands shortcut appears only where an agent's session lists commands, and is never offered while editing. */
internal fun composerAgentCommandShortcuts(
    commands: List<AgentCommandSet>,
    editing: Boolean,
): Set<ComposerShortcut> = if (commands.isNotEmpty() && !editing) setOf(ComposerShortcut.Commands) else emptySet()

/** Hands off open composer overlays and raises the keyboard when `/` opens the command list. */
@Suppress("LongParameterList")
internal fun openComposerCommandsInput(
    emojiPickerOpen: Boolean,
    targetImePaneHeight: Dp,
    onDismissAttachments: () -> Unit,
    onRestoreKeyboardFromEmojiPane: () -> Unit,
    onMarkImePending: () -> Unit,
    focus: FocusRequester,
    keyboardController: SoftwareKeyboardController?,
) {
    onDismissAttachments()
    if (emojiPickerOpen) {
        onRestoreKeyboardFromEmojiPane()
    } else {
        if (targetImePaneHeight <= 0.dp) onMarkImePending()
        runCatching { focus.requestFocus() }
        keyboardController?.show()
    }
}

private const val COMMANDS_NANOS_PER_MILLI = 1_000_000L

/** True when `/` should hold draft insertion and palette reveal until the rising software keyboard starts moving. */
@Suppress("LongParameterList")
internal fun shouldDeferCommandsOpenUntilImeRise(
    motionEnabled: Boolean,
    emojiPickerOpen: Boolean,
    liveImePaneHeight: Dp,
    targetImePaneHeight: Dp,
    keyboardControllerAvailable: Boolean,
    hardwareKeyboardActive: Boolean,
    opening: Boolean,
): Boolean {
    val canDefer = opening && motionEnabled
    val keyboardClosed = liveImePaneHeight <= 0.dp && targetImePaneHeight <= 0.dp
    val softwareImeExpected = keyboardControllerAvailable && !hardwareKeyboardActive && !emojiPickerOpen
    return canDefer && keyboardClosed && softwareImeExpected
}

/**
 * The Commands toolbar action. It keeps one identity per draft, so the toolbar bindings stay equal across keystrokes,
 * and reads the draft when tapped. When the software keyboard is closed with motion enabled, it raises the keyboard
 * first and inserts `/` + opens the command palette on the exact frame the keyboard starts rising so all three animate
 * as one unified motion.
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
    var pendingOpen by remember(state, textState) { mutableStateOf(false) }
    val pendingDraft = remember(state, textState) { arrayOf<TextFieldValue?>(null) }
    val imeRising by remember { derivedStateOf { latestImeHeights().second > 0.dp } }
    val emojiOpenNow by remember { derivedStateOf { latestEmojiOpen() } }
    LaunchedEffect(pendingOpen, imeRising, emojiOpenNow) {
        if (!pendingOpen) return@LaunchedEffect
        if (emojiOpenNow) {
            pendingOpen = false
            pendingDraft[0] = null
            latestImePending(false)
            return@LaunchedEffect
        }
        if (!imeRising) {
            val startNanos = withFrameNanos { it }
            val timeoutNanos = COMPOSER_COMMANDS_IME_PENDING_TIMEOUT_MILLIS * COMMANDS_NANOS_PER_MILLI
            var elapsedNanos = 0L
            while (elapsedNanos < timeoutNanos) {
                elapsedNanos = withFrameNanos { it } - startNanos
            }
        }
        pendingOpen = false
        latestImePending(false)
        val expected = pendingDraft[0]
        pendingDraft[0] = null
        val current = textState.valueState.value
        if (current == expected) {
            state.onShortcut(current) { latestApply(it) }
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
                val opening = current.text.isEmpty() || current.text != state.openedOver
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
