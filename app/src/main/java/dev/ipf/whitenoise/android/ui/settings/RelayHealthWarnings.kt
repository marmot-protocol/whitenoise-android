@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R

/** A warning's title and its detail, which names the relays it is about when the kind has any. */
private data class RelayWarningCopy(
    @param:StringRes val titleRes: Int,
    @param:StringRes val detailRes: Int,
    val namesRelays: Boolean,
)

/** The copy for each warning MDK raises about the inbox list. */
private fun RelayWarningKindFfi.copy(): RelayWarningCopy =
    when (this) {
        RelayWarningKindFfi.INBOX_LIST_EMPTY ->
            RelayWarningCopy(R.string.relay_health_unreachable_title, R.string.relay_health_inbox_empty_detail, false)
        RelayWarningKindFfi.NO_ALLOWED_INBOX_RELAY ->
            RelayWarningCopy(R.string.relay_health_unreachable_title, R.string.relay_health_no_allowed_detail, false)
        RelayWarningKindFfi.INBOX_RELAYS_NOT_ALLOWED ->
            RelayWarningCopy(R.string.relay_health_not_allowed_title, R.string.relay_health_not_allowed_detail, true)
        RelayWarningKindFfi.INBOX_RELAY_FAILING ->
            RelayWarningCopy(R.string.relay_health_failing_title, R.string.relay_health_failing_detail, true)
        RelayWarningKindFfi.SINGLE_INBOX_RELAY ->
            RelayWarningCopy(R.string.relay_health_single_title, R.string.relay_health_single_detail, true)
    }

/**
 * The one repair a warning offers. MDK lists its repairs in order and, when it lists both, asks for one list edit,
 * because removing every entry first would empty the list. Adding first never empties it, and the warning MDK
 * raises after the addition offers the removal on its own.
 */
internal fun AccountRelayWarningFfi.offeredRepair(): RelayRepairActionFfi? =
    RelayRepairActionFfi.ADD_INBOX_RELAY.takeIf { it in actions } ?: actions.firstOrNull()

/** The warnings MDK raises about the inbox list, most severe first, each with the repair it offers. */
internal fun LazyListScope.relayHealthWarnings(
    view: RelayHealthView,
    busy: Boolean,
) {
    view.health.warnings.forEach { warning ->
        val key = "relay-warning.${warning.kind.name}"
        item(key = key) {
            val copy = warning.kind.copy()
            val names = warning.relays.joinToString { relayName(it) }
            SettingsCallout(
                text = if (copy.namesRelays) stringResource(copy.detailRes, names) else stringResource(copy.detailRes),
                modifier = Modifier.testTag(key),
                title = stringResource(copy.titleRes),
                isError = warning.severity == RelayWarningSeverityFfi.CRITICAL,
                icon = warning.severity.iconRes(),
            )
        }
        val repair = warning.offeredRepair() ?: return@forEach
        item(key = "$key.repair") {
            SettingsGroup {
                row("repair") { context ->
                    SettingsAction(
                        context = context,
                        title = stringResource(repair.titleRes()),
                        onClick = {
                            when (repair) {
                                RelayRepairActionFfi.ADD_INBOX_RELAY -> view.onAddInbox()
                                RelayRepairActionFfi.REMOVE_INBOX_RELAY -> view.onRemoveInbox(warning.relays)
                            }
                        },
                        modifier = Modifier.testTag("$key.repair"),
                        explanation = stringResource(R.string.explanation_relays_health_repair),
                        enabled = !busy,
                        leading = { SettingsLeadingIcon(repair.iconRes()) },
                    )
                }
            }
        }
    }
}

/** Error for critical, warning for warning, information for a notice. */
@DrawableRes
private fun RelayWarningSeverityFfi.iconRes(): Int =
    when (this) {
        RelayWarningSeverityFfi.CRITICAL -> R.drawable.ic_error
        RelayWarningSeverityFfi.WARNING -> R.drawable.ic_warning
        RelayWarningSeverityFfi.NOTICE -> R.drawable.ic_info
    }

/** The label of the row that makes this repair. */
@StringRes
private fun RelayRepairActionFfi.titleRes(): Int =
    when (this) {
        RelayRepairActionFfi.ADD_INBOX_RELAY -> R.string.relay_health_add_inbox
        RelayRepairActionFfi.REMOVE_INBOX_RELAY -> R.string.relay_health_remove_inbox
    }

/** Add or remove, matching the repair. */
@DrawableRes
private fun RelayRepairActionFfi.iconRes(): Int =
    when (this) {
        RelayRepairActionFfi.ADD_INBOX_RELAY -> R.drawable.ic_add
        RelayRepairActionFfi.REMOVE_INBOX_RELAY -> R.drawable.ic_remove
    }

/** A relay URL as the list rows name it, without its scheme. */
internal fun relayName(url: String): String = AccountRelay(url, emptySet()).name
