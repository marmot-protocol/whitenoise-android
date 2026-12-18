@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.composerDraftJumpShortcuts
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled

/**
 * Live adapters are ephemeral. Only [settings] is a persisted preference. While [transactionActive], only
 * [draftEditsOpen] dictation-safe controls stay usable, rechecked through [canEditDraft] or [canComposeAction] rather
 * than [canActivate]; Plus counts only when [menuOffersDraftEdits], so it never opens an empty menu.
 */
internal data class ComposerToolbarBindings(
    val settings: ComposerToolbarSettings,
    val shortcuts: List<ComposerShortcut>,
    val attachmentActions: Map<ComposerShortcut, () -> Unit>,
    val enabled: Boolean = true,
    val scrollEnabled: Boolean = enabled,
    val transactionActive: Boolean = false,
    val draftEditsOpen: Boolean = false,
    val menuOffersDraftEdits: Boolean = true,
    val voiceLauncherVisible: Boolean = true,
    val onCustomize: (() -> Unit)? = null,
    val canActivate: () -> Boolean = { true },
    val canEditDraft: () -> Boolean = canActivate,
    val canComposeAction: () -> Boolean = canActivate,
    val onVoiceBounds: (Rect?) -> Unit = {},
    val onRouteOrigin: (ComposerShortcut, Rect?) -> Unit = { _, _ -> },
    val slotModifier: @Composable (ComposerShortcut) -> Modifier = { Modifier },
    val translate: ComposerTranslateToggle? = null,
    /** The chat's agent selector, drawn in the [ComposerShortcut.Agent] slot. */
    val agent: ComposerAgentSlot? = null,
    /** Read only by the Commands button so toggling the slash-command list never restarts the toolbar. */
    val commandsActive: () -> Boolean = { false },
    /** The editor owns the lifted glyph. Only its neighbours glide into the projected order. */
    val liftedShortcut: ComposerShortcut? = null,
)

/**
 * Draws the chat's agent button in its toolbar slot. The slot passes its [Modifier], whether the button is enabled now,
 * and the toolbar's activation check, rechecked at tap time.
 */
internal typealias ComposerAgentSlot =
    @Composable (modifier: Modifier, enabled: Boolean, canActivate: () -> Boolean) -> Unit

/**
 * Controls that edit, target, inspect, or move through the current draft, or open the Plus menu that offers such
 * actions. A dictation writes its transcript into the same draft, so they stay usable while it runs.
 */
internal val composerDraftEditShortcuts =
    setOf(
        ComposerShortcut.SendingIdentity,
        ComposerShortcut.Agent,
        ComposerShortcut.Emoji,
        ComposerShortcut.Paste,
        ComposerShortcut.More,
        ComposerShortcut.Commands,
    ) + composerDraftJumpShortcuts

/** Non-microphone attachment and picker shortcuts that can run alongside an active dictation. */
internal val composerDictationAttachmentShortcuts =
    setOf(
        ComposerShortcut.Gallery,
        ComposerShortcut.Files,
        ComposerShortcut.Location,
        ComposerShortcut.Person,
        ComposerShortcut.Contact,
        ComposerShortcut.Poll,
        ComposerShortcut.Sticker,
        ComposerShortcut.Gif,
    )

/** Shortcuts that stay usable while dictation owns the draft; VoiceNote, Camera and Translate stay locked out. */
internal val composerDictationUsableShortcuts =
    composerDraftEditShortcuts + composerDictationAttachmentShortcuts

/**
 * The one rule for which toolbar controls work during a transaction, on either side and in the Plus menu: clipboard
 * Paste always, non-microphone controls and queueable Dictate while only a dictation owns the draft
 * ([draftEditsOpen]), and nothing else. The composer offers Dictate during a dictation only when it can queue another
 * recording behind it.
 */
internal fun ComposerToolbarBindings.usableDuringTransaction(shortcut: ComposerShortcut): Boolean =
    when {
        !transactionActive || shortcut == ComposerShortcut.Paste -> true
        !draftEditsOpen -> false
        shortcut == ComposerShortcut.More -> menuOffersDraftEdits
        else -> shortcut in composerDictationUsableShortcuts || shortcut == ComposerShortcut.Dictation
    }

/** Rechecks the right live guard for [shortcut]: draft edits, non-mic pickers, or full activation. */
internal fun ComposerToolbarBindings.canInvokeShortcut(shortcut: ComposerShortcut): Boolean =
    when (shortcut) {
        in composerDraftEditShortcuts -> canEditDraft()
        in composerDictationAttachmentShortcuts -> canComposeAction()
        else -> canActivate()
    }

/** Translate mode's toolbar adapter; [active] tints the pinned button while the preview line is shown. */
internal data class ComposerTranslateToggle(
    val active: Boolean,
    val onToggle: () -> Unit,
)

/**
 * A single root contains every configured slot that is currently [shown]. Hidden slots leave no gap: the rest stay in
 * their saved order, packed against the group's edge and bottom row. Slots adapt horizontally to [slotPitch] while
 * keeping full 48 dp vertical touch separation. With [motion], slots grow in and glide smoothly when actions change
 * or spacing adapts.
 */
@Composable
@Suppress("LongParameterList") // The renderer keeps transient callbacks separate from its geometry inputs.
internal fun ComposerConfiguredToolbar(
    bindings: ComposerToolbarBindings,
    width: Dp,
    heightLimit: Dp,
    modifier: Modifier = Modifier,
    slotPitch: Dp = ComposerShortcutPitch,
    columns: Int = composerToolbarColumns(width.value, slotPitch.value),
    singleRowOverflow: Boolean = false,
    endAligned: Boolean = false,
    defaultFocus: FocusRequester? = null,
    shown: (ComposerShortcut) -> Boolean = { true },
    motion: ComposerAccessoryEntranceGate? = null,
    content: @Composable (ComposerShortcut, Modifier) -> Unit,
) {
    val scroll = rememberScrollState()
    val focusTarget = bindings.shortcuts.firstOrNull { it.takesDefaultFocus }
    val latestVoiceBounds by rememberUpdatedState(bindings.onVoiceBounds)
    DisposableEffect(Unit) { onDispose { latestVoiceBounds(null) } }
    val motionEnabled = (motion != null || bindings.liftedShortcut != null) && rememberSystemAnimationsEnabled()
    // A dictation leaves draft edits usable, so a scrolled toolbar can still bring them into view.
    val scrollAllowed = bindings.scrollEnabled && (!bindings.transactionActive || bindings.draftEditsOpen)
    val slotWidth = slotPitch.coerceIn(ComposerShortcutIconSize, ComposerShortcutTarget)
    val safeColumns = columns.coerceAtLeast(1)
    val boundedWidth = if (width > 0.dp) width else slotWidth
    val horizontalClipped = !singleRowOverflow && boundedWidth < slotWidth * safeColumns
    val horizontalScrollState = if (horizontalClipped) rememberScrollState() else null
    val reservedHeight = ComposerShortcutTarget * ((bindings.shortcuts.size + safeColumns - 1) / safeColumns)
    ComposerToolbarSlotLayout(
        columns = safeColumns,
        endAligned = endAligned,
        motion = motionEnabled,
        modifier =
            modifier.composerToolbarViewport(
                width = boundedWidth,
                reservedHeight = reservedHeight,
                heightLimit = heightLimit.coerceAtLeast(ComposerShortcutTarget),
                singleRowOverflow = singleRowOverflow,
                scroll = scroll,
                horizontalClippedScroll = horizontalScrollState,
                scrollAllowed = scrollAllowed,
            ),
    ) {
        // Key the entire visibility branch so a moved shortcut retains its original entrance state.
        for (shortcut in bindings.shortcuts) {
            key(shortcut) {
                if (shown(shortcut)) {
                    val slotFocus = if (shortcut == focusTarget) defaultFocus else null
                    Box(
                        modifier =
                            Modifier
                                .layoutId(if (shortcut == bindings.liftedShortcut) ComposerLiftedSlot else shortcut)
                                .composerSlotEntrance(animate = motionEnabled && motion?.armed == true)
                                .width(slotWidth)
                                .height(ComposerShortcutTarget)
                                .testTag("composer.shortcut.${shortcut.id}")
                                .then(bindings.slotModifier(shortcut))
                                .then(composerVoiceBoundsModifier(shortcut, bindings.onVoiceBounds)),
                        contentAlignment = Alignment.Center,
                    ) {
                        val actionModifier =
                            Modifier
                                .width(slotWidth)
                                .height(ComposerShortcutTarget)
                                .then(if (slotFocus != null) Modifier.focusRequester(slotFocus) else Modifier)
                                .explainComposerShortcut(shortcut, bindings)
                        content(shortcut, actionModifier)
                    }
                }
            }
        }
    }
}

@Composable
@Suppress("LongParameterList") // Viewport scrolling geometry for ComposerConfiguredToolbar.
private fun Modifier.composerToolbarViewport(
    width: Dp,
    reservedHeight: Dp,
    heightLimit: Dp,
    singleRowOverflow: Boolean,
    scroll: ScrollState,
    horizontalClippedScroll: ScrollState?,
    scrollAllowed: Boolean,
): Modifier {
    val viewport = width(width).testTag("composer.shortcuts")
    return if (singleRowOverflow) {
        viewport.horizontalScroll(scroll, enabled = scrollAllowed)
    } else {
        viewport
            .heightIn(min = minOf(reservedHeight, heightLimit), max = heightLimit)
            .then(
                if (horizontalClippedScroll != null) {
                    Modifier.horizontalScroll(horizontalClippedScroll, enabled = scrollAllowed)
                } else {
                    Modifier
                },
            ).fadingVerticalScroll(scroll, enabled = scrollAllowed, reverseScrolling = true)
    }
}

/** Reports only an unclipped voice target so the recording owner never binds to a partial slot. */
private fun composerVoiceBoundsModifier(
    shortcut: ComposerShortcut,
    report: (Rect?) -> Unit,
): Modifier =
    if (shortcut == ComposerShortcut.VoiceNote) {
        Modifier.onGloballyPositioned { coordinates ->
            val bounds = coordinates.boundsInWindow()
            report(
                bounds.takeIf { it.width >= coordinates.size.width - 1f && it.height >= coordinates.size.height - 1f },
            )
        }
    } else {
        Modifier
    }

/** Holding a slot explains it; voice note and dictation keep their hold gestures, TalkBack still explains them. */
@Composable
private fun Modifier.explainComposerShortcut(
    shortcut: ComposerShortcut,
    bindings: ComposerToolbarBindings,
): Modifier {
    val customizable = bindings.enabled && !bindings.transactionActive
    return explainOnLongPress(
        explanation = shortcut.explanation(),
        enabled = customizable,
        holdToExplain = shortcut != ComposerShortcut.VoiceNote && shortcut != ComposerShortcut.Dictation,
        additionalActions =
            if (customizable) composerCustomizeAccessibilityActions(bindings.onCustomize) else emptyList(),
    )
}
