@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.graphics.Color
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
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

/** The warnings MDK still raises and the person has not dismissed, most severe first as MDK orders them. */
internal val AccountRelayHealthFfi.activeWarnings: List<AccountRelayWarningFfi>
    get() = warnings.filterNot { it.dismissed }

/**
 * Whether the warning is about the account's relays as a whole or its Profile relays list, never about how invitations
 * reach this account. Such a warning leads Account relays, so Invitation delivery holds only inbox warnings.
 */
internal val AccountRelayWarningFfi.isAccountWide: Boolean
    get() = kind in ACCOUNT_WIDE_WARNING_KINDS

/** Warning kinds about the combined lists or the Profile relays list, which say nothing about invitations. */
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
 * Compact stacked callouts for [warnings], each with its severity's icon and an inline trailing dismiss action when
 * non-critical. Grouping consecutive warnings in one compact column keeps the relay list reachable on screen.
 */
internal fun LazyListScope.relayWarningCallouts(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
) {
    if (warnings.isEmpty()) return
    val groupKey = if (warnings.first().isAccountWide) "relay-warnings.account" else "relay-warnings.delivery"
    item(key = groupKey) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
        ) {
            warnings.forEach { warning ->
                RelayWarningCallout(warning, view, busy)
            }
        }
    }
}

/**
 * A compact warning row: severity icon, distinct title and detail, and an inline trailing dismiss action for
 * non-critical warnings so stacked warnings stay compact above the relay list.
 */
@Composable
private fun RelayWarningCallout(
    warning: AccountRelayWarningFfi,
    view: RelayHealthView,
    busy: Boolean,
) {
    val copy = warning.warningCopy()
    val title = stringResource(copy.titleRes)
    val count = warning.observedValue?.takeIf { warning.kind == RelayWarningKindFfi.TOO_MANY_RELAYS }?.toInt()
    val detail =
        when {
            count != null -> pluralStringResource(R.plurals.relay_health_many_count_detail, count, count)
            copy.namesRelays -> stringResource(copy.detailRes, relayNames(warning.relays, view.health))
            else -> stringResource(copy.detailRes)
        }
    val critical = warning.severity == RelayWarningSeverityFfi.CRITICAL
    val dismissible = !critical
    val colors = relayWarningColors(critical)
    val displayTitle = if (view.rechecking && warning.restsOnCheck(view.health)) previousResult(title) else title
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(warning.tag),
        color = colors.container,
        contentColor = colors.content,
        border = colors.border,
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier =
                Modifier.padding(
                    start = WhiteNoiseSpacing.CompactScreenMargin,
                    top = Dimens.spaceSm,
                    end = if (dismissible) Dimens.spaceXs else WhiteNoiseSpacing.CompactScreenMargin,
                    bottom = Dimens.spaceSm,
                ),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                painterResource(warning.severity.iconRes()),
                contentDescription = null,
                tint = colors.icon,
                modifier = Modifier.padding(top = Dimens.spaceXxs).size(WarningIconSize),
            )
            Column(
                modifier = Modifier.weight(1f).padding(vertical = Dimens.spaceXxs),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs),
            ) {
                Text(displayTitle, style = MaterialTheme.typography.titleSmall, color = colors.accent)
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
            if (dismissible) {
                RelayWarningDismissButton(
                    warning = warning,
                    enabled = !busy,
                    tint = colors.content,
                    onDismiss = { view.onDismissWarning(warning) },
                )
            }
        }
    }
}

@Composable
private fun RelayWarningDismissButton(
    warning: AccountRelayWarningFfi,
    enabled: Boolean,
    tint: Color,
    onDismiss: () -> Unit,
) {
    IconButton(
        onClick = onDismiss,
        enabled = enabled,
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
            tint = tint,
        )
    }
}

private data class RelayWarningColors(
    val container: Color,
    val content: Color,
    val accent: Color,
    val icon: Color,
    val border: BorderStroke?,
)

@Composable
private fun relayWarningColors(critical: Boolean): RelayWarningColors {
    val amoled = isAmoledSurfaceTheme()
    val scheme = MaterialTheme.colorScheme
    return when {
        critical && amoled ->
            RelayWarningColors(
                container = scheme.surface,
                content = scheme.onSurface,
                accent = scheme.error,
                icon = scheme.error,
                border = BorderStroke(1.dp, scheme.error),
            )
        critical ->
            RelayWarningColors(
                container = scheme.errorContainer,
                content = scheme.onErrorContainer,
                accent = scheme.onErrorContainer,
                icon = scheme.onErrorContainer,
                border = null,
            )
        else ->
            RelayWarningColors(
                container = if (amoled) scheme.surface else scheme.surfaceContainer,
                content = scheme.onSurfaceVariant,
                accent = scheme.onSurface,
                icon = scheme.onSurfaceVariant,
                border = amoledOutlineBorder(),
            )
    }
}

private val WarningIconSize = 20.dp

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
