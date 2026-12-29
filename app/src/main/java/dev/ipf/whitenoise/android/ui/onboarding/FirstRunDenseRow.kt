package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

/** True when the space between the [systemBars] is too short for the first-run page at its usual spacing. */
@Composable
internal fun isShortFirstRunWindow(systemBars: PaddingValues): Boolean {
    val bars = systemBars.calculateTopPadding() + systemBars.calculateBottomPadding()
    return LocalConfiguration.current.screenHeightDp.dp - bars < FULL_SPACING_HEIGHT
}

/** True when a one-line label at the current text size fits in a dense row. */
@Composable
internal fun fitsDenseRow(): Boolean {
    val label = MaterialTheme.typography.bodyLarge
    val labelHeight = with(LocalDensity.current) { label.lineHeight.toDp() }
    return labelHeight + ROW_LABEL_PADDING * 2 <= DENSE_ROW_HEIGHT
}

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

/** Every first-run row at its usual spacing, up to 115% text, plus a little room. */
private val FULL_SPACING_HEIGHT = 720.dp
private val STANDARD_ROW_HEIGHT = 56.dp
private val DENSE_ROW_HEIGHT = 48.dp

/** The space a list row keeps above and below its label. */
private val ROW_LABEL_PADDING = 10.dp
