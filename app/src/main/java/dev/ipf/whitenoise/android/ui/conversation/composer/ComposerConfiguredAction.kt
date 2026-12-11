@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntRect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.ui.common.SlotIconButton
import dev.ipf.whitenoise.android.ui.common.SystemPasteIconButton
import dev.ipf.whitenoise.android.ui.common.TextEntryEmojiAction
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.common.rememberSystemPasteGuard
import dev.ipf.whitenoise.android.ui.navigation.dictationLauncherOrigin
import kotlin.math.roundToInt

private const val DISABLED_VOICE_OPACITY = 0.38f

/** Draws the non-interactive glyph used by the arrangement preview. */
@Composable
private fun ComposerShortcutPreviewGlyph(shortcut: ComposerShortcut) {
    if (shortcut == ComposerShortcut.VoiceNote) {
        MiniWaveformGlyph(MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Icon(painterResource(shortcut.iconRes), null, Modifier.size(ComposerShortcutIconSize))
    }
}

/** Reuses the existing action owners, including the trusted system Paste fallback and native attachment menu. */
@Composable
@Suppress("LongParameterList", "LongMethod")
internal fun ComposerConfiguredAction(
    shortcut: ComposerShortcut,
    modifier: Modifier,
    bindings: ComposerToolbarBindings,
    enabled: Boolean,
    preview: Boolean,
    pasteKey: Any?,
    onPaste: () -> Boolean,
    onMore: () -> Unit,
    onAnchor: (IntRect) -> Unit,
    attachmentMenu: (@Composable (() -> IntRect, ComposerMenuTextShortcuts) -> Unit)?,
    anchor: () -> IntRect,
    emojiPickerOpen: Boolean,
    onEmoji: () -> Unit,
    onDictation: (() -> Unit)?,
    sendingIdentity: (@Composable (Modifier) -> Unit)?,
    draftJumps: ComposerDraftJumps? = null,
    onDraftJump: (toEnd: Boolean) -> Unit = {},
) {
    if (preview) {
        ComposerShortcutPreviewGlyph(shortcut)
        return
    }
    val voiceLabel = stringResource(R.string.voice_message_record)
    when (shortcut) {
        ComposerShortcut.SendingIdentity, ComposerShortcut.Agent ->
            bindings.slotFor(shortcut, sendingIdentity, enabled)?.invoke(modifier)
        ComposerShortcut.More ->
            ComposerMoreShortcutAction(
                modifier = modifier,
                bindings = bindings,
                enabled = enabled,
                pasteKey = pasteKey,
                onPaste = onPaste,
                onMore = onMore,
                onAnchor = onAnchor,
                attachmentMenu = attachmentMenu,
                anchor = anchor,
                onEmoji = onEmoji,
                onDictation = onDictation,
            )
        ComposerShortcut.Emoji ->
            TextEntryEmojiAction(
                pickerOpen = emojiPickerOpen,
                enabled = enabled,
                onClick = { if (bindings.canEditDraft()) onEmoji() },
                togglesKeyboard = true,
                modifier = modifier,
                iconSize = ComposerShortcutIconSize,
                emojiIcon = painterResource(R.drawable.ic_emoji_smileys),
            )
        ComposerShortcut.Paste ->
            key(pasteKey, enabled) {
                SystemPasteIconButton(
                    onPaste = onPaste,
                    enabled = enabled,
                    modifier = modifier.testTag("composer.paste"),
                ) {
                    Icon(
                        painterResource(shortcut.iconRes),
                        stringResource(shortcut.labelRes),
                        Modifier.size(ComposerShortcutIconSize),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        // The real held-pointer node has one stable call site in ComposerBar, positioned over this slot.
        ComposerShortcut.VoiceNote -> {
            if (!bindings.voiceLauncherVisible) {
                SlotIconButton(onClick = {}, enabled = false, modifier = modifier) {
                    Box(Modifier.semantics { contentDescription = voiceLabel }) {
                        MiniWaveformGlyph(
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_VOICE_OPACITY),
                        )
                    }
                }
            }
        }
        ComposerShortcut.Translate -> ComposerTranslateAction(modifier, bindings, enabled)
        ComposerShortcut.Commands -> ComposerCommandsAction(modifier, bindings, enabled)
        ComposerShortcut.JumpTop, ComposerShortcut.JumpBottom ->
            draftJumps?.let { ComposerDraftEdgeAction(shortcut, it, enabled, modifier, onDraftJump) }
        else -> ComposerOptionalShortcutAction(shortcut, modifier, bindings, enabled, onDictation)
    }
}

/** Renders the Plus button and anchors the attachment/text-shortcut popup to its window bounds. */
@Composable
@Suppress("LongParameterList") // Carries the menu anchor and guarded text-shortcut callbacks for the Plus slot.
private fun ComposerMoreShortcutAction(
    modifier: Modifier,
    bindings: ComposerToolbarBindings,
    enabled: Boolean,
    pasteKey: Any?,
    onPaste: () -> Boolean,
    onMore: () -> Unit,
    onAnchor: (IntRect) -> Unit,
    attachmentMenu: (@Composable (() -> IntRect, ComposerMenuTextShortcuts) -> Unit)?,
    anchor: () -> IntRect,
    onEmoji: () -> Unit,
    onDictation: (() -> Unit)?,
) {
    Box(
        Modifier.onGloballyPositioned { coordinates ->
            val position = coordinates.positionInWindow()
            onAnchor(
                IntRect(
                    position.x.roundToInt(),
                    position.y.roundToInt(),
                    position.x.roundToInt() + coordinates.size.width,
                    position.y.roundToInt() + coordinates.size.height,
                ),
            )
        },
    ) {
        SlotIconButton(
            // Opening the menu commits nothing, its rows recheck their own guards.
            onClick = { if (bindings.canEditDraft()) onMore() },
            enabled = enabled,
            modifier = modifier,
        ) {
            Icon(
                painterResource(ComposerShortcut.More.iconRes),
                stringResource(ComposerShortcut.More.labelRes),
                Modifier.size(ComposerShortcutIconSize),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // The popup and any system Paste fallback belong to the editor that opened them.
        key(pasteKey) {
            val pasteAccepted = rememberSystemPasteGuard(enabled)
            attachmentMenu?.invoke(
                anchor,
                bindings.menuTextShortcuts(onEmoji, onPaste, onDictation, pasteAccepted),
            )
        }
    }
}

/** Toggles the agent slash-command list; tinted while open and gated on draft edits rather than media capture. */
@Composable
private fun ComposerCommandsAction(
    modifier: Modifier,
    bindings: ComposerToolbarBindings,
    enabled: Boolean,
) {
    val active = bindings.commandsActive()
    SlotIconButton(
        onClick = {
            if (enabled && bindings.canEditDraft()) {
                bindings.attachmentActions[ComposerShortcut.Commands]?.invoke()
            }
        },
        enabled = enabled,
        modifier = modifier.semantics { selected = active },
    ) {
        Icon(
            painterResource(ComposerShortcut.Commands.iconRes),
            stringResource(ComposerShortcut.Commands.labelRes),
            Modifier.size(ComposerShortcutIconSize),
            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Toggles translate mode; tinted while the translation line is open, disabled where it cannot apply. */
@Composable
private fun ComposerTranslateAction(
    modifier: Modifier,
    bindings: ComposerToolbarBindings,
    enabled: Boolean,
) {
    val toggle = bindings.translate
    SlotIconButton(
        onClick = { if (bindings.canActivate()) toggle?.onToggle?.invoke() },
        enabled = enabled && toggle != null,
        modifier = modifier.testTag("composer.translate").semantics { selected = toggle?.active == true },
    ) {
        Icon(
            painterResource(ComposerShortcut.Translate.iconRes),
            stringResource(ComposerShortcut.Translate.labelRes),
            Modifier.size(ComposerShortcutIconSize),
            tint =
                when {
                    toggle?.active == true -> MaterialTheme.colorScheme.primary
                    toggle == null -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_VOICE_OPACITY)
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
    }
}

/** Renders dictation and attachment shortcuts while rechecking activation at click time. */
@Composable
private fun ComposerOptionalShortcutAction(
    shortcut: ComposerShortcut,
    modifier: Modifier,
    bindings: ComposerToolbarBindings,
    enabled: Boolean,
    onDictation: (() -> Unit)?,
) {
    val shortcutEnabled = enabled && (shortcut != ComposerShortcut.Dictation || onDictation != null)
    val (originModifier, activate) =
        rememberMeasuredControlClick { origin ->
            if (shortcutEnabled && bindings.canInvokeShortcut(shortcut)) {
                if (shortcut == ComposerShortcut.Dictation) {
                    onDictation?.invoke()
                } else {
                    bindings.onRouteOrigin(shortcut, origin)
                    bindings.attachmentActions[shortcut]?.invoke()
                }
            }
        }
    SlotIconButton(
        onClick = activate,
        enabled = shortcutEnabled,
        modifier =
            modifier.then(originModifier).then(
                if (shortcut == ComposerShortcut.Dictation) {
                    Modifier.dictationLauncherOrigin()
                } else {
                    Modifier
                },
            ),
    ) {
        Icon(
            painterResource(shortcut.iconRes),
            stringResource(shortcut.labelRes),
            Modifier.size(ComposerShortcutIconSize),
            tint =
                if (shortcut == ComposerShortcut.Dictation && !shortcutEnabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_VOICE_OPACITY)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
    }
}

/**
 * Plus-menu text actions follow the toolbar's rule and guards: Emoji edits the draft, so it stays while a dictation
 * runs, Dictate stays while it can queue another recording, and Translate is left out until the transaction ends.
 * Commands runs the toolbar's own guarded action, so it is offered exactly where an agent lists commands.
 */
private fun ComposerToolbarBindings.menuTextShortcuts(
    onEmoji: () -> Unit,
    onPaste: () -> Boolean,
    onDictation: (() -> Unit)?,
    pasteAccepted: () -> Boolean,
) = ComposerMenuTextShortcuts(
    onCommands = attachmentActions[ComposerShortcut.Commands],
    onEmoji = { if (canEditDraft()) onEmoji() },
    onPaste = onPaste,
    onDictation =
        onDictation
            ?.takeIf { usableDuringTransaction(ComposerShortcut.Dictation) }
            ?.let { dictate -> { if (canActivate()) dictate() } },
    onTranslate =
        translate
            ?.takeIf { usableDuringTransaction(ComposerShortcut.Translate) }
            ?.let { toggle -> { if (canActivate()) toggle.onToggle() } },
    translateActive = translate?.active == true,
    pasteAccepted = pasteAccepted,
)

/**
 * The caller-drawn slot for the sending identity or the agent; each is absent while it has nothing to show. The agent
 * button is [enabled] like the toolbar's other actions and rechecks activation when tapped.
 */
private fun ComposerToolbarBindings.slotFor(
    shortcut: ComposerShortcut,
    sendingIdentity: (@Composable (Modifier) -> Unit)?,
    enabled: Boolean,
): (@Composable (Modifier) -> Unit)? =
    if (shortcut == ComposerShortcut.Agent) {
        agent?.let { slot -> { modifier -> slot(modifier, enabled, canEditDraft) } }
    } else {
        sendingIdentity
    }
