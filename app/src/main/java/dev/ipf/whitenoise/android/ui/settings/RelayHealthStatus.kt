@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.RelayHealthFaultFfi
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import java.time.format.FormatStyle

internal const val RELAY_HEALTH_CHECK_TAG = "relays.health.check"

/**
 * The short status after a relay's address. A relay this device refuses says only that, unless [addressNoted]
 * because the summary already flags its address. Otherwise its connection state, then the inbox check's verdict.
 */
internal fun RelayHealthRowFfi.statusLines(addressNoted: Boolean = false): List<Int> =
    if (state == RelayHealthStateFfi.NOT_ALLOWED) {
        when {
            fault == RelayHealthFaultFfi.RETIRED -> listOf(R.string.relay_health_retired)
            addressNoted -> emptyList()
            else -> listOf(R.string.relay_health_not_used)
        }
    } else {
        listOfNotNull(livenessRes(liveness), if (checking) R.string.relay_health_checking else verdictRes(state))
    }

/** The connection state MDK reports, or null when it knows none. */
@StringRes
private fun livenessRes(liveness: RelayStatusFfi): Int? =
    when (liveness) {
        RelayStatusFfi.CONNECTED -> R.string.relay_health_connected
        RelayStatusFfi.CONNECTING -> R.string.relay_health_connecting
        RelayStatusFfi.OFFLINE -> R.string.relay_health_offline
        RelayStatusFfi.UNKNOWN -> null
    }

/** The inbox check's verdict, or null when no check has decided one. */
@StringRes
private fun verdictRes(state: RelayHealthStateFfi): Int? =
    when (state) {
        RelayHealthStateFfi.HEALTHY -> R.string.relay_health_inbox_verified
        RelayHealthStateFfi.SUSPECTED -> R.string.relay_health_inbox_unverified
        RelayHealthStateFfi.FAILING -> R.string.relay_health_inbox_refused
        RelayHealthStateFfi.UNCHECKED, RelayHealthStateFfi.NOT_ALLOWED -> null
    }

/** Why MDK refuses, failed or could not verify a relay, in a sentence. */
@StringRes
internal fun RelayHealthFaultFfi.reasonRes(): Int =
    when (this) {
        RelayHealthFaultFfi.RETIRED -> R.string.relay_health_fault_retired
        RelayHealthFaultFfi.INVALID -> R.string.relay_health_fault_invalid
        RelayHealthFaultFfi.UNSAFE -> R.string.relay_health_fault_unsafe
        RelayHealthFaultFfi.AUTHENTICATION_REQUIRED -> R.string.relay_health_fault_authentication
        RelayHealthFaultFfi.PAYMENT_REQUIRED -> R.string.relay_health_fault_payment
        RelayHealthFaultFfi.RESTRICTED -> R.string.relay_health_fault_restricted
        RelayHealthFaultFfi.UNREACHABLE -> R.string.relay_health_fault_unreachable
        RelayHealthFaultFfi.TIMED_OUT -> R.string.relay_health_fault_timed_out
        RelayHealthFaultFfi.UNEXPLAINED -> R.string.relay_health_fault_unexplained
    }

/** Check inbox relays, with its progress, its failure, or when the last check answered. */
internal fun SettingsGroupScope.relayHealthCheckRow(
    view: RelayHealthView,
    busy: Boolean,
) {
    row("check") { context ->
        val lastChecked =
            view.health.rows
                .mapNotNull { it.checkedAtUnix }
                .maxOrNull()
        SettingsAction(
            context = context,
            title = stringResource(R.string.relay_health_check),
            onClick = view.onCheck,
            modifier = Modifier.testTag(RELAY_HEALTH_CHECK_TAG),
            explanation = stringResource(R.string.explanation_relays_health_check),
            subtitle =
                when {
                    view.checking -> stringResource(R.string.relay_health_checking)
                    view.checkFailed -> stringResource(R.string.relay_health_check_failed)
                    lastChecked != null -> stringResource(R.string.relay_health_checked_at, checkedAt(lastChecked))
                    else -> stringResource(R.string.relay_health_check_help)
                },
            enabled = !busy && !view.checking,
            leading = {
                if (view.checking) {
                    CircularProgressIndicator(
                        Modifier.size(RelayProgressSize).clearAndSetSemantics {},
                        strokeWidth = 2.dp,
                    )
                } else {
                    SettingsLeadingIcon(R.drawable.ic_search)
                }
            },
        )
    }
}

/** A relay page's status: connection and inbox verdict, why MDK judged it so, and when it last checked. */
internal fun SettingsGroupScope.relayHealthStatusRow(health: RelayHealthRowFfi) {
    row("status") { context ->
        val lines =
            buildList {
                health.statusLines().forEach { add(stringResource(it)) }
                health.fault?.let { add(stringResource(it.reasonRes())) }
                health.checkedAtUnix?.let { add(stringResource(R.string.relay_health_checked_at, checkedAt(it))) }
            }
        SettingsValue(
            context = context,
            title = stringResource(R.string.status),
            value = lines.ifEmpty { listOf(stringResource(R.string.relay_health_not_checked)) }.joinToString("\n"),
            modifier = Modifier.testTag("relay.details.status"),
            explanation = stringResource(R.string.explanation_relays_health_status),
            leading = { SettingsLeadingIcon(R.drawable.ic_verified_filled) },
        )
    }
}

/** When a check answered, as a local medium date and short time. */
internal fun checkedAt(epochSeconds: ULong): String =
    IdentityFormatter.dateTime(
        epochSeconds,
        dateStyle = FormatStyle.MEDIUM,
        timeStyle = FormatStyle.SHORT,
    )
