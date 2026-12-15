package dev.ipf.whitenoise.android.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val LocalAmoledSurfaceTheme = staticCompositionLocalOf { false }

@Composable
internal fun isAmoledSurfaceTheme(): Boolean = LocalAmoledSurfaceTheme.current

@Composable
internal fun amoledDirectionalAccentColor(mine: Boolean): Color? =
    if (!isAmoledSurfaceTheme()) {
        null
    } else if (mine) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
    }

@Composable
internal fun amoledSurfaceBorderStroke(width: Dp = 1.dp): BorderStroke? =
    if (isAmoledSurfaceTheme()) {
        BorderStroke(width, MaterialTheme.colorScheme.outlineVariant)
    } else {
        null
    }

/** The gray selection outline used by compact options on pure black surfaces. */
@Composable
internal fun amoledSelectedChipBorder(selected: Boolean): BorderStroke? =
    if (selected && isAmoledSurfaceTheme()) {
        BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f))
    } else {
        null
    }

@Composable
internal fun Modifier.amoledSurfaceBorder(
    shape: Shape,
    width: Dp = 1.dp,
): Modifier =
    amoledSurfaceBorderStroke(width)?.let { stroke ->
        border(stroke, shape)
    } ?: this

/**
 * AMOLED fill for modal bottom sheets. The fill must ride the sheet's own
 * Surface via `containerColor`: a positional modifier (the previous
 * clip + background + border approach for #801) draws outside the sheet's
 * drag/settle translation on current material3, so the black panel painted at
 * the window top while the sheet's translated content was clipped away.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun amoledSheetContainerColor(): Color = if (isAmoledSurfaceTheme()) Color.Black else BottomSheetDefaults.ContainerColor

private const val AMOLED_DISABLED_OUTLINE_ALPHA = 0.38f

/** Shared edges between touching AMOLED rows dim to this alpha so only the group's outer outline reads white. */
internal const val AMOLED_ROW_SEAM_ALPHA = 0.24f

/** The one-pixel divider two connected AMOLED rows share: the group [outline] at [AMOLED_ROW_SEAM_ALPHA]. */
internal fun amoledRowSeamColor(outline: Color): Color = outline.copy(alpha = outline.alpha * AMOLED_ROW_SEAM_ALPHA)

/** One-pixel white outline for buttons and surfaces on AMOLED; null elsewhere so Material fills stand alone. */
@Composable
internal fun amoledOutlineBorder(enabled: Boolean = true): BorderStroke? =
    if (isAmoledSurfaceTheme()) {
        BorderStroke(1.dp, Color.White.copy(alpha = if (enabled) 1f else AMOLED_DISABLED_OUTLINE_ALPHA))
    } else {
        null
    }

private const val AMOLED_SELECTION_ALPHA = 0.16f

/** Selected-state fill: a faint white wash on AMOLED, where every tonal container is black, else [default]. */
@Composable
internal fun outlineSelectionColor(default: Color): Color =
    if (isAmoledSurfaceTheme()) {
        Color.White.copy(alpha = AMOLED_SELECTION_ALPHA)
    } else {
        default
    }

/** Filled buttons on AMOLED turn black with white content behind the outline instead of a tonal fill. */
@Composable
internal fun outlineButtonColors(): ButtonColors =
    if (isAmoledSurfaceTheme()) {
        ButtonDefaults.outlinedButtonColors(containerColor = Color.Black, contentColor = Color.White)
    } else {
        ButtonDefaults.buttonColors()
    }

/** Dark neutral pill fill for the borderless profile footer on pure black AMOLED (#5351). */
internal val AmoledProfileActionContainerColor = Color(0xFF262626)
