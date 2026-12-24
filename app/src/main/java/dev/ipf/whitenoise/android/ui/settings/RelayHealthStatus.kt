@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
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
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import java.time.format.FormatStyle

internal const val RELAY_HEALTH_CHECK_TAG = "relays.health.check"

/**
 * The short status after a relay's address. A relay this device refuses says only that, unless [addressNoted]
 * because the summary already flags its address. Otherwise its connection state, then, for a relay in the inbox
 * list, the inbox check's progress or verdict. A relay outside that list is not an inbox, whatever state MDK reports
 * for it, so its row agrees with its page's Not in your inbox list.
 */
internal fun RelayHealthRowFfi.statusLines(addressNoted: Boolean = false): List<Int> =
    if (state == RelayHealthStateFfi.NOT_ALLOWED) {
        when {
            fault == RelayHealthFaultFfi.RETIRED -> listOf(R.string.relay_health_retired)
            addressNoted -> emptyList()
            else -> listOf(R.string.relay_health_not_used)
        }
    } else {
        val inbox = if (checking) R.string.relay_health_checking else verdictRes(state)
        listOfNotNull(livenessRes(liveness), inbox.takeIf { inInboxList })
    }

/** Whether the relay is in the account's inbox list, the only list the inbox check speaks for. */
internal val RelayHealthRowFfi.inInboxList: Boolean
    get() = RelayRoleFfi.INBOX in roles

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

/** Check inbox relays, with its progress and the previous answer, its failure, or when the last check answered. */
internal fun SettingsGroupScope.relayHealthCheckRow(
    view: RelayHealthView,
    busy: Boolean,
) {
    row("check") { context ->
        val lastChecked =
            view.health.rows
                .mapNotNull { it.checkedAtUnix }
                .maxOrNull()
        val checking = stringResource(R.string.relay_health_checking)
        val answered = lastChecked?.let { stringResource(R.string.relay_health_checked_at, checkedAt(it)) }
        SettingsAction(
            context = context,
            title = stringResource(R.string.relay_health_check),
            onClick = view.onCheck,
            modifier = Modifier.testTag(RELAY_HEALTH_CHECK_TAG),
            explanation = stringResource(R.string.explanation_relays_health_check),
            subtitle =
                when {
                    view.checking && answered != null -> checking + "\n" + previousResult(answered)
                    view.checking -> checking
                    view.checkFailed -> stringResource(R.string.relay_health_check_failed)
                    answered != null -> answered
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

/**
 * The connection row: for a relay this device refuses, that policy and its reason; otherwise the connection state
 * MDK reports, or Unknown.
 */
internal fun RelayHealthRowFfi.connectionLines(): List<RelayStatusText> =
    if (state == RelayHealthStateFfi.NOT_ALLOWED) {
        val policy =
            if (fault == RelayHealthFaultFfi.RETIRED) R.string.relay_health_retired else R.string.relay_health_not_used
        listOfNotNull(RelayStatusText(policy), fault?.let { RelayStatusText(it.reasonRes()) })
    } else {
        listOf(RelayStatusText(livenessRes(liveness) ?: R.string.relay_health_connection_unknown))
    }

/**
 * The invitation delivery row, separate from the connection: whether the last inbox check found the relay delivers
 * the account's invitations, why not, and when it asked. While a check runs, what it found before is marked as the
 * previous result. A relay outside the inbox list is not checked, and one this device refuses never delivers here.
 */
internal fun RelayHealthRowFfi.deliveryLines(): List<RelayStatusText> {
    if (!inInboxList) return listOf(RelayStatusText(R.string.relay_health_delivery_not_inbox))
    val verdict =
        when (state) {
            RelayHealthStateFfi.NOT_ALLOWED -> R.string.relay_health_delivery_not_allowed
            else -> verdictRes(state)
        }
    val reason = fault?.takeIf { state != RelayHealthStateFfi.NOT_ALLOWED }?.reasonRes()
    // Device policy is not a check result, so only what an earlier check found is marked while a new one runs.
    val previous = checking && state != RelayHealthStateFfi.NOT_ALLOWED
    val result =
        listOfNotNull(
            verdict?.let { RelayStatusText(it, previous = previous) },
            reason?.let { RelayStatusText(it, previous = previous) },
            checkedAtUnix?.let { RelayStatusText(R.string.relay_health_checked_at, previous, checkedAt = it) },
        )
    return when {
        checking -> listOf(RelayStatusText(R.string.relay_health_checking)) + result
        result.isEmpty() -> listOf(RelayStatusText(R.string.relay_health_not_checked))
        else -> result
    }
}

/** One line of a relay's status: a string, optionally with a check time, optionally marked as the previous result. */
internal data class RelayStatusText(
    @param:StringRes val res: Int,
    val previous: Boolean = false,
    val checkedAt: ULong? = null,
)

/** A relay page's status as two rows, so a relay that connects but refuses invitations reads as exactly that. */
internal fun SettingsGroupScope.relayHealthStatusRows(health: RelayHealthRowFfi) {
    row("connection") { context ->
        SettingsValue(
            context = context,
            title = stringResource(R.string.relay_health_connection),
            value = statusText(health.connectionLines()),
            modifier = Modifier.testTag("relay.details.connection"),
            explanation = stringResource(R.string.explanation_relays_health_connection),
            leading = { SettingsLeadingIcon(R.drawable.ic_cable) },
        )
    }
    row("delivery") { context ->
        SettingsValue(
            context = context,
            title = stringResource(R.string.relay_health_delivery),
            value = statusText(health.deliveryLines()),
            modifier = Modifier.testTag("relay.details.delivery"),
            explanation = stringResource(R.string.explanation_relays_health_delivery),
            leading = { SettingsLeadingIcon(R.drawable.ic_inbox) },
        )
    }
}

/** The status lines as text, one per line. */
@Composable
private fun statusText(lines: List<RelayStatusText>): String =
    lines
        .map { line ->
            val text = line.checkedAt?.let { stringResource(line.res, checkedAt(it)) } ?: stringResource(line.res)
            if (line.previous) previousResult(text) else text
        }.joinToString("\n")

/** [text] marked as what an earlier check found, shown while a new one runs. */
@Composable
internal fun previousResult(text: String): String = stringResource(R.string.relay_health_previous_result, text)

/** When a check answered, as a local medium date and short time. */
internal fun checkedAt(epochSeconds: ULong): String =
    IdentityFormatter.dateTime(
        epochSeconds,
        dateStyle = FormatStyle.MEDIUM,
        timeStyle = FormatStyle.SHORT,
    )
