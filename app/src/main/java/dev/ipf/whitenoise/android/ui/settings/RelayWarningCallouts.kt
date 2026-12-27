@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

private val WarningIconSize = 20.dp
private val DismissIconSize = 20.dp
private val WarningToggleMinHeight = Dimens.spaceXxl + Dimens.spaceMd
private const val EXPANDED_ICON_ROTATION = 180f

/** The warnings MDK still raises and the person has not dismissed, most severe first as MDK orders them. */
internal val AccountRelayHealthFfi.activeWarnings: List<AccountRelayWarningFfi>
    get() = warnings.filterNot { it.dismissed }

/**
 * Whether the warning is about the account's relays as a whole or its profile relays list, never about how
 * invitations reach this account. Such a warning leads Account relays, so Invitation delivery holds only inbox
 * warnings.
 */
internal val AccountRelayWarningFfi.isAccountWide: Boolean
    get() = kind in ACCOUNT_WIDE_WARNING_KINDS

/** Warning kinds about the combined lists or the profile relays list, which say nothing about invitations. */
private val ACCOUNT_WIDE_WARNING_KINDS =
    setOf(
        RelayWarningKindFfi.TOO_MANY_RELAYS,
        RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE,
        RelayWarningKindFfi.NIP65_RELAYS_NOT_ALLOWED,
    )

/** Whether a check this screen asked for, or one MDK reports on any relay, is running. */
internal val RelayHealthView.rechecking: Boolean
    get() = checking || health.rows.any { it.checking }

/**
 * Renders critical warnings in full error callouts and groups non-critical warnings into one compact card (filled
 * container in light/dark, pure-black surface with `amoledOutlineBorder()` on AMOLED) so stacked warnings stay
 * scannable without pushing the relay list off screen. Each dismissible row keeps its inline trailing close icon
 * backed by MDK's dismissal persistence.
 */
internal fun LazyListScope.relayWarningCallouts(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
    groupKey: String,
) {
    val (critical, nonCritical) = warnings.partition { it.severity == RelayWarningSeverityFfi.CRITICAL }
    critical.forEach { warning ->
        item(key = warning.tag) { CriticalRelayWarningCallout(warning, view) }
    }
    if (nonCritical.isNotEmpty()) {
        item(key = groupKey) {
            GroupedRelayWarningsCard(
                warnings = nonCritical,
                view = view,
                busy = busy,
                groupKey = groupKey,
                collapseAll = critical.isNotEmpty(),
            )
        }
    }
}

/** Composable equivalent of [relayWarningCallouts] for compact vertical grouping inside a single list section. */
@Composable
internal fun RelayWarningCalloutsContent(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
    groupKey: String,
    inlineRepair: (@Composable () -> Unit)? = null,
) {
    val (critical, nonCritical) = warnings.partition { it.severity == RelayWarningSeverityFfi.CRITICAL }
    critical.forEach { warning -> CriticalRelayWarningCallout(warning, view) }
    if (nonCritical.isNotEmpty()) {
        GroupedRelayWarningsCard(
            warnings = nonCritical,
            view = view,
            busy = busy,
            groupKey = groupKey,
            collapseAll = critical.isNotEmpty(),
            inlineRepair = inlineRepair.takeIf { critical.isEmpty() && nonCritical.size > 1 },
        )
    }
}

/** Formats [warning]'s localized title and detail, marking check-derived titles during a recheck. */
@Composable
private fun relayWarningText(
    warning: AccountRelayWarningFfi,
    view: RelayHealthView,
): Pair<String, String> {
    val copy = warning.warningCopy()
    val rawTitle = stringResource(copy.titleRes)
    val title = if (view.rechecking && warning.restsOnCheck(view.health)) previousResult(rawTitle) else rawTitle
    val count = warning.observedValue?.takeIf { warning.kind == RelayWarningKindFfi.TOO_MANY_RELAYS }?.toInt()
    val detail =
        when {
            count != null -> pluralStringResource(R.plurals.relay_health_many_count_detail, count, count)
            copy.namesRelays -> stringResource(copy.detailRes, relayNames(warning.relays, view.health))
            else -> stringResource(copy.detailRes)
        }
    return title to detail
}

/** Critical warnings stay prominent in the error callout style and cannot be dismissed. */
@Composable
private fun CriticalRelayWarningCallout(
    warning: AccountRelayWarningFfi,
    view: RelayHealthView,
) {
    val (title, detail) = relayWarningText(warning, view)
    WhiteNoiseCallout(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag(warning.tag),
        text = detail,
        title = title,
        icon = warning.severity.iconRes(),
        isError = true,
    )
}

/**
 * One compact card holding non-critical warnings in a section. Shows at most one primary warning by default and
 * tucks additional warnings behind an inline disclosure row so the relay list stays visible above the fold.
 */
@Composable
private fun GroupedRelayWarningsCard(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
    groupKey: String,
    collapseAll: Boolean = false,
    inlineRepair: (@Composable () -> Unit)? = null,
) {
    val firstTag = warnings.first().tag
    var expanded by rememberSaveable(groupKey, collapseAll) { mutableStateOf(false) }
    val collapsedVisible = if (collapseAll) 0 else 1
    val visibleCount = if (expanded) warnings.size else minOf(warnings.size, collapsedVisible)
    val hiddenCount = (warnings.size - visibleCount).coerceAtLeast(0)
    val containerColor =
        if (isAmoledSurfaceTheme()) {
            MaterialTheme.colorScheme.surface
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        color = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.fillMaxWidth()) {
            warnings.take(visibleCount).forEachIndexed { index, warning ->
                if (index > 0) {
                    AppDivider(
                        modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
                    )
                }
                key(warning.tag, warning.affectedRelaysFingerprint) {
                    CompactRelayWarningRow(warning, view, busy)
                }
            }
            if (warnings.size > collapsedVisible) {
                if (visibleCount > 0) {
                    AppDivider(
                        modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
                    )
                }
                RelayWarningsExpandToggle(
                    firstTag = firstTag,
                    expanded = expanded,
                    hiddenCount = hiddenCount,
                    onToggle = { expanded = !expanded },
                    trailingAction = inlineRepair,
                )
            }
        }
    }
}

/** Compact inline toggle revealing or hiding secondary relay warnings, with an optional inline repair button. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RelayWarningsExpandToggle(
    firstTag: String,
    expanded: Boolean,
    hiddenCount: Int,
    onToggle: () -> Unit,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    val label =
        if (expanded) {
            stringResource(R.string.relay_health_fewer_warnings)
        } else {
            pluralStringResource(R.plurals.relay_health_more_warnings, hiddenCount, hiddenCount)
        }
    val stateLabel =
        stringResource(
            if (expanded) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed,
        )
    FlowRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = Dimens.spaceXs),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier
                    .defaultMinSize(minHeight = WarningToggleMinHeight)
                    .clickable(role = Role.Button, onClick = onToggle)
                    .testTag("relay-warnings.toggle.$firstTag")
                    .semantics { stateDescription = stateLabel },
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Icon(
                painterResource(R.drawable.ic_expand_more),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.rotate(if (expanded) EXPANDED_ICON_ROTATION else 0f),
            )
        }
        trailingAction?.invoke()
    }
}

/** One non-critical warning row with leading severity icon, concise copy and inline trailing dismiss icon. */
@Composable
private fun CompactRelayWarningRow(
    warning: AccountRelayWarningFfi,
    view: RelayHealthView,
    busy: Boolean,
) {
    val (title, detail) = relayWarningText(warning, view)
    val accent = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(
                    start = WhiteNoiseSpacing.CompactScreenMargin,
                    top = Dimens.spaceSm,
                    end = Dimens.spaceXs,
                    bottom = Dimens.spaceSm,
                ).testTag(warning.tag),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            painterResource(warning.severity.iconRes()),
            contentDescription = null,
            tint = accent,
            modifier = Modifier.padding(top = Dimens.spaceXxs).size(WarningIconSize),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = accent)
        }
        IconButton(
            onClick = { view.onDismissWarning(warning) },
            enabled = !busy,
            modifier =
                Modifier
                    .testTag("${warning.tag}.dismiss")
                    .explainOnLongPress(
                        R.string.relay_health_dismiss,
                        R.string.explanation_relays_health_dismiss,
                    ),
        ) {
            Icon(
                painterResource(R.drawable.ic_close),
                contentDescription = stringResource(R.string.relay_health_dismiss),
                modifier = Modifier.size(DismissIconSize),
                tint = accent,
            )
        }
    }
}

/**
 * Brings back the warnings the person dismissed, shown only while MDK reports any. MDK also brings one back on its
 * own when its snooze ends, its severity rises or its relays change.
 */
internal fun SettingsGroupScope.restoreDismissedWarningsRow(
    view: RelayHealthView,
    busy: Boolean,
) {
    val dismissed = view.health.warnings.count { it.dismissed }
    if (dismissed == 0) return
    row("restore-warnings") { context ->
        SettingsAction(
            context = context,
            title = pluralStringResource(R.plurals.relay_health_show_dismissed, dismissed, dismissed),
            onClick = view.onRestoreWarnings,
            modifier = Modifier.testTag(RELAY_HEALTH_RESTORE_TAG),
            explanation = stringResource(R.string.explanation_relays_health_show_dismissed),
            enabled = !busy,
            leading = { SettingsLeadingIcon(R.drawable.ic_history) },
        )
    }
}

internal const val RELAY_HEALTH_RESTORE_TAG = "relay-health.restore-warnings"
