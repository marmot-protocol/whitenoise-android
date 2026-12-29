package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp

/** True when the window is too short for the first-run page at its usual spacing. */
@Composable
internal fun isShortFirstRunWindow(): Boolean = LocalConfiguration.current.screenHeightDp < SHORT_WINDOW_HEIGHT_DP

/**
 * A one-line row gives up its spare height so a short window shows every choice; a wrapped label keeps the height it
 * needs.
 */
internal fun Modifier.denseRow(dense: Boolean): Modifier {
    if (!dense) return this
    return layout { measurable, constraints ->
        val natural = measurable.minIntrinsicHeight(constraints.maxWidth)
        val height = if (natural <= STANDARD_ROW_HEIGHT.roundToPx()) DENSE_ROW_HEIGHT.roundToPx() else natural
        val placeable = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
}

private const val SHORT_WINDOW_HEIGHT_DP = 600
private val STANDARD_ROW_HEIGHT = 56.dp
private val DENSE_ROW_HEIGHT = 48.dp
