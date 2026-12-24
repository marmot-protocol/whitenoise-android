@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The warnings MDK still raises and the person has not dismissed, most severe first as MDK orders them. */
internal val AccountRelayHealthFfi.activeWarnings: List<AccountRelayWarningFfi>
    get() = warnings.filterNot { it.dismissed }

/**
 * Whether the warning is about the account's relays as a whole or its Where I post list, never about how invitations
 * reach this account. Such a warning leads Account relays, so Invitation delivery holds only inbox warnings.
 */
internal val AccountRelayWarningFfi.isAccountWide: Boolean
    get() = kind in ACCOUNT_WIDE_WARNING_KINDS

/** Warning kinds about the combined lists or the Where I post list, which say nothing about invitations. */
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
 * One callout per warning in [warnings], each with its severity's icon. A warning MDK lets the person dismiss, any
 * that is not critical, offers Dismiss; MDK keeps the dismissal and brings the warning back when it changes.
 */
internal fun LazyListScope.relayWarningCallouts(
    warnings: List<AccountRelayWarningFfi>,
    view: RelayHealthView,
    busy: Boolean,
) {
    warnings.forEach { warning ->
        item(key = warning.tag) { RelayWarningCallout(warning, view, busy) }
    }
}

/**
 * A warning's title and detail. The detail names its relays when the kind has any, and the total count warning
 * names the count MDK observed. While a check runs, a warning that rests on an earlier check is marked as the
 * previous result.
 */
@Composable
private fun RelayWarningCallout(
    warning: AccountRelayWarningFfi,
    view: RelayHealthView,
    busy: Boolean,
) {
    val copy = warning.kind.copy()
    val title = stringResource(copy.titleRes)
    val count = warning.observedValue?.takeIf { warning.kind == RelayWarningKindFfi.TOO_MANY_RELAYS }?.toInt()
    val detail =
        when {
            count != null -> pluralStringResource(R.plurals.relay_health_many_count_detail, count, count)
            copy.namesRelays -> stringResource(copy.detailRes, relayNames(warning.relays, view.health))
            else -> stringResource(copy.detailRes)
        }
    val dismissible = warning.severity != RelayWarningSeverityFfi.CRITICAL
    WhiteNoiseCallout(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag(warning.tag),
        text = detail,
        title = if (view.rechecking && warning.restsOnCheck(view.health)) previousResult(title) else title,
        icon = warning.severity.iconRes(),
        isError = warning.severity == RelayWarningSeverityFfi.CRITICAL,
        content =
            if (dismissible) {
                {
                    TextButton(
                        onClick = { view.onDismissWarning(warning) },
                        enabled = !busy,
                        modifier =
                            Modifier
                                .align(Alignment.End)
                                .testTag("${warning.tag}.dismiss")
                                .explainOnLongPress(
                                    R.string.relay_health_dismiss,
                                    R.string.explanation_relays_health_dismiss,
                                ),
                    ) { Text(stringResource(R.string.relay_health_dismiss)) }
                }
            } else {
                null
            },
    )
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
