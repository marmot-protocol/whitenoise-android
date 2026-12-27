@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

/**
 * The filter entry beside a list's search field: a plain icon that fills while a filter is active (or takes a crisp
 * black surface with white outline on AMOLED, matching [WhiteNoiseFilledIconButton]). Within a theme it stays one
 * button whose colors change, so focus stays on it when a choice changes the active state. [activeExplanation] is
 * offered on a long press while active.
 */
@Composable
internal fun WhiteNoiseFilterIconButton(
    active: Boolean,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    activeExplanation: Explanation? = null,
) {
    val buttonModifier =
        modifier
            .semantics {
                contentDescription = description
                selected = active
            }.explainOnLongPress(activeExplanation.takeIf { active })
    if (isAmoledSurfaceTheme()) {
        val scheme = MaterialTheme.colorScheme
        OutlinedIconButton(
            onClick = onClick,
            modifier = buttonModifier,
            colors =
                if (active) {
                    IconButtonDefaults.outlinedIconButtonColors(
                        containerColor = scheme.surface,
                        contentColor = scheme.onSurface,
                    )
                } else {
                    IconButtonDefaults.iconButtonColors()
                },
            border = if (active) amoledOutlineBorder() else null,
        ) {
            Icon(painterResource(R.drawable.ic_filter_list), contentDescription = null)
        }
    } else {
        IconButton(
            onClick = onClick,
            modifier = buttonModifier,
            colors = if (active) IconButtonDefaults.filledIconButtonColors() else IconButtonDefaults.iconButtonColors(),
        ) {
            Icon(painterResource(R.drawable.ic_filter_list), contentDescription = null)
        }
    }
}

/** One removable chip in a [WhiteNoiseActiveFilterRow]. */
@Immutable
internal class ActiveFilterChip(
    val key: String,
    val removeDescription: String,
    val testTag: String,
    val onRemove: () -> Unit,
    val label: @Composable () -> Unit,
)

/**
 * The active filters under a list's search field: Clear all first, when [onClearAll] is set, then one removable chip
 * per filter. The row scrolls sideways instead of wrapping, so the list below keeps its position.
 */
@Composable
internal fun WhiteNoiseActiveFilterRow(
    chips: List<ActiveFilterChip>,
    onClearAll: (() -> Unit)?,
    clearAllTestTag: String,
    modifier: Modifier = Modifier,
) {
    val clearAllLabel = stringResource(R.string.chat_list_search_clear_all_filters)
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onClearAll != null) {
            item(key = "clear-all") {
                TextButton(
                    onClick = onClearAll,
                    modifier =
                        Modifier
                            .testTag(clearAllTestTag)
                            .semantics { contentDescription = clearAllLabel },
                ) {
                    Text(clearAllLabel)
                }
            }
        }
        items(chips, key = { it.key }) { chip ->
            WhiteNoiseFilterChip(
                selected = true,
                onClick = chip.onRemove,
                label = chip.label,
                trailingIcon = { Icon(painterResource(R.drawable.ic_close), contentDescription = null) },
                modifier = Modifier.testTag(chip.testTag),
                showCheck = false,
                contentDescription = chip.removeDescription,
            )
        }
    }
}
