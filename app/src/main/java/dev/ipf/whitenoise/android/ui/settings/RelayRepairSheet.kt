package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.RelayRepairEntryFfi
import dev.ipf.marmotkit.RelayRepairProposalFfi
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.failureDetail
import dev.ipf.whitenoise.android.state.privacySafeErrorPresentation
import dev.ipf.whitenoise.android.ui.common.ErrorCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Shows the preview while [repair] has one open, and lets go of it when the screen or its account goes away. */
@Composable
internal fun RelayRepairFlow(
    repair: RelayRepairState,
    busy: Boolean,
    ownerKey: Any?,
    onConfirm: (proposal: RelayRepairProposalFfi, finish: () -> Unit) -> Unit,
) {
    DisposableEffect(repair) { onDispose(repair::close) }
    repair.preview?.let { preview ->
        RelayRepairSheet(preview, busy, onConfirm, onDismiss = repair::close, ownerKey = ownerKey)
    }
}

/**
 * MDK's proposed repair before anything is published: the relays it removes, adds and keeps, each with its lists and
 * the reason. One button publishes all of it. After an attempt that did not finish, the notice leads the new proposal
 * and the button retries; with nothing left to propose, it closes the sheet. An unread proposal stays behind Review
 * changes, and the button waits for that, so a second tap on it can't publish what nobody has read.
 */
@Composable
internal fun RelayRepairSheet(
    preview: RelayRepairPreview,
    busy: Boolean,
    onConfirm: (proposal: RelayRepairProposalFfi, finish: () -> Unit) -> Unit,
    onDismiss: () -> Unit,
    ownerKey: Any? = Unit,
) {
    WhiteNoiseTerminalBottomSheet(onDismiss = onDismiss, ownerKey = ownerKey, lockWhileClosing = true) { terminal ->
        val close = { terminal.close(onDismiss) }
        val proposal = preview.proposal
        var reviewed by remember(preview) { mutableStateOf(!preview.unread) }
        val scroll = rememberScrollState()
        // A new notice and proposal start at the top, wherever the last ones were scrolled to.
        LaunchedEffect(preview) { scroll.scrollTo(0) }
        Column(Modifier.fillMaxWidth()) {
            WhiteNoiseSheetHeader(title = stringResource(R.string.relay_repair_action), onClose = close)
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .fadingVerticalScroll(scroll)
                    .testTag("relay.repair.preview"),
            ) {
                preview.problem?.let { RelayRepairNoticeCallout(it) }
                if (reviewed) proposal?.let { RelayRepairChanges(it) } else ReviewChangesButton { reviewed = true }
            }
            SettingsBottomAction(color = MaterialTheme.colorScheme.surfaceContainerLow, elevated = false) {
                WhiteNoiseButton(
                    onClick = { proposal?.let { onConfirm(it, close) } ?: close() },
                    modifier = Modifier.fillMaxWidth().testTag("relay.repair.confirm"),
                    enabled = reviewed && !busy && terminal.acceptsInput,
                    loading = busy,
                    loadingLabel = stringResource(R.string.relay_list_publishing),
                ) { Text(stringResource(confirmLabelRes(preview))) }
            }
        }
    }
}

/** Unread changes are new to the person, so they are published rather than retried. */
@StringRes
private fun confirmLabelRes(preview: RelayRepairPreview): Int =
    when {
        preview.proposal == null -> R.string.close
        preview.problem == null || preview.unread -> R.string.relay_repair_publish
        else -> R.string.retry
    }

/** Opens the changes that replaced the ones the person confirmed. */
@Composable
private fun ReviewChangesButton(onClick: () -> Unit) {
    WhiteNoiseOutlinedButton(
        onClick = onClick,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Related)
                .testTag("relay.repair.review"),
    ) { Text(stringResource(R.string.setup_review_changes)) }
}

/**
 * What the last attempt did, above the proposal that replaced it. A failure says what its error means for the person
 * and offers its report to copy, like the usual failure message.
 */
@Composable
private fun RelayRepairNoticeCallout(problem: RelayRepairProblem) {
    val notice = problem.notice
    val modifier =
        Modifier
            .fillMaxWidth()
            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
            .testTag("relay.repair.notice.${notice.name}")
            .semantics { liveRegion = LiveRegionMode.Polite }
    val title = stringResource(notice.titleRes)
    if (notice == RelayRepairNotice.Stale) {
        val text = stringResource(notice.detailRes)
        WhiteNoiseCallout(modifier = modifier, text = text, title = title, icon = R.drawable.ic_warning)
    } else {
        val detail = AppText.Resource(notice.detailRes)
        val failure =
            remember(problem) {
                problem.error?.let {
                    privacySafeErrorPresentation(RELAY_REPAIR_OPERATION, it, failureDetail(it, detail))
                }
            }
        val message = (failure?.message ?: detail).resolve(LocalContext.current)
        ErrorCallout(message = message, report = failure?.report, modifier = modifier, title = title)
    }
}

/** Removals first, because they are what a person may want to stop. */
@Composable
private fun RelayRepairChanges(proposal: RelayRepairProposalFfi) {
    val shared =
        (proposal.removing + proposal.adding + proposal.retaining)
            .distinctBy { it.url }
            .map { AccountRelay(it.url, emptySet()) }
            .sharedNames()
    val split = proposal.splitPostingRelays
    RelayRepairGroup("remove", R.string.relay_repair_removing, R.drawable.ic_remove, proposal.removing, shared, split)
    RelayRepairGroup("add", R.string.relay_repair_adding, R.drawable.ic_add, proposal.adding, shared, split)
    RelayRepairGroup("keep", R.string.relay_repair_keeping, R.drawable.ic_dns, proposal.retaining, shared, split)
}

/** The relays whose Where I post roles are in more than one group, such as one kept for reading that gains writing. */
private val RelayRepairProposalFfi.splitPostingRelays: Set<String>
    get() =
        listOf(removing, adding, retaining)
            .flatMap { entries -> entries.filter { RelayListKind.Nip65 in it.lists }.map { it.url }.distinct() }
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys

/**
 * One kind of change, with a row per relay: its name, the lists it is about and why. A relay in [split] also names the
 * Where I post role this change is about. Empty kinds are left out.
 */
@Composable
private fun RelayRepairGroup(
    tag: String,
    @StringRes titleRes: Int,
    iconRes: Int,
    entries: List<RelayRepairEntryFfi>,
    sharedNames: Set<String>,
    split: Set<String>,
) {
    if (entries.isEmpty()) return
    SettingsSection(stringResource(titleRes))
    SettingsGroup(modifier = Modifier.testTag("relay.repair.$tag")) {
        entries.forEach { entry ->
            row(entry.url) { context ->
                SettingsValue(
                    context = context,
                    title = relayName(entry.url).takeUnless { it.lowercase() in sharedNames } ?: entry.url,
                    value = entry.lists.map { listLabel(entry, it, entry.url in split) }.joinToString(" · "),
                    modifier = Modifier.testTag("relay.repair.$tag.${entry.url}"),
                    supporting = entry.reason?.let { stringResource(it.textRes) },
                    leading = { SettingsLeadingIcon(iconRes) },
                )
            }
        }
    }
}

/** The name of [list], with the roles [entry] has in it when [withRoles] and the list is Where I post. */
@Composable
private fun listLabel(
    entry: RelayRepairEntryFfi,
    list: RelayListKind,
    withRoles: Boolean,
): String {
    val label = stringResource(list.repairLabelRes)
    if (!withRoles || list != RelayListKind.Nip65) return label
    val role =
        when {
            !entry.roles.contains(RelayRoleFfi.WRITE) -> R.string.setup_review_role_read
            !entry.roles.contains(RelayRoleFfi.READ) -> R.string.setup_review_role_write
            else -> R.string.setup_review_role_both
        }
    return "$label (${stringResource(role)})"
}

/** Compact list badges matching Relay details and Add relay ("Inbox" / "Profile"). */
private val RelayListKind.repairLabelRes: Int
    @StringRes
    get() =
        when (this) {
            RelayListKind.Inbox -> R.string.relay_role_inbox
            RelayListKind.Nip65 -> R.string.profile
        }

/** MDK's reason for a change, worded without its thresholds. */
internal val RelayRepairReasonFfi.textRes: Int
    @StringRes
    get() =
        when (this) {
            RelayRepairReasonFfi.RETIRED -> R.string.relay_health_fault_retired
            RelayRepairReasonFfi.INVALID -> R.string.relay_health_fault_invalid
            RelayRepairReasonFfi.UNSAFE -> R.string.relay_health_fault_unsafe
            RelayRepairReasonFfi.FAILING -> R.string.relay_repair_reason_failing
            RelayRepairReasonFfi.PERSISTENTLY_UNREACHABLE -> R.string.relay_repair_reason_unreachable
            RelayRepairReasonFfi.EVENT_LIMIT_TOO_SMALL -> R.string.relay_repair_reason_event_limit
            RelayRepairReasonFfi.RESTRICTS_SENDERS -> R.string.relay_repair_reason_restricts
            RelayRepairReasonFfi.REQUIRES_HIGH_POW -> R.string.relay_repair_reason_pow
            RelayRepairReasonFfi.EXCESS_COUNT -> R.string.relay_repair_reason_excess
            RelayRepairReasonFfi.RESTORES_MINIMUM_REDUNDANCY -> R.string.relay_repair_reason_redundancy
        }
