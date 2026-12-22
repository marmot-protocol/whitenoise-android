@file:OptIn(ExperimentalMaterial3Api::class)

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.SurfaceMorphCard
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

/** Explicit styling for one visible row; obtain it from [SettingsGroupScope.row]. */
internal class SettingsRowContext internal constructor(
    val shapes: ListItemShapes,
    val containerColor: Color,
    val borderColor: Color,
    val suppressChrome: () -> Boolean = { false },
    val suppressSeam: () -> Boolean = suppressChrome,
)

/** A rendering entry has no application state; its caller owns actions and displayed values. */
internal class SettingsGroupEntry(
    val key: String,
    val content: @Composable (SettingsRowContext) -> Unit,
)

/** Collect visible rows before assigning positions; omit hidden rows with ordinary conditional calls. */
internal class SettingsGroupScope internal constructor() {
    internal val rows = mutableListOf<SettingsGroupEntry>()

    /** A stable, unique [key] preserves row composition when neighboring rows appear or disappear. */
    fun row(
        key: String,
        content: @Composable (SettingsRowContext) -> Unit,
    ) {
        require(rows.none { it.key == key }) { "Settings group row key '$key' is already used" }
        rows.add(SettingsGroupEntry(key, content))
    }

    /** Convenience [SettingsSwitch] row resolving resource IDs inside composition. */
    @Suppress("LongParameterList")
    fun switchRow(
        key: String,
        @StringRes titleRes: Int,
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        @DrawableRes iconRes: Int? = null,
        @StringRes explanationRes: Int? = null,
        @StringRes subtitleRes: Int? = null,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        busy: Boolean = false,
    ) = row(key) { context ->
        SettingsSwitch(
            context = context,
            title = stringResource(titleRes),
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = modifier,
            explanation = explanationRes?.let { stringResource(it) },
            subtitle = subtitleRes?.let { stringResource(it) },
            enabled = enabled,
            busy = busy,
            leading = iconRes?.let { { SettingsLeadingIcon(it) } },
        )
    }

    /** Convenience [SettingsAction] row resolving resource IDs inside composition. */
    @Suppress("LongParameterList")
    fun actionRow(
        key: String,
        @StringRes titleRes: Int,
        onClick: () -> Unit,
        @DrawableRes iconRes: Int? = null,
        @StringRes explanationRes: Int? = null,
        @StringRes subtitleRes: Int? = null,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        destructive: Boolean = false,
        opensRoute: Boolean = false,
        routeKey: Any? = null,
    ) = row(key) { context ->
        SettingsAction(
            context = context,
            title = stringResource(titleRes),
            onClick = onClick,
            modifier = modifier,
            explanation = explanationRes?.let { stringResource(it) },
            subtitle = subtitleRes?.let { stringResource(it) },
            enabled = enabled,
            destructive = destructive,
            opensRoute = opensRoute,
            leading = iconRes?.let { { SettingsLeadingIcon(it) } },
            routeKey = routeKey,
        )
    }

    /** Convenience [SettingsLink] row resolving resource IDs and optional [value] inside composition. */
    @Suppress("LongParameterList")
    fun linkRow(
        key: String,
        @StringRes titleRes: Int,
        onClick: () -> Unit,
        @DrawableRes iconRes: Int? = null,
        @StringRes explanationRes: Int? = null,
        @StringRes subtitleRes: Int? = null,
        value: (@Composable () -> String?)? = null,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        busy: Boolean = false,
        destructive: Boolean = false,
        routeKey: Any? = null,
    ) = row(key) { context ->
        SettingsLink(
            context = context,
            title = stringResource(titleRes),
            onClick = onClick,
            modifier = modifier,
            explanation = explanationRes?.let { stringResource(it) },
            subtitle = subtitleRes?.let { stringResource(it) },
            value = value?.invoke(),
            enabled = enabled,
            busy = busy,
            destructive = destructive,
            leading = iconRes?.let { { SettingsLeadingIcon(it) } },
            routeKey = routeKey,
        )
    }
}

/** Marks a settings group's container so tests can tell which rows share one group. */
internal val SettingsGroupKey = SemanticsPropertyKey<Unit>("SettingsGroup")

private var SemanticsPropertyReceiver.settingsGroup by SettingsGroupKey

/** Marks a switch, link, action or value row, so tests tell rows apart from controls nested in a row's end slot. */
internal val SettingsRowKey = SemanticsPropertyKey<Unit>("SettingsRow")

internal var SemanticsPropertyReceiver.settingsRow by SettingsRowKey

/**
 * Material list group with positions computed from the complete visible row set.
 *
 * The group owns the compact screen margin; headers and helpers sit at the 32 dp content line.
 * No theme, preference, or route changes occur here. Non-AMOLED rows keep Material's segmented
 * gap; AMOLED rows touch and share one-pixel seams.
 */
@Composable
internal fun SettingsGroup(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    destination: Any? = null,
    surface: Any = destination ?: Unit,
    onMeasured: ((SurfaceMorphCard?) -> Unit)? = null,
    content: SettingsGroupScope.() -> Unit,
) {
    val group = SettingsGroupScope().apply(content)
    val firstRun = LocalFirstRunSettings.current
    if (firstRun != null) {
        val item = LocalSettingsSearchItemKey.current
        group.rows.removeAll { !firstRun.allowsRow(item, it.key) }
    }
    val gap = WhiteNoiseListItemDefaults.segmentedGap
    val page = LocalSettingsCardMorph.current?.page
    val token = remember(page, destination, surface) { Any() }
    val native =
        rememberSettingsNativeSurface(
            destination,
            containerColor,
            surface,
            registrationToken = token,
            onMeasured = onMeasured,
        )
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
            .then(native.first)
            .settingsCardMorph()
            .semantics { settingsGroup = Unit },
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        group.rows.forEachIndexed { index, entry ->
            key(entry.key) {
                val row = settingsRowContext(index, group.rows.size, containerColor)
                SettingsSearchRowReveal(
                    entry.key,
                    Modifier.fillMaxWidth().then(rememberSettingsNativeRow(token, entry.key, row)),
                ) {
                    entry.content(
                        SettingsRowContext(row.shapes, row.containerColor, row.borderColor, native.second, { false }),
                    )
                }
            }
        }
    }
}

/** Styling for row [index] of [count] in one segmented group, also for lists too long for [SettingsGroup]. */
@Composable
internal fun settingsRowContext(
    index: Int,
    count: Int,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
): SettingsRowContext {
    val borderColor = if (isAmoledSurfaceTheme()) MaterialTheme.colorScheme.outline else Color.Unspecified
    return SettingsRowContext(WhiteNoiseListItemDefaults.segmentedShapes(index, count), containerColor, borderColor)
}

/**
 * One native toggle action covers the entire row; the child switch is decorative.
 *
 * Both [enabled] and [busy] gate edits while the caller retains the authoritative [checked] value.
 * Busy rows replace the decorative switch with the existing Material progress indicator. [leading]
 * is the same slot the link and action rows expose, so every group carries one icon column.
 * [trailingAction] sits just before the switch as its own click target, such as a compact reset button.
 */
@Composable
internal fun SettingsSwitch(
    context: SettingsRowContext,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    explanation: String? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    leading: (@Composable () -> Unit)?,
    trailingAction: (@Composable () -> Unit)? = null,
) = SettingsToggleRow(
    context,
    title,
    checked,
    onCheckedChange,
    modifier,
    explanation,
    subtitle,
    enabled,
    busy,
    leading,
    Role.Switch,
    hyphenateText = true,
) { editable ->
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (trailingAction != null) {
            Box(Modifier.overlapListItemTrailingGap()) { trailingAction() }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = editable,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

/** [SettingsSwitch] for a pick-from-a-list choice: the same whole-row toggle with a decorative check box. */
@Composable
internal fun SettingsCheckbox(
    context: SettingsRowContext,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    explanation: String? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)?,
) = SettingsToggleRow(
    context,
    title,
    checked,
    onCheckedChange,
    modifier,
    explanation,
    subtitle,
    enabled,
    busy = false,
    leading,
    Role.Checkbox,
) { editable ->
    WhiteNoiseSelectionCheckbox(checked = checked, enabled = editable)
}

/** Shared settings row whose trailing control, a switch or a check box, toggles the whole row. */
@Composable
private fun SettingsToggleRow(
    context: SettingsRowContext,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier,
    explanation: String?,
    subtitle: String?,
    enabled: Boolean,
    busy: Boolean,
    leading: (@Composable () -> Unit)?,
    toggleRole: Role,
    hyphenateText: Boolean = false,
    control: @Composable (editable: Boolean) -> Unit,
) {
    val editable = enabled && !busy
    ListItem(
        checked = checked,
        onCheckedChange = onCheckedChange,
        shapes = context.shapes,
        modifier =
            modifier
                .fillMaxWidth()
                .settingsRowBorder(context)
                .explainOnLongPress(explanation, title)
                .semantics {
                    role = toggleRole
                    settingsRow = Unit
                },
        enabled = editable,
        leadingContent = settingsLeadingSlot(leading, editable),
        supportingContent =
            subtitle?.let {
                {
                    HyphenateOverflowingWords(it, hyphenateText) { onTextLayout ->
                        SettingsRowSupportingText(it, editable, onTextLayout)
                    }
                }
            },
        trailingContent = { SettingsRowTrailing(busy) { control(editable) } },
        colors = settingsRowColors(context),
        content = {
            HyphenateOverflowingWords(title, hyphenateText) { onTextLayout ->
                SettingsRowTitle(title, editable, onTextLayout = onTextLayout)
            }
        },
    )
}

/**
 * A navigation action with wrapping value/subtitle text and a mirrored chevron or caller-owned end control.
 * A subtitle equal to the value is shown once rather than repeated; busy state replaces either end control.
 * [supportingContent] replaces the value and subtitle text when a row draws its own value line.
 */
@Composable
internal fun SettingsLink(
    context: SettingsRowContext,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    explanation: String? = null,
    holdToExplain: Boolean = true,
    subtitle: String? = null,
    value: String? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    destructive: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)?,
    routeKey: Any? = null,
    supportingContent: (@Composable () -> Unit)? = null,
) {
    val (origin, navigate) = rememberSettingsRouteClick(context, routeKey, onClick)
    val editable = enabled && !busy
    val summary = listOfNotNull(value, subtitle).distinct().joinToString("\n").takeIf { it.isNotEmpty() }
    ListItem(
        onClick = navigate,
        shapes = context.shapes,
        modifier =
            modifier
                .then(origin)
                .fillMaxWidth()
                .settingsRowBorder(context)
                .explainOnLongPress(explanation, title, holdToExplain)
                .semantics {
                    role = Role.Button
                    settingsRow = Unit
                },
        enabled = editable,
        leadingContent = settingsLeadingSlot(leading, editable, destructive),
        supportingContent = supportingContent ?: summary?.let { { SettingsRowSupportingText(it, editable) } },
        trailingContent = {
            SettingsRowTrailing(busy) {
                if (trailing != null) {
                    trailing()
                } else {
                    Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                }
            }
        },
        colors = settingsRowColors(context),
        content = { SettingsRowTitle(title, editable, destructive) },
    )
}

/**
 * Row that performs an action in place instead of opening a destination, so it carries no chevron.
 *
 * [destructive] actions use the error role for the title and for a [SettingsLeadingIcon] in the leading slot.
 */
@Composable
internal fun SettingsAction(
    context: SettingsRowContext,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    explanation: String? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    opensRoute: Boolean = false,
    leading: (@Composable () -> Unit)?,
    routeKey: Any? = null,
    titleCanContainEmoji: Boolean = true,
    supportingContent: (@Composable () -> Unit)? = null,
) {
    val (origin, navigate) = rememberSettingsRouteClick(context, routeKey, onClick)
    ListItem(
        onClick = if (opensRoute) navigate else onClick,
        shapes = context.shapes,
        modifier =
            modifier
                .then(if (opensRoute) origin else Modifier)
                .fillMaxWidth()
                .settingsRowBorder(context)
                .explainOnLongPress(explanation, title)
                .semantics {
                    role = Role.Button
                    settingsRow = Unit
                },
        enabled = enabled,
        leadingContent = settingsLeadingSlot(leading, enabled, destructive),
        supportingContent = supportingContent ?: subtitle?.let { { SettingsRowSupportingText(it, enabled) } },
        colors = settingsRowColors(context),
        content = { SettingsRowTitle(title, enabled, destructive, titleCanContainEmoji) },
    )
}

/** Holding a row with [explanation] explains [title]; rows without one keep their ordinary press. */
@Composable
private fun Modifier.explainOnLongPress(
    explanation: String?,
    title: String,
    holdToExplain: Boolean = true,
): Modifier = explainOnLongPress(explanation?.let { Explanation(title, it) }, holdToExplain = holdToExplain)

/** Keep the group fill identical at rest, checked, and disabled so only the control reports state. */
@Composable
private fun settingsRowColors(context: SettingsRowContext): ListItemColors =
    ListItemDefaults.colors(
        containerColor = context.containerColor,
        disabledContainerColor = context.containerColor,
        selectedContainerColor = context.containerColor,
    )

/**
 * One selectable choice in a radio-style group; the leading radio button is decorative and the row
 * carries the single `RadioButton` role and selected state.
 *
 * [highlightSelected] tints the selected row as picker groups do; theme-mode groups
 * pass `false` so all modes keep one fill and only the radio reports the choice.
 */
@Composable
internal fun SettingsChoice(
    context: SettingsRowContext,
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    explanation: String? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    highlightSelected: Boolean = true,
) {
    ListItem(
        selected = selected,
        onClick = onClick,
        shapes = context.shapes,
        modifier = modifier.fillMaxWidth().settingsRowBorder(context).explainOnLongPress(explanation, title),
        enabled = enabled,
        leadingContent = {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                modifier = Modifier.clearAndSetSemantics {},
            )
        },
        supportingContent = subtitle?.let { { SettingsRowSupportingText(it, enabled) } },
        colors = settingsChoiceColors(context, highlightSelected),
        content = { SettingsRowTitle(title, enabled) },
    )
}

/** Choice rows share the group fill except for an optional tonal highlight on the selected row. */
@Composable
private fun settingsChoiceColors(
    context: SettingsRowContext,
    highlightSelected: Boolean,
): ListItemColors {
    val selectedContainer =
        when {
            !highlightSelected -> context.containerColor
            isAmoledSurfaceTheme() -> {
                MaterialTheme.colorScheme.onSurface.copy(alpha = SettingsRowDefaults.AmoledSelectionAlpha)
            }
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
    return ListItemDefaults.colors(
        containerColor = context.containerColor,
        disabledContainerColor = context.containerColor,
        selectedContainerColor = selectedContainer,
    )
}
