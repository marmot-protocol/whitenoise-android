package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.LocalConversationHeldImeBottom

/**
 * Whether the composer bottom cluster (reply preview, edit banner, mention
 * picker, input row, and inline emoji pane) should apply
 * [imePadding]. Suppressed while the emoji pane owns the bottom region so the
 * keyboard/emoji swap does not double-count insets (#808, #895, #1109). The
 * search keyboard rises over the pane's lower part, which grows by the search
 * row to keep the field above it (#1222, #3613).
 */
internal fun composerBottomClusterAppliesImePadding(showEmojiPane: Boolean): Boolean = !showEmojiPane

internal fun composerBottomClusterModifier(
    showEmojiPane: Boolean,
    base: Modifier = Modifier,
): Modifier {
    val withNav = base.navigationBarsPadding()
    return if (composerBottomClusterAppliesImePadding(showEmojiPane)) {
        withNav.imePadding()
    } else {
        withNav
    }
}

/** Resolves the remaining inset budget and invalidates the composer only when the budget changes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberComposerBottomInset(
    showEmojiPane: Boolean,
    usesScaffoldHold: Boolean,
): State<Dp> {
    val density = LocalDensity.current
    val navigationInsets = WindowInsets.navigationBars
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    val liveImeInsets = WindowInsets.ime
    val heldImeBottom = LocalConversationHeldImeBottom.current.takeIf { usesScaffoldHold }
    return remember(density, navigationInsets, imeTargetInsets, liveImeInsets, heldImeBottom, showEmojiPane) {
        derivedStateOf(structuralEqualityPolicy()) {
            with(density) {
                val navigationBottom = navigationInsets.getBottom(this).toDp()
                if (composerBottomClusterAppliesImePadding(showEmojiPane)) {
                    composerBottomInset(
                        imeTargetBottom = imeTargetInsets.getBottom(this).toDp(),
                        navigationBottom = navigationBottom,
                        heldImeBottom = heldImeBottom?.invoke(),
                        liveImeBottom = if (heldImeBottom == null) 0.dp else liveImeInsets.getBottom(this).toDp(),
                    )
                } else {
                    navigationBottom
                }
            }
        }
    }
}

/** Budgets keyboard and navigation space still outside the scaffold's held inset. */
internal fun composerBottomInset(
    imeTargetBottom: Dp,
    navigationBottom: Dp,
    heldImeBottom: Dp?,
    liveImeBottom: Dp,
): Dp =
    if (heldImeBottom == null) {
        maxOf(imeTargetBottom, navigationBottom)
    } else {
        // The scaffold has already shrunk the constraints by the hold and consumed the live inset.
        maxOf(0.dp, imeTargetBottom - heldImeBottom, navigationBottom - liveImeBottom)
    }

/**
 * Starting a reply grows the bottom input cluster by inserting the preview card.
 * Re-anchor only on the null -> non-null edge; recompositions while the same
 * reply is active must not keep stealing scroll while the user types (#1109).
 */
internal fun shouldReanchorBottomInputForReplyTargetChange(
    hadReplyTarget: Boolean,
    hasReplyTarget: Boolean,
): Boolean = hasReplyTarget && !hadReplyTarget
