@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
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
 * Compact warning callouts for [warnings]. Critical warnings keep their own error surface and remain expanded;
 * non-critical warnings share one grouped surface and collapse secondary detail rows whenever multiple warnings appear
 * on the screen so relays stay visible on phone viewports.
 */
internal fun LazyListScope.relayWarningCallouts(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
) {
    if (warnings.isEmpty()) return
    val groupKey = if (warnings.first().isAccountWide) "relay-warnings.account" else "relay-warnings.delivery"
    item(key = groupKey) { RelayWarningCalloutsGroup(warnings, view, busy) }
}

/** Renders the grouped warning callout cards for [warnings]. */
@Composable
internal fun RelayWarningCalloutsGroup(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
) {
    if (warnings.isEmpty()) return
    val accountWide = warnings.first().isAccountWide
    val (critical, secondary) = warnings.partition { it.severity == RelayWarningSeverityFfi.CRITICAL }
    val allActive = view.health.activeWarnings
    val totalSecondary = allActive.count { it.severity != RelayWarningSeverityFfi.CRITICAL }
    val deliveryCount = allActive.count { !it.isAccountWide }
    val summarizeAccountGroup = accountWide && secondary.size > 1 && deliveryCount > 1
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) {
        critical.forEach { warning ->
            key(warning.composeKey) {
                val colors = relayWarningColors(critical = true)
                Surface(
                    modifier = Modifier.fillMaxWidth().testTag(warning.tag),
                    color = colors.container,
                    contentColor = colors.content,
                    border = colors.border,
                    shape = MaterialTheme.shapes.large,
                ) {
                    RelayWarningRow(warning, view, busy, colors, collapsible = false)
                }
            }
        }
        if (secondary.isNotEmpty()) {
            SecondaryWarningGroup(
                warnings = secondary,
                view = view,
                busy = busy,
                collapsible = totalSecondary > 1,
                summarizeInitially = summarizeAccountGroup,
            )
        }
    }
}

@Composable
private fun SecondaryWarningGroup(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
    collapsible: Boolean,
    summarizeInitially: Boolean,
) {
    val colors = relayWarningColors(critical = false)
    var groupExpanded by rememberSaveable(summarizeInitially) { mutableStateOf(false) }
    val showSummaryOnly = summarizeInitially && !groupExpanded
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.container,
        contentColor = colors.content,
        border = colors.border,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.fillMaxWidth()) {
            if (summarizeInitially) {
                AccountWarningsSummaryRow(
                    warnings = warnings,
                    colors = colors,
                    expanded = groupExpanded,
                    onToggle = { groupExpanded = !groupExpanded },
                )
            }
            if (!showSummaryOnly) {
                warnings.forEachIndexed { index, warning ->
                    if (index > 0 || summarizeInitially) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    key(warning.composeKey) {
                        RelayWarningRow(
                            warning = warning,
                            view = view,
                            busy = busy,
                            colors = colors,
                            collapsible = collapsible,
                            modifier = Modifier.testTag(warning.tag),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountWarningsSummaryRow(
    warnings: List<AccountRelayWarningFfi>,
    colors: RelayWarningColors,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val summaryState =
        stringResource(
            if (expanded) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed,
        )
    val summaryAction = stringResource(if (expanded) R.string.setup_hide_details else R.string.setup_details)
    RelayWarningBody(
        iconRes = warnings.first().severity.iconRes(),
        displayTitle =
            pluralStringResource(R.plurals.relay_health_account_warnings_summary, warnings.size, warnings.size),
        detail = null,
        colors = colors,
        collapsible = true,
        expanded = expanded,
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = WarningRowMinHeight)
                .clickable(onClickLabel = summaryAction, role = Role.Button, onClick = onToggle)
                .semantics { stateDescription = summaryState }
                .testTag("relay-warnings.account.summary")
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
    )
}

private val AccountRelayWarningFfi.composeKey: String
    get() = "$tag|$affectedRelaysFingerprint"

@Composable
private fun RelayWarningRow(
    warning: AccountRelayWarningFfi,
    view: RelayHealthView,
    busy: Boolean,
    colors: RelayWarningColors,
    collapsible: Boolean,
    modifier: Modifier = Modifier,
) {
    val copy = warning.warningCopy()
    val title = stringResource(copy.titleRes)
    val detail = relayWarningDetail(warning, copy, view.health)
    val displayTitle = if (view.rechecking && warning.restsOnCheck(view.health)) previousResult(title) else title
    val dismissible = warning.severity != RelayWarningSeverityFfi.CRITICAL
    var expanded by rememberSaveable(warning.composeKey) { mutableStateOf(false) }
    val showDetail = !collapsible || expanded
    val stateLabel =
        stringResource(if (showDetail) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed)
    val actionLabel = stringResource(if (showDetail) R.string.setup_hide_details else R.string.setup_details)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = if (showDetail) Alignment.Top else Alignment.CenterVertically,
    ) {
        val contentModifier =
            if (collapsible) {
                Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = WarningRowMinHeight)
                    .clickable(onClickLabel = actionLabel, role = Role.Button) { expanded = !expanded }
                    .semantics { stateDescription = stateLabel }
                    .padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        top = if (showDetail) Dimens.spaceXs else 0.dp,
                        bottom = if (showDetail) Dimens.spaceXs else 0.dp,
                    )
            } else {
                Modifier
                    .weight(1f)
                    .padding(
                        start = WhiteNoiseSpacing.CompactScreenMargin,
                        top = Dimens.spaceSm,
                        end = if (dismissible) 0.dp else WhiteNoiseSpacing.CompactScreenMargin,
                        bottom = Dimens.spaceSm,
                    )
            }
        RelayWarningBody(
            iconRes = warning.severity.iconRes(),
            displayTitle = displayTitle,
            detail = detail.takeIf { showDetail },
            colors = colors,
            collapsible = collapsible,
            expanded = expanded,
            modifier = contentModifier,
        )
        if (dismissible) {
            RelayWarningDismissButton(
                warning = warning,
                displayTitle = displayTitle,
                enabled = !busy,
                tint = colors.content,
                onDismiss = { view.onDismissWarning(warning) },
            )
        }
    }
}

@Composable
private fun RelayWarningBody(
    iconRes: Int,
    displayTitle: String,
    detail: String?,
    colors: RelayWarningColors,
    collapsible: Boolean,
    expanded: Boolean,
    modifier: Modifier = Modifier,
) {
    val showDetail = detail != null
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        verticalAlignment = if (showDetail) Alignment.Top else Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(iconRes),
            contentDescription = null,
            tint = colors.icon,
            modifier = Modifier.padding(top = if (showDetail) Dimens.spaceXxs else 0.dp).size(WarningIconSize),
        )
        Column(
            modifier = Modifier.weight(1f).padding(vertical = if (showDetail) Dimens.spaceXxs else 0.dp),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs),
        ) {
            Text(
                displayTitle,
                style = MaterialTheme.typography.titleSmall,
                color = colors.accent,
                maxLines = if (showDetail) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        if (collapsible) {
            Icon(
                painterResource(R.drawable.ic_expand_more),
                contentDescription = null,
                tint = colors.content,
                modifier =
                    Modifier
                        .padding(top = if (showDetail) Dimens.spaceXxs else 0.dp)
                        .size(WarningChevronSize)
                        .rotate(if (expanded) WARNING_CHEVRON_EXPANDED_DEGREES else 0f),
            )
        }
    }
}

@Composable
private fun relayWarningDetail(
    warning: AccountRelayWarningFfi,
    copy: RelayWarningCopy,
    health: AccountRelayHealthFfi,
): String {
    val count = warning.observedValue?.takeIf { warning.kind == RelayWarningKindFfi.TOO_MANY_RELAYS }?.toInt()
    return when {
        count != null -> pluralStringResource(R.plurals.relay_health_many_count_detail, count, count)
        copy.namesRelays -> stringResource(copy.detailRes, relayNames(warning.relays, health))
        else -> stringResource(copy.detailRes)
    }
}

@Composable
private fun RelayWarningDismissButton(
    warning: AccountRelayWarningFfi,
    displayTitle: String,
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
            contentDescription = stringResource(R.string.relay_health_dismiss_named, displayTitle),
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
private val WarningChevronSize = 18.dp
private val WarningRowMinHeight = 48.dp
private const val WARNING_CHEVRON_EXPANDED_DEGREES = 180f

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
