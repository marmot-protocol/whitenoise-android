@file:Suppress("FunctionNaming", "MatchingDeclarationName") // PascalCase composables, file named for its section.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayWarningFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** A warning's title and its detail, which names the relays it is about when the kind has any. */
internal data class RelayWarningCopy(
    @param:StringRes val titleRes: Int,
    @param:StringRes val detailRes: Int,
    val namesRelays: Boolean,
)

/** The copy for [this] warning, differentiating tiered warning kinds by severity. */
internal fun AccountRelayWarningFfi.warningCopy(): RelayWarningCopy = kind.copy(severity)

/**
 * The copy for each warning MDK raises about the account's relay lists. Tiered kinds use distinct warning and
 * notice copy so two consecutive cards never repeat the same heading.
 */
@Suppress("CyclomaticComplexMethod") // One branch per MDK warning kind keeps the mapping exhaustive.
internal fun RelayWarningKindFfi.copy(
    severity: RelayWarningSeverityFfi = RelayWarningSeverityFfi.WARNING,
): RelayWarningCopy =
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
        RelayWarningKindFfi.TOO_MANY_INBOX_RELAYS ->
            RelayWarningCopy(R.string.relay_health_many_inbox_title, R.string.relay_health_many_inbox_detail, false)
        RelayWarningKindFfi.TOO_MANY_RELAYS ->
            RelayWarningCopy(R.string.relay_health_many_title, R.string.relay_health_many_detail, false)
        RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE ->
            RelayWarningCopy(R.string.relay_health_offline_title, R.string.relay_health_offline_detail, true)
        RelayWarningKindFfi.ALL_INBOX_RELAYS_UNREACHABLE ->
            RelayWarningCopy(R.string.relay_health_unreachable_title, R.string.relay_health_all_offline_detail, true)
        RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE ->
            RelayWarningCopy(
                R.string.relay_health_posting_offline_title,
                R.string.relay_health_posting_offline_detail,
                true,
            )
        RelayWarningKindFfi.NIP65_RELAYS_NOT_ALLOWED ->
            RelayWarningCopy(
                R.string.relay_health_posting_not_allowed_title,
                R.string.relay_health_posting_not_allowed_detail,
                true,
            )
        RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL ->
            if (severity == RelayWarningSeverityFfi.NOTICE) {
                RelayWarningCopy(
                    R.string.relay_health_size_limit_notice_title,
                    R.string.relay_health_size_limit_notice_detail,
                    true,
                )
            } else {
                RelayWarningCopy(
                    R.string.relay_health_size_limit_title,
                    R.string.relay_health_size_limit_detail,
                    true,
                )
            }
        RelayWarningKindFfi.INBOX_RELAY_RESTRICTS_SENDERS ->
            RelayWarningCopy(R.string.relay_health_restricts_title, R.string.relay_health_restricts_detail, true)
        RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW ->
            if (severity == RelayWarningSeverityFfi.NOTICE) {
                RelayWarningCopy(
                    R.string.relay_health_pow_notice_title,
                    R.string.relay_health_pow_notice_detail,
                    true,
                )
            } else {
                RelayWarningCopy(R.string.relay_health_pow_title, R.string.relay_health_pow_detail, true)
            }
    }

/**
 * The most severe confirmed warning the person has not dismissed, kept visible during a recheck that may end without
 * a new event.
 */
@StringRes
internal fun AccountRelayHealthFfi.inboxWarningTitleRes(): Int? =
    (
        activeWarnings.firstOrNull { it.severity == RelayWarningSeverityFfi.CRITICAL }
            ?: activeWarnings.firstOrNull { it.severity == RelayWarningSeverityFfi.WARNING }
    )?.warningCopy()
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
 * Invitation delivery, leading Relays: MDK's inbox warnings the person has not dismissed, most severe first, then Fix
 * setup. Warnings about the account's relays as a whole lead Account relays instead. Check inbox relays follows, with
 * or without warnings. While a check runs, a warning that depends on what an earlier check found is marked as the
 * previous result. A repair edits the lists, so it waits for [listsLoaded]; the check only reads. Show dismissed
 * warnings closes the actions while any warning is dismissed.
 */
internal fun LazyListScope.relayHealthSection(
    view: RelayHealthView,
    busy: Boolean,
    listsLoaded: Boolean,
) {
    val delivery = view.health.activeWarnings.filterNot { it.isAccountWide }
    val repairEnabled = !busy && listsLoaded
    val hasCritical = delivery.any { it.severity == RelayWarningSeverityFfi.CRITICAL }
    val inlineRepair = !hasCritical && delivery.size > 1 && view.repair == RelayRepairModeFfi.APPLICABLE
    item(key = RELAY_HEALTH_SECTION_TAG) { SettingsSection(stringResource(R.string.relay_health_delivery)) }
    item(key = RELAY_HEALTH_ACTIONS_TAG) {
        Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            if (delivery.isNotEmpty()) {
                RelayWarningCalloutsContent(
                    warnings = delivery,
                    view = view,
                    busy = busy,
                    groupKey = "relay-warnings.delivery",
                    inlineRepair =
                        if (inlineRepair) {
                            { RelayRepairActionContent(view, enabled = repairEnabled, compact = true) }
                        } else {
                            null
                        },
                )
                if (!inlineRepair) RelayRepairActionContent(view, enabled = repairEnabled)
            }
            SettingsGroup(modifier = Modifier.testTag(RELAY_HEALTH_ACTIONS_TAG)) {
                relayHealthCheckRow(view, busy)
                restoreDismissedWarningsRow(view, busy)
            }
        }
    }
}

/**
 * The one action for every warning on the screen, below the first group of them: MDK's repair covers all of them, so
 * no warning needs a button of its own. When MDK leaves the decision to the person, a text says what to do instead, and
 * when its repair would cost working posting relays, a text says why there is no button.
 */
internal fun LazyListScope.relayRepairAction(
    view: RelayHealthView,
    enabled: Boolean,
) {
    when (view.repair) {
        RelayRepairModeFfi.APPLICABLE -> item(key = RELAY_REPAIR_TAG) { RelayRepairActionContent(view, enabled) }
        RelayRepairModeFfi.MANUAL_REVIEW ->
            item(key = RELAY_REPAIR_MANUAL_TAG) { RelayRepairActionContent(view, enabled) }
        RelayRepairModeFfi.NO_CHANGES, null ->
            if (view.repairHeldBack) {
                item(key = RELAY_REPAIR_HELD_BACK_TAG) { RelayRepairActionContent(view, enabled) }
            }
    }
}

/** Renders the single Fix setup button or repair explanation for the active relay warnings. */
@Composable
private fun RelayRepairActionContent(
    view: RelayHealthView,
    enabled: Boolean,
    compact: Boolean = false,
) {
    when (view.repair) {
        RelayRepairModeFfi.APPLICABLE ->
            if (compact) {
                TextButton(
                    onClick = view.onFixSetup,
                    contentPadding = PaddingValues(horizontal = Dimens.spaceSm, vertical = Dimens.spaceXs),
                    modifier =
                        Modifier
                            .testTag(RELAY_REPAIR_TAG)
                            .explainOnLongPress(
                                R.string.relay_repair_action,
                                R.string.explanation_relays_health_repair,
                            ),
                    enabled = enabled,
                ) { Text(stringResource(R.string.relay_repair_action)) }
            } else {
                WhiteNoiseButton(
                    onClick = view.onFixSetup,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                            .testTag(RELAY_REPAIR_TAG)
                            .explainOnLongPress(
                                R.string.relay_repair_action,
                                R.string.explanation_relays_health_repair,
                            ),
                    enabled = enabled,
                ) { Text(stringResource(R.string.relay_repair_action)) }
            }
        RelayRepairModeFfi.MANUAL_REVIEW ->
            SettingsExplainer(
                stringResource(R.string.relay_repair_manual),
                modifier = Modifier.testTag(RELAY_REPAIR_MANUAL_TAG),
            )
        RelayRepairModeFfi.NO_CHANGES, null ->
            if (view.repairHeldBack) {
                SettingsExplainer(
                    stringResource(R.string.relay_repair_held_back),
                    modifier = Modifier.testTag(RELAY_REPAIR_HELD_BACK_TAG),
                )
            }
    }
}

internal const val RELAY_REPAIR_TAG = "relay-health.fix-setup"
internal const val RELAY_REPAIR_MANUAL_TAG = "relay-health.manual-review"
internal const val RELAY_REPAIR_HELD_BACK_TAG = "relay-health.held-back"
internal const val RELAY_HEALTH_SECTION_TAG = "relay-health.section"
internal const val RELAY_HEALTH_ACTIONS_TAG = "relay-health.actions"

/**
 * The test tag and list key of a warning. MDK raises a tiered kind once per severity when its relays fall into both
 * tiers, so those keys carry the severity and stay unique.
 */
internal val AccountRelayWarningFfi.tag: String
    get() =
        "relay-warning.${kind.name}" + if (kind in TIERED_WARNING_KINDS) ".${severity.name}" else ""

/** Warning kinds MDK can raise twice in one health snapshot, once for each severity tier. */
private val TIERED_WARNING_KINDS =
    setOf(RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL, RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW)

/**
 * Whether the warning rests on what an earlier inbox check found about its relays, so a running check may change it.
 * An empty list, a relay this device refuses, list sizes, what relays advertise, and relays no check has answered for
 * yet do not.
 */
internal fun AccountRelayWarningFfi.restsOnCheck(health: AccountRelayHealthFfi): Boolean =
    kind !in CHECK_INDEPENDENT_WARNING_KINDS && relays.any { health.rowFor(it)?.checkedAtUnix != null }

/** Warning kinds MDK derives from the lists, the policy or relay capabilities, never from an inbox check. */
private val CHECK_INDEPENDENT_WARNING_KINDS =
    setOf(
        RelayWarningKindFfi.INBOX_LIST_EMPTY,
        RelayWarningKindFfi.INBOX_RELAYS_NOT_ALLOWED,
        RelayWarningKindFfi.NIP65_RELAYS_NOT_ALLOWED,
        RelayWarningKindFfi.TOO_MANY_INBOX_RELAYS,
        RelayWarningKindFfi.TOO_MANY_RELAYS,
        RelayWarningKindFfi.RELAY_EVENT_LIMIT_TOO_SMALL,
        RelayWarningKindFfi.INBOX_RELAY_RESTRICTS_SENDERS,
        RelayWarningKindFfi.RELAY_REQUIRES_HIGH_POW,
    )

/** Error for critical, warning for warning, information for a notice. */
@DrawableRes
internal fun RelayWarningSeverityFfi.iconRes(): Int =
    when (this) {
        RelayWarningSeverityFfi.CRITICAL -> R.drawable.ic_error
        RelayWarningSeverityFfi.WARNING -> R.drawable.ic_warning
        RelayWarningSeverityFfi.NOTICE -> R.drawable.ic_info
    }

/** A relay URL as the list rows name it, without its scheme. */
internal fun relayName(url: String): String = AccountRelay(url, emptySet()).name
