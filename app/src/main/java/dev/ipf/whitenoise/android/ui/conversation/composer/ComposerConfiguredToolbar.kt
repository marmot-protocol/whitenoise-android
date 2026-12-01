@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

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
import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.composerDraftJumpShortcuts
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlin.math.ceil
import kotlin.math.floor

private const val COMPOSER_SHORTCUT_TARGET_DP = 48f
private const val COMPOSER_TOOLBAR_GUTTER_DP = 8f
internal val ComposerShortcutTarget = COMPOSER_SHORTCUT_TARGET_DP.dp
internal val ComposerShortcutPitch = ComposerShortcutTarget
internal val ComposerShortcutIconSize = 24.dp
internal val ComposerToolbarGutter = COMPOSER_TOOLBAR_GUTTER_DP.dp
internal val ComposerToolbarMaximumHeight = 144.dp
internal val ComposerMinimumTextWidth = 96.dp

/** Fixed target footprints make the compact decision independent of the layout it selects. */
internal fun composerToolbarRequiresSeparateRow(
    width: Float,
    actionCount: Int,
    protectedWidth: Float,
    minimumTextWidth: Float,
    layout: ComposerToolbarLayout,
): Boolean =
    layout == ComposerToolbarLayout.AlwaysExpanded ||
        width <
        actionCount * COMPOSER_SHORTCUT_TARGET_DP + protectedWidth + minimumTextWidth + COMPOSER_TOOLBAR_GUTTER_DP

/** Short windows spend spare width on reachable actions without consuming the editor's minimum. */
internal fun composerToolbarCompactWidth(
    width: Float,
    actionCount: Int,
    protectedWidth: Float,
    minimumTextWidth: Float,
): Float {
    val room = width - protectedWidth - minimumTextWidth - COMPOSER_TOOLBAR_GUTTER_DP
    val visibleTargets =
        floor(room / COMPOSER_SHORTCUT_TARGET_DP)
            .coerceAtMost(actionCount.toFloat())
            .toInt()
            .coerceAtLeast(1)
    return minOf(actionCount.coerceAtLeast(0), visibleTargets) * COMPOSER_SHORTCUT_TARGET_DP
}

/**
 * Whether [actionCount] actions all keep a visible full-pitch target in a compact row's [room] for actions.
 * Draft jumps are admitted to a compact row only then, so they never take a core tool's slot.
 */
internal fun composerCompactRowFits(
    room: Float,
    actionCount: Int,
): Boolean = room >= actionCount * COMPOSER_SHORTCUT_TARGET_DP + COMPOSER_TOOLBAR_GUTTER_DP

/**
 * Splits the expanded toolbar row between the start and end groups. The end group sits beside Send, so it
 * receives whole target columns sized to its actions and never more; the start group absorbs the spare width.
 * Returns the end group's width; the start group's width is `room - result` when it has actions.
 */
internal fun composerExpandedTrailingWidth(
    room: Float,
    leadingCount: Int,
    trailingCount: Int,
): Float {
    if (trailingCount <= 0) return 0f
    val share =
        if (leadingCount <= 0) {
            room
        } else {
            val leadingShare =
                (room * leadingCount / (leadingCount + trailingCount))
                    .coerceIn(
                        COMPOSER_SHORTCUT_TARGET_DP,
                        (room - COMPOSER_SHORTCUT_TARGET_DP).coerceAtLeast(COMPOSER_SHORTCUT_TARGET_DP),
                    )
            room - leadingShare
        }
    val columns = floor(share / COMPOSER_SHORTCUT_TARGET_DP).toInt().coerceIn(1, trailingCount)
    return columns * COMPOSER_SHORTCUT_TARGET_DP
}

/** Counts complete target rows, retaining one row for an empty or extremely narrow toolbar. */
internal fun composerToolbarRowCount(
    actionCount: Int,
    width: Float,
): Int =
    ceil(
        actionCount.toFloat() / floor(width / COMPOSER_SHORTCUT_TARGET_DP).toInt().coerceAtLeast(1),
    ).toInt().coerceAtLeast(1)

/** Height of [rows] wrapped target rows with no overlap between their touch areas. */
internal fun composerToolbarStackHeight(rows: Int): Dp {
    val extraRows = (rows - 1).coerceAtLeast(0)
    return ComposerShortcutTarget + ComposerShortcutPitch * extraRows
}

/** Complete wrapped rows that fit within [limit], so a scrolled toolbar still ends on a whole row. */
internal fun composerToolbarFittingRows(limit: Dp): Int {
    val extraRows = ((limit - ComposerShortcutTarget) / ComposerShortcutPitch).coerceAtLeast(0f)
    return 1 + floor(extraRows).toInt()
}

/**
 * Live adapters are ephemeral. Only [settings] is a persisted preference. While [transactionActive], only
 * [draftEditsOpen] draft controls stay usable, rechecked through [canEditDraft] rather than [canActivate]; Plus
 * counts only when [menuOffersDraftEdits], so it never opens an empty menu.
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
    val onVoiceBounds: (Rect?) -> Unit = {},
    val onRouteOrigin: (ComposerShortcut, Rect?) -> Unit = { _, _ -> },
    val slotModifier: @Composable (ComposerShortcut) -> Modifier = { Modifier },
    val translate: ComposerTranslateToggle? = null,
    /** The chat's agent selector, drawn in the [ComposerShortcut.Agent] slot. */
    val agent: ComposerAgentSlot? = null,
)

/**
 * Draws the chat's agent button in its toolbar slot. The slot passes its [Modifier], whether the button is enabled now,
 * and the toolbar's activation check, rechecked at tap time.
 */
internal typealias ComposerAgentSlot =
    @Composable (modifier: Modifier, enabled: Boolean, canActivate: () -> Boolean) -> Unit

/**
 * Controls that only edit or move through the current draft, or open the Plus menu that offers such edits. A dictation
 * writes its transcript into the same draft, so they stay usable while it runs.
 */
internal val composerDraftEditShortcuts =
    setOf(ComposerShortcut.Emoji, ComposerShortcut.Paste, ComposerShortcut.More) + composerDraftJumpShortcuts

/**
 * The one rule for which toolbar controls work during a transaction, on either side and in the Plus menu: clipboard
 * Paste always, draft edits and Dictate while only a dictation owns the draft ([draftEditsOpen]), and nothing else.
 * The composer offers Dictate during a dictation only when it can queue another recording behind it.
 */
internal fun ComposerToolbarBindings.usableDuringTransaction(shortcut: ComposerShortcut): Boolean =
    !transactionActive ||
        shortcut == ComposerShortcut.Paste ||
        (
            draftEditsOpen &&
                (shortcut in composerDraftEditShortcuts || shortcut == ComposerShortcut.Dictation) &&
                (shortcut != ComposerShortcut.More || menuOffersDraftEdits)
        )

/** Translate mode's toolbar adapter; [active] tints the pinned button while the preview line is shown. */
internal data class ComposerTranslateToggle(
    val active: Boolean,
    val onToggle: () -> Unit,
)

/**
 * A single root contains every configured slot that is currently [shown]. Hidden slots leave no gap: the rest stay in
 * their saved order, packed against the group's edge. Adjacent actions have separate 48 dp touch areas. With
 * [motion], slots that join after the composer's first frame grow in and their neighbours glide aside.
 */
@Composable
@Suppress("LongParameterList") // The renderer keeps transient callbacks separate from its geometry inputs.
internal fun ComposerConfiguredToolbar(
    bindings: ComposerToolbarBindings,
    width: Dp,
    heightLimit: Dp,
    modifier: Modifier = Modifier,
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
    val motionEnabled = motion != null && rememberSystemAnimationsEnabled()
    // A dictation leaves draft edits usable, so a scrolled toolbar can still bring them into view.
    val scrollAllowed = bindings.scrollEnabled && (!bindings.transactionActive || bindings.draftEditsOpen)
    val viewport = modifier.width(width.coerceAtLeast(ComposerShortcutPitch)).testTag("composer.shortcuts")
    val columns = floor(width.value / COMPOSER_SHORTCUT_TARGET_DP).toInt().coerceAtLeast(1)
    val heightCap = heightLimit.coerceAtLeast(ComposerShortcutTarget)
    // The viewport keeps every reserved row, so a slot wrapping in or out never moves the group; the scrolled content
    // spans only the shown rows, so a hidden slot never leaves the viewport scrolled to an empty row.
    val reservedHeight = ComposerShortcutTarget * ((bindings.shortcuts.size + columns - 1) / columns)
    ComposerToolbarSlotLayout(
        columns = columns,
        endAligned = endAligned,
        motion = motionEnabled,
        modifier =
            if (singleRowOverflow) {
                viewport.horizontalScroll(scroll, enabled = scrollAllowed)
            } else {
                viewport
                    .heightIn(min = minOf(reservedHeight, heightCap), max = heightCap)
                    .fadingVerticalScroll(scroll, enabled = scrollAllowed)
            },
    ) {
        bindings.shortcuts.forEach { shortcut ->
            if (shown(shortcut)) {
                key(shortcut) {
                    Box(
                        modifier =
                            Modifier
                                .layoutId(shortcut)
                                .composerSlotEntrance(animate = motionEnabled && motion?.armed == true)
                                .width(ComposerShortcutPitch)
                                .height(ComposerShortcutTarget)
                                .testTag("composer.shortcut.${shortcut.id}")
                                .then(bindings.slotModifier(shortcut))
                                .then(composerVoiceBoundsModifier(shortcut, bindings.onVoiceBounds)),
                        contentAlignment = Alignment.Center,
                    ) {
                        val actionModifier =
                            Modifier
                                .width(ComposerShortcutPitch)
                                .height(ComposerShortcutTarget)
                                .then(
                                    if (shortcut == focusTarget &&
                                        defaultFocus != null
                                    ) {
                                        Modifier.focusRequester(defaultFocus)
                                    } else {
                                        Modifier
                                    },
                                ).explainComposerShortcut(shortcut, bindings)
                        content(shortcut, actionModifier)
                    }
                }
            }
        }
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
