package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.ChatFolderPill
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationFooter
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * The one circular selection mark of every multi-select list, dialog toggle, and settings check row.
 * The enclosing row owns toggle semantics, so this mark is decorative and never a second focus stop
 * or touch target.
 */
@Suppress("FunctionNaming")
@Composable
internal fun WhiteNoiseSelectionCheckbox(
    state: ToggleableState,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tag: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val disabledColor = scheme.onSurface.copy(alpha = SELECTION_DISABLED_ALPHA)
    val ringColor = if (enabled) scheme.outline else disabledColor
    val fillColor = if (enabled) scheme.primary else disabledColor
    val glyphColor = if (enabled) scheme.onPrimary else scheme.surface
    val checkPath = remember { Path() }
    Canvas(
        modifier = modifier.size(SelectionCheckboxSize).clearAndSetSemantics { tag?.let { testTag = it } },
    ) {
        val strokePx = SelectionStrokeWidth.toPx()
        val outerRadius = SelectionCircleDiameter.toPx() / 2f
        when (state) {
            ToggleableState.Off -> {
                drawCircle(
                    color = ringColor,
                    radius = outerRadius - strokePx / 2f,
                    style = Stroke(width = strokePx),
                )
            }
            ToggleableState.On -> {
                drawCircle(color = fillColor, radius = outerRadius)
                val box = SelectionCheckboxSize.toPx()
                val originX = center.x - box / 2f
                val originY = center.y - box / 2f
                checkPath.rewind()
                checkPath.moveTo(originX + box * CHECK_START_X, originY + box * CHECK_START_Y)
                checkPath.lineTo(originX + box * CHECK_MID_X, originY + box * CHECK_MID_Y)
                checkPath.lineTo(originX + box * CHECK_END_X, originY + box * CHECK_END_Y)
                drawPath(
                    path = checkPath,
                    color = glyphColor,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            ToggleableState.Indeterminate -> {
                drawCircle(color = fillColor, radius = outerRadius)
                val halfDash = SelectionIndeterminateDashWidth.toPx() / 2f
                val centerY = size.height / 2f
                drawLine(
                    color = glyphColor,
                    start = Offset(size.width / 2f - halfDash, centerY),
                    end = Offset(size.width / 2f + halfDash, centerY),
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

/** Two-state form of [WhiteNoiseSelectionCheckbox]. */
@Suppress("FunctionNaming")
@Composable
internal fun WhiteNoiseSelectionCheckbox(
    checked: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tag: String? = null,
) = WhiteNoiseSelectionCheckbox(
    state = if (checked) ToggleableState.On else ToggleableState.Off,
    modifier = modifier,
    enabled = enabled,
    tag = tag,
)

/**
 * All / Selected (N) filter of a multi-select list. Selected narrows the list to what is picked so each choice can be
 * reviewed and unchecked in place; it replaces summary cards and picked-item chips. Nothing shows until something is
 * selected, and the caller returns to All when the selection empties.
 */
@Suppress("FunctionNaming")
@Composable
internal fun WhiteNoiseSelectedFilter(
    selectedCount: Int,
    showingSelected: Boolean,
    onShowSelected: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    tagPrefix: String = "selection.filter",
) {
    if (selectedCount == 0) return
    Row(
        modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceXs),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChatFolderPill(
            stringResource(R.string.chat_list_filter_all),
            !showingSelected,
            "$tagPrefix.all",
            { onShowSelected(false) },
            labelMaxWidth = 140.dp,
        )
        ChatFolderPill(
            stringResource(R.string.destination_filter_selected, selectedCount),
            showingSelected,
            "$tagPrefix.selected",
            { onShowSelected(true) },
            labelMaxWidth = 180.dp,
        )
    }
}

/**
 * On/off state of [WhiteNoiseSelectedFilter], kept across recreation and reset by [keys]. It turns off when the
 * selection empties, so a later pick stays in All, and when [query] gains text, so typing shows search results. Callers
 * clear their query when switching to Selected.
 */
@Composable
internal fun rememberSelectedFilterState(
    vararg keys: Any?,
    selectedCount: Int,
    query: String? = null,
): MutableState<Boolean> {
    val showing = rememberSaveable(*keys) { mutableStateOf(false) }
    val empty = selectedCount == 0
    LaunchedEffect(empty) { if (empty) showing.value = false }
    LaunchedEffect(query) { if (!query.isNullOrBlank()) showing.value = false }
    return showing
}

/** "[label] (N)" once something is selected, else [label] alone. */
@Composable
internal fun selectionConfirmLabel(
    label: String,
    count: Int,
): String = if (count > 0) stringResource(R.string.selection_confirm_with_count, label, count) else label

/**
 * The pinned full-width confirm button of a multi-select list, above the keyboard and navigation bar, with an optional
 * leading [icon]. Its label carries the selected count, so no separate counter or summary is needed.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun WhiteNoiseSelectionConfirmBar(
    label: String,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    busy: Boolean = false,
    icon: ImageVector? = null,
    buttonModifier: Modifier = Modifier,
) {
    StickyFormActionBar(modifier.floatingDictationFooter()) {
        WhiteNoiseButton(
            onClick = onClick,
            enabled = enabled,
            loading = busy,
            loadingLabel = label,
            modifier = buttonModifier.fillMaxWidth(),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            }
            Text(selectionConfirmLabel(label, count))
        }
    }
}

private val SelectionCheckboxSize = 24.dp
private val SelectionCircleDiameter = 20.dp
private val SelectionStrokeWidth = 2.dp
private val SelectionIndeterminateDashWidth = 10.dp
private const val SELECTION_DISABLED_ALPHA = 0.38f
private const val CHECK_START_X = 0.29f
private const val CHECK_START_Y = 0.52f
private const val CHECK_MID_X = 0.44f
private const val CHECK_MID_Y = 0.67f
private const val CHECK_END_X = 0.72f
private const val CHECK_END_Y = 0.36f

/**
 * Keeps a standalone primary action above the keyboard and navigation bar.
 * The scaffold body scrolls above this footer. Its background shows through to the button.
 */
@Composable
internal fun StickyFormActionBar(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
    ) {
        content()
    }
}
