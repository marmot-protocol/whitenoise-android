@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.RelayRepairActionFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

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

/** The most severe confirmed warning, kept visible during a recheck that may end without a new event. */
@StringRes
internal fun AccountRelayHealthFfi.inboxWarningTitleRes(): Int? =
    (
        warnings.firstOrNull { it.severity == RelayWarningSeverityFfi.CRITICAL }
            ?: warnings.firstOrNull { it.severity == RelayWarningSeverityFfi.WARNING }
    )?.kind
        ?.copy()
        ?.titleRes

/**
 * Opens relay settings. A current inbox warning adds only a warning triangle before the chevron, named by
 * [relayWarning] for screen readers; the Relays screen shows the warning itself and its repair.
 */
internal fun SettingsGroupScope.accountRelaysRow(
    relayWarning: String?,
    onOpenRelays: () -> Unit,
) {
    row("relays") { context ->
        SettingsLink(
            context = context,
            title = stringResource(R.string.relays),
            routeKey = SettingsDetail.Relays,
            explanation = stringResource(R.string.explanation_settings_relays),
            onClick = onOpenRelays,
            leading = { SettingsLeadingIcon(R.drawable.ic_settings_cell_tower) },
            trailing =
                relayWarning?.let { warning ->
                    {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painterResource(R.drawable.ic_warning),
                                warning,
                                Modifier.testTag("settings.relays.warning"),
                                tint = MaterialTheme.colorScheme.error,
                            )
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        }
                    }
                },
        )
    }
}

/**
 * The one repair a warning offers. MDK lists its repairs in order and, when it lists both, asks for one list edit,
 * because removing every entry first would empty the list. Adding first never empties it, and the warning MDK
 * raises after the addition offers the removal on its own.
 */
internal fun AccountRelayWarningFfi.offeredRepair(): RelayRepairActionFfi? =
    RelayRepairActionFfi.ADD_INBOX_RELAY.takeIf { it in actions } ?: actions.firstOrNull()

/**
 * Invitation delivery, leading Relays: MDK's inbox warnings, most severe first, then the actions that address them.
 * An offered addition is the primary action, named as a backup when only one inbox relay works. Each removal names
 * the relays it takes out of the inbox list. Check inbox relays follows, with or without warnings. While a check
 * runs, a warning that depends on what an earlier check found is marked as the previous result. Repairs edit the
 * lists, so they wait for [listsLoaded]; the check only reads.
 */
@Suppress("LongMethod")
internal fun LazyListScope.relayHealthSection(
    view: RelayHealthView,
    busy: Boolean,
    listsLoaded: Boolean,
) {
    val rechecking = view.checking || view.health.rows.any { it.checking }
    val repairs = view.health.warnings.mapNotNull { warning -> warning.offeredRepair()?.let { warning to it } }
    val addition = repairs.firstOrNull { (_, repair) -> repair == RelayRepairActionFfi.ADD_INBOX_RELAY }?.first
    // MDK raises the single-relay notice only while exactly one inbox relay is allowed and not failing.
    val backup =
        repairs.any { (offered, repair) ->
            offered.kind == RelayWarningKindFfi.SINGLE_INBOX_RELAY && repair == RelayRepairActionFfi.ADD_INBOX_RELAY
        }
    val removals = repairs.filter { (_, repair) -> repair == RelayRepairActionFfi.REMOVE_INBOX_RELAY }.map { it.first }
    item(key = RELAY_HEALTH_SECTION_TAG) { SettingsSection(stringResource(R.string.relay_health_delivery)) }
    view.health.warnings.forEach { warning ->
        val key = warning.tag()
        item(key = key) {
            val copy = warning.kind.copy()
            val names = relayNames(warning.relays, view.health)
            val title = stringResource(copy.titleRes)
            SettingsCallout(
                text = if (copy.namesRelays) stringResource(copy.detailRes, names) else stringResource(copy.detailRes),
                modifier = Modifier.testTag(key),
                title = if (rechecking && warning.restsOnCheck(view.health)) previousResult(title) else title,
                isError = warning.severity == RelayWarningSeverityFfi.CRITICAL,
                icon = warning.severity.iconRes(),
            )
        }
    }
    addition?.let { warning ->
        item(key = "${warning.tag()}.repair") {
            val label = if (backup) R.string.relay_health_add_backup_inbox else R.string.relay_health_add_inbox
            WhiteNoiseButton(
                onClick = view.onAddInbox,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                        .testTag("${warning.tag()}.repair")
                        .explainOnLongPress(label, R.string.explanation_relays_health_repair),
                enabled = !busy && listsLoaded,
            ) { Text(stringResource(label)) }
        }
    }
    item(key = RELAY_HEALTH_ACTIONS_TAG) {
        SettingsGroup(modifier = Modifier.testTag(RELAY_HEALTH_ACTIONS_TAG)) {
            removals.forEach { warning ->
                row("repair.${warning.kind.name}") { context ->
                    SettingsAction(
                        context = context,
                        title = stringResource(R.string.relay_health_remove_inbox),
                        onClick = { view.onRemoveInbox(warning.relays) },
                        modifier = Modifier.testTag("${warning.tag()}.repair"),
                        subtitle = relayNames(warning.relays, view.health),
                        explanation = stringResource(R.string.explanation_relays_health_repair),
                        enabled = !busy && listsLoaded,
                        leading = { SettingsLeadingIcon(R.drawable.ic_remove) },
                    )
                }
            }
            relayHealthCheckRow(view, busy)
        }
    }
}

internal const val RELAY_HEALTH_SECTION_TAG = "relay-health.section"
internal const val RELAY_HEALTH_ACTIONS_TAG = "relay-health.actions"

/** The test tag and list key of a warning. */
private fun AccountRelayWarningFfi.tag(): String = "relay-warning.${kind.name}"

/**
 * Whether the warning rests on what an earlier inbox check found about its relays, so a running check may change it.
 * An empty list, a relay this device refuses, and relays no check has answered for yet do not.
 */
private fun AccountRelayWarningFfi.restsOnCheck(health: AccountRelayHealthFfi): Boolean =
    kind !in setOf(RelayWarningKindFfi.INBOX_LIST_EMPTY, RelayWarningKindFfi.INBOX_RELAYS_NOT_ALLOWED) &&
        relays.any { health.rowFor(it)?.checkedAtUnix != null }

/** Error for critical, warning for warning, information for a notice. */
@DrawableRes
private fun RelayWarningSeverityFfi.iconRes(): Int =
    when (this) {
        RelayWarningSeverityFfi.CRITICAL -> R.drawable.ic_error
        RelayWarningSeverityFfi.WARNING -> R.drawable.ic_warning
        RelayWarningSeverityFfi.NOTICE -> R.drawable.ic_info
    }

/** A relay URL as the list rows name it, without its scheme. */
internal fun relayName(url: String): String = AccountRelay(url, emptySet()).name
