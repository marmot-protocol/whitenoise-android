package dev.ipf.whitenoise.android.ui.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableChipColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.amoledSelectedChipBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

/**
 * A compact selectable filter or option. On AMOLED, a gray outline marks selection and leading icons stay visible.
 * Light and dark themes use the secondary container and a check for selection.
 *
 * [showCheck] = false keeps the leading icon in every theme, for removable chips with a [trailingIcon].
 * [onLongClick] moves the gesture and semantics to one overlay that owns the whole chip, because the Material
 * chip has no long press; [modifier] then lands on that overlay, not on the chip's layout. [role] overrides the
 * chip's checkbox role, for example with a radio button in a single-choice group.
 * [contentDescription] names the chip for TalkBack when the visible label is truncated or carries a count.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
@Suppress("LongParameterList", "FunctionNaming")
internal fun WhiteNoiseFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    showCheck: Boolean = true,
    contentDescription: String? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    role: Role? = null,
    contentPadding: PaddingValues = FilterChipDefaults.ContentPadding,
    animateSelection: Boolean = false,
) {
    val interactions = remember { MutableInteractionSource() }
    val amoled = isAmoledSurfaceTheme()
    val lead = if (selected && showCheck && !amoled) ({ WhiteNoiseFilterChipCheck() }) else leadingIcon
    val border = whiteNoiseFilterChipBorder(selected, amoled, animateSelection)
    val colors = whiteNoiseFilterChipColors(selected, animateSelection)
    val overlay = onLongClick != null
    val describe =
        if (contentDescription == null && role == null) {
            Modifier
        } else {
            Modifier.semantics {
                if (contentDescription != null) this.contentDescription = contentDescription
                if (role != null) this.role = role
            }
        }
    val chip: @Composable (Modifier) -> Unit = { chipModifier ->
        FilterChip(
            selected = selected,
            onClick = if (overlay) ({}) else onClick,
            label = label,
            modifier = chipModifier,
            enabled = enabled,
            leadingIcon = lead,
            trailingIcon = trailingIcon,
            shape = CircleShape,
            colors = colors,
            border = border,
            contentPadding = contentPadding,
            interactionSource = interactions,
        )
    }
    if (!overlay) {
        chip(modifier.then(describe))
        return
    }
    Box {
        chip(Modifier.clearAndSetSemantics {})
        Box(
            modifier =
                modifier
                    .matchParentSize()
                    .combinedClickable(
                        interactionSource = interactions,
                        indication = null,
                        enabled = enabled,
                        onClick = onClick,
                        onLongClick = onLongClick,
                        onLongClickLabel = longClickLabel,
                        role = role ?: Role.Checkbox,
                    ).semantics(mergeDescendants = true) {
                        if (contentDescription != null) this.contentDescription = contentDescription
                        this.selected = selected
                        if (role != null) this.role = role
                    },
        )
    }
}

private const val FILTER_CHIP_SELECTION_MILLIS = 240
private const val FILTER_CHIP_BORDER_ALPHA_EPSILON = 0.004f

/** Resolves static or smoothly animated filter-chip colours depending on [animateSelection]. */
@Composable
private fun whiteNoiseFilterChipColors(
    selected: Boolean,
    animateSelection: Boolean,
): SelectableChipColors =
    if (animateSelection) {
        animatedWhiteNoiseFilterChipColors(selected, rememberSystemAnimationsEnabled())
    } else {
        FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            labelColor = MaterialTheme.colorScheme.onSurface,
            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
            selectedTrailingIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }

/** Resolves the static or smoothly fading AMOLED selection border depending on [animateSelection]. */
@Composable
private fun whiteNoiseFilterChipBorder(
    selected: Boolean,
    amoled: Boolean,
    animateSelection: Boolean,
): BorderStroke? =
    if (animateSelection) {
        animatedAmoledSelectedChipBorder(selected, amoled, rememberSystemAnimationsEnabled())
    } else {
        amoledSelectedChipBorder(selected)
    }

/** Smoothly animates tonal filter-chip colours on selection change while keeping settled states exact. */
@Composable
private fun animatedWhiteNoiseFilterChipColors(
    selected: Boolean,
    animationsEnabled: Boolean,
): SelectableChipColors {
    val spec =
        remember(animationsEnabled) {
            if (animationsEnabled) tween<Color>(FILTER_CHIP_SELECTION_MILLIS, easing = AppMotionOpenEasing) else snap()
        }
    val container by animateColorAsState(
        targetValue =
            if (selected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        animationSpec = spec,
        label = "chip-container",
    )
    val label by animateColorAsState(
        targetValue =
            if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        animationSpec = spec,
        label = "chip-label",
    )
    return FilterChipDefaults.filterChipColors(
        containerColor = container,
        labelColor = label,
        iconColor = label,
        selectedContainerColor = container,
        selectedLabelColor = label,
        selectedLeadingIconColor = label,
        selectedTrailingIconColor = label,
    )
}

/** Smoothly fades the AMOLED selection border in and out while omitting the stroke once fully transparent. */
@Composable
private fun animatedAmoledSelectedChipBorder(
    selected: Boolean,
    amoled: Boolean,
    animationsEnabled: Boolean,
): BorderStroke? {
    val selectedStroke = if (amoled) amoledSelectedChipBorder(true) else null
    if (selectedStroke == null) return null
    val spec =
        remember(animationsEnabled) {
            if (animationsEnabled) tween<Color>(FILTER_CHIP_SELECTION_MILLIS, easing = AppMotionOpenEasing) else snap()
        }
    val targetColor =
        if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f) else Color.Transparent
    val borderColor by animateColorAsState(targetValue = targetColor, animationSpec = spec, label = "chip-border")
    return if (borderColor.alpha <= FILTER_CHIP_BORDER_ALPHA_EPSILON) {
        null
    } else {
        BorderStroke(selectedStroke.width, borderColor)
    }
}

/** The check that marks a selected chip, sized to the Material chip icon slot. */
@Composable
@Suppress("FunctionNaming")
private fun WhiteNoiseFilterChipCheck() {
    Icon(
        painterResource(R.drawable.ic_check),
        contentDescription = null,
        modifier = Modifier.size(FilterChipDefaults.IconSize),
    )
}
