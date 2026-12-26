@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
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
) {
    val (critical, nonCritical) = warnings.partition { it.severity == RelayWarningSeverityFfi.CRITICAL }
    critical.forEach { warning ->
        item(key = warning.tag) { CriticalRelayWarningCallout(warning, view) }
    }
    if (nonCritical.isNotEmpty()) {
        val groupKey = "relay-warnings-group.${nonCritical.first().tag}"
        item(key = groupKey) { GroupedRelayWarningsCard(nonCritical, view, busy) }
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
 * One compact card holding all non-critical warnings in a section, separated by hairlines, using a filled container
 * in light/dark and a pure-black outlined surface on AMOLED.
 */
@Composable
private fun GroupedRelayWarningsCard(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
) {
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
            warnings.forEachIndexed { index, warning ->
                if (index > 0) {
                    AppDivider(
                        modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
                    )
                }
                CompactRelayWarningRow(warning, view, busy)
            }
        }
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
                    top = Dimens.spaceMd,
                    end = Dimens.spaceXs,
                    bottom = Dimens.spaceMd,
                ).testTag(warning.tag),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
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
