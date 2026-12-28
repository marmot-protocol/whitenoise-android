package dev.ipf.whitenoise.android.ui.common

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.isCanonicalNpub
import dev.ipf.whitenoise.android.core.isPublicKeyLabel

internal const val PUBLIC_KEY_REVEAL_START_ALPHA = 0.65f
internal const val PUBLIC_KEY_REVEAL_DURATION_MILLIS = 160

/**
 * True when [name] is [npub] itself or an abbreviation of exactly that key, such as `npub1abcdefg…wxyz`, rather than
 * a person's name. Only this key's own beginning and end qualify, so a human name that merely starts with `npub1`
 * keeps its place (#3565). The rule lives in core so the people pickers rank such labels as keys (#4480).
 */
internal fun abbreviatesPublicKey(
    name: String,
    npub: String,
): Boolean = isPublicKeyLabel(name, npub)

/** Reflow immediately, then fade in the grouped text without animating parent layout constraints. */
@Composable
internal fun Modifier.animatePublicKeyExpansion(expanded: Boolean): Modifier {
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val opacity = remember { Animatable(1f) }
    var previousExpanded by remember { mutableStateOf(expanded) }
    LaunchedEffect(expanded, animationsEnabled) {
        val justExpanded = expanded && !previousExpanded
        previousExpanded = expanded
        if (justExpanded && animationsEnabled) {
            opacity.snapTo(PUBLIC_KEY_REVEAL_START_ALPHA)
            opacity.animateTo(1f, tween(durationMillis = PUBLIC_KEY_REVEAL_DURATION_MILLIS))
        } else {
            opacity.snapTo(1f)
        }
    }
    return graphicsLayer {
        // Apply start alpha on the first post-expand draw before LaunchedEffect runs so
        // the grouped key never flickers 1.0 -> 0.65 -> 1.0.
        val revealPending = animationsEnabled && expanded && !previousExpanded
        alpha = if (revealPending && opacity.value == 1f) PUBLIC_KEY_REVEAL_START_ALPHA else opacity.value
    }
}

/**
 * A compact public-key [label] that copies the complete canonical [npub]. The label never grows into the full key:
 * it sits in list rows, chips, menus and dialogs that have no room for a grouped key, so a caller with full content
 * width reveals the whole key in its own layout through [onExpand]. The tap belongs to the label, so a surrounding
 * row keeps navigation, selection or account switching, and a long press is left to the row. The label adds no
 * semantics boundary: its short text stays in the row's spoken label, and the row gains a Copy public key action
 * whose label carries the full key. Without a canonical [npub], or while not [enabled], it is plain text. With
 * [keyboardFocusable] — for a row with no action of its own, or a disabled one — the label becomes its own focus stop
 * with the theme's focus highlight, Enter, D-pad centre or Space copies the key, and its widened touch margin still
 * copies, since no row action owns that margin.
 */
@Composable
internal fun PublicKeyCopyText(
    label: String,
    npub: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = 1,
    enabled: Boolean = true,
    keyboardFocusable: Boolean = false,
    onExpand: (() -> Unit)? = null,
) {
    val copy = rememberPublicKeyCopy(npub)
    val copyAndExpand: () -> Unit = {
        copy()
        onExpand?.invoke()
    }
    val copyLabel = stringResource(R.string.public_key_copy_action_with_value, npub)
    val focusInteractions = remember { MutableInteractionSource() }
    val lines = if (maxLines > 1 && !keyboardFocusable) remember { KeyLineBounds() } else null
    Text(
        label,
        modifier =
            if (enabled && isCanonicalNpub(npub)) {
                modifier
                    .pointerInput(npub, keyboardFocusable, lines) {
                        copyOnShortTap(copyAndExpand, keepTouchMargin = keyboardFocusable, lines = lines)
                    }.then(
                        if (keyboardFocusable) {
                            Modifier
                                .indication(focusInteractions, ripple())
                                .copyOnKeyActivation(copyAndExpand, focusInteractions)
                        } else {
                            Modifier
                        },
                    ).semantics {
                        customActions =
                            listOf(
                                CustomAccessibilityAction(copyLabel) {
                                    copyAndExpand()
                                    true
                                },
                            )
                    }
            } else {
                modifier
            },
        style = style,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = lines?.let { it::update },
    )
}

/** Match a tap to the actual wrapped line so empty space still belongs to the surrounding row. */
private class KeyLineBounds {
    private var layout: TextLayoutResult? = null

    /** Refresh the bounds when the text reflows, without triggering a recomposition. */
    fun update(result: TextLayoutResult) {
        layout = result
    }

    /** Respect the line's left and right edges in either layout direction. */
    fun contains(position: Offset): Boolean {
        val text = layout ?: return false
        val line = text.getLineForVerticalPosition(position.y)
        return position.x in text.getLineLeft(line)..text.getLineRight(line)
    }
}

/**
 * Makes the label a focus stop whose Enter, D-pad centre or Space release runs [copy]; focus is reported through
 * [interactions] so the caller's indication can highlight it.
 */
private fun Modifier.copyOnKeyActivation(
    copy: () -> Unit,
    interactions: MutableInteractionSource,
): Modifier =
    onKeyEvent { event ->
        val activates =
            event.key == Key.Enter ||
                event.key == Key.NumPadEnter ||
                event.key == Key.DirectionCenter ||
                event.key == Key.Spacebar
        if (activates && event.type == KeyEventType.KeyUp) copy()
        activates
    }.focusable(interactionSource = interactions)

/**
 * Runs [copy] for a tap released before the long-press timeout and consumes only that release, so the row's own tap
 * is skipped. A press held past the timeout is left unconsumed and reaches the row's long-press handler.
 *
 * Compose widens a target this small to the minimum touch size, and that margin reaches into the name above the key.
 * A press that lands only in the margin belongs to the surrounding row, so it is left alone and the row still opens.
 * With [keepTouchMargin], where no row action owns the margin, a press there copies like one on the key.
 */
private suspend fun PointerInputScope.copyOnShortTap(
    copy: () -> Unit,
    keepTouchMargin: Boolean,
    lines: KeyLineBounds?,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val onTheKey =
            down.position.x in 0f..size.width.toFloat() &&
                down.position.y in 0f..size.height.toFloat() &&
                lines?.contains(down.position) != false
        if (!onTheKey && !keepTouchMargin) return@awaitEachGesture
        val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() }
        if (up != null) {
            up.consume()
            copy()
        }
    }
}

/**
 * The Copy public key action of a label that shows [npub], for a row that sets actions of its own. TalkBack lists the
 * actions of the row it is on and not those of a label inside it, so such a row has to include this one.
 */
@Composable
internal fun publicKeyCopyAction(npub: String): CustomAccessibilityAction {
    val copy = rememberPublicKeyCopy(npub)
    return CustomAccessibilityAction(stringResource(R.string.public_key_copy_action_with_value, npub)) {
        copy()
        true
    }
}

/**
 * Copies the latest [npub] through the shared clipboard copier.
 */
@Composable
private fun rememberPublicKeyCopy(npub: String): () -> Unit {
    val copier = rememberClipboardCopier()
    val current by rememberUpdatedState(npub)
    return remember(copier) { { copier.copy(current) } }
}
