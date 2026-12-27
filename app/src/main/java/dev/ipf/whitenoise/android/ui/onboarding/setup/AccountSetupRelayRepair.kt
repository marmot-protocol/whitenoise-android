@file:Suppress("FunctionNaming") // Compose functions use framework naming.

package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.util.JsonWriter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.OnboardingFindingFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayRemovalReasonFfi
import dev.ipf.marmotkit.OnboardingRelayRepairFfi
import dev.ipf.marmotkit.OnboardingRelayRepairModeFfi
import dev.ipf.marmotkit.OnboardingRelayTagChangeFfi
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingRelayTagRoleFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.theme.Dimens
import java.io.StringWriter

/** Grouped visible summary of one endpoint's native tag entries under the same disposition. */
private data class GroupedRelayChange(
    val disposition: OnboardingRelayTagDispositionFfi,
    val endpoint: String?,
    val roles: List<OnboardingRelayTagRoleFfi>,
    val removalReasons: List<OnboardingRelayRemovalReasonFfi>,
)

/** The approval surface shows grouped plain-English relay changes; raw tag arrays stay in Technical details. */
@Composable
internal fun SetupRelayRepairContent(
    repair: OnboardingRelayRepairFfi,
    findings: List<OnboardingFindingFfi> = emptyList(),
    suppressRetiredReason: Boolean = false,
) {
    if (repair.mode == OnboardingRelayRepairModeFfi.MANUAL_REVIEW) {
        Text(stringResource(R.string.setup_repair_manual))
    }
    groupRelayChanges(repair.changes.filter { it.disposition != OnboardingRelayTagDispositionFfi.RETAINED })
        .forEach { SetupRelayChange(it, findings, suppressRetiredReason) }
}

/** Unchanged relays rendered in plain English; retained opaque metadata stays behind Technical details. */
@Composable
internal fun SetupRelayUnchangedRows(
    repair: OnboardingRelayRepairFfi,
    findings: List<OnboardingFindingFfi> = emptyList(),
) {
    val retained = repair.changes.filter { it.disposition == OnboardingRelayTagDispositionFfi.RETAINED }
    val (endpointRows, opaqueRows) = retained.partition { it.endpoint != null }
    if (endpointRows.isNotEmpty() || opaqueRows.isNotEmpty()) {
        Text(stringResource(R.string.setup_unchanged_relays), style = MaterialTheme.typography.titleMedium)
        groupRelayChanges(endpointRows).forEach { SetupRelayChange(it, findings) }
        if (opaqueRows.isNotEmpty()) {
            Text(
                pluralStringResource(R.plurals.setup_preserved_extra_details, opaqueRows.size, opaqueRows.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Keeps raw account keys, full relay URLs, check-provenance triples from all setup steps, and raw JSON tag payloads
 * collapsed until the user explicitly expands Technical details.
 */
@Composable
internal fun SetupTechnicalDetailsExpander(
    accountLabel: String,
    repair: OnboardingRelayRepairFfi?,
    snapshot: OnboardingSnapshotFfi,
    currentStep: OnboardingStepFfi? = null,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val stateLabel =
        stringResource(
            if (expanded) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed,
        )
    TextButton(
        onClick = { expanded = !expanded },
        contentPadding =
            PaddingValues(start = 0.dp, top = Dimens.spaceSm, end = Dimens.spaceMd, bottom = Dimens.spaceSm),
        modifier = Modifier.testTag("setup.repair.technical").semantics { stateDescription = stateLabel },
    ) {
        Text(stringResource(R.string.setup_technical_details))
        Spacer(Modifier.width(Dimens.spaceXs))
        Icon(
            painterResource(R.drawable.ic_expand_more),
            contentDescription = null,
            modifier = Modifier.size(18.dp).rotate(if (expanded) SETUP_CHEVRON_EXPANDED_DEGREES else 0f),
        )
    }
    if (!expanded) return
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
        if (accountLabel.isNotBlank()) {
            EmojiLabel(accountLabel, style = MaterialTheme.typography.labelMedium)
        }
        val stepGroups =
            snapshot.steps.mapNotNull { stepState ->
                val technical =
                    stepState.findings
                        .filter { !it.endpoint.isNullOrBlank() || it.hasDiagnosticEvidence() }
                        .distinct()
                if (technical.isEmpty()) null else stepState.step to technical
            }
        stepGroups.forEach { (stepKind, stepFindings) ->
            if (stepGroups.size > 1 || stepKind != currentStep) {
                Text(stringResource(setupStepTitle(stepKind)), style = MaterialTheme.typography.labelLarge)
            }
            stepFindings.forEach { finding ->
                SetupFindingContent(
                    finding,
                    showTitle = !snapshot.deviceNoticeCovers(stepKind, finding),
                    showTechnicalEvidence = true,
                )
            }
        }
        repair?.let { SetupRelayTechnicalRecords(it) }
    }
}

internal const val SETUP_CHEVRON_EXPANDED_DEGREES = 180f

/** Exact ordered native record tags and content, shown only when Technical details is expanded. */
@Composable
internal fun SetupRelayTechnicalRecords(repair: OnboardingRelayRepairFfi) {
    Text(stringResource(R.string.setup_repair_before), style = MaterialTheme.typography.titleSmall)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        SetupNotice(
            repair.beforeTags
                .joinToString("\n") { relayTagJson(it.fields) }
                .ifEmpty { stringResource(R.string.setup_empty_list) },
        )
    }
    Text(stringResource(R.string.setup_repair_content), style = MaterialTheme.typography.labelLarge)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        SetupNotice(repair.originalContent.ifEmpty { stringResource(R.string.setup_empty_list) })
    }
    if (repair.mode != OnboardingRelayRepairModeFfi.MANUAL_REVIEW) {
        Text(stringResource(R.string.setup_repair_after), style = MaterialTheme.typography.titleSmall)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            SetupNotice(
                repair.afterTags
                    .joinToString("\n") { relayTagJson(it.fields) }
                    .ifEmpty { stringResource(R.string.setup_empty_list) },
            )
        }
        Text(stringResource(R.string.setup_repair_content), style = MaterialTheme.typography.labelLarge)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            SetupNotice(repair.proposedContent.ifEmpty { stringResource(R.string.setup_empty_list) })
        }
    }
}

/** Strips only the `wss://` scheme so distinct trailing-slash relay paths remain distinguishable. */
internal fun displayRelayEndpoint(endpoint: String): String = endpoint.removePrefix("wss://")

/** Groups native changes by exact endpoint and disposition while preserving first-seen order. */
private fun groupRelayChanges(changes: List<OnboardingRelayTagChangeFfi>): List<GroupedRelayChange> {
    val grouped =
        LinkedHashMap<Pair<OnboardingRelayTagDispositionFfi, String?>, MutableList<OnboardingRelayTagChangeFfi>>()
    changes.forEach { change ->
        val key = change.disposition to change.endpoint
        grouped.getOrPut(key) { mutableListOf() }.add(change)
    }
    return grouped.map { (key, entries) ->
        GroupedRelayChange(
            disposition = key.first,
            endpoint = key.second,
            roles = entries.map { it.role },
            removalReasons = entries.map { it.removalReason },
        )
    }
}

/** A grouped change keeps its relay name once, combined roles, and distinct plain-English reasons together. */
@Composable
private fun SetupRelayChange(
    change: GroupedRelayChange,
    findings: List<OnboardingFindingFfi>,
    suppressRetiredReason: Boolean = false,
) {
    val heading =
        when (change.disposition) {
            OnboardingRelayTagDispositionFfi.REMOVED ->
                if (change.endpoint == null) R.string.setup_detail_to_remove else R.string.setup_relay_to_remove
            OnboardingRelayTagDispositionFfi.ADDED ->
                if (change.endpoint == null) R.string.setup_detail_to_add else R.string.setup_relay_to_add
            OnboardingRelayTagDispositionFfi.RETAINED -> R.string.setup_relay_unchanged
        }
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            Icon(
                painterResource(
                    when (change.disposition) {
                        OnboardingRelayTagDispositionFfi.RETAINED -> R.drawable.ic_check
                        OnboardingRelayTagDispositionFfi.REMOVED -> R.drawable.ic_delete
                        OnboardingRelayTagDispositionFfi.ADDED -> R.drawable.ic_add
                    },
                ),
                null,
                Modifier.size(20.dp),
            )
            Text(stringResource(heading), style = MaterialTheme.typography.titleSmall)
        }
        change.endpoint?.let { endpoint ->
            Text(
                displayRelayEndpoint(endpoint),
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
            )
        }
        Text(
            groupedRoleLabel(change.roles),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        change.visibleReasons(findings, suppressRetiredReason).forEach { issue ->
            Text(stringResource(setupFindingTitle(issue)), style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Collects distinct plain-English reasons for a grouped relay change, suppressing duplicate retirement prose. */
private fun GroupedRelayChange.visibleReasons(
    findings: List<OnboardingFindingFfi>,
    suppressRetiredReason: Boolean,
): List<OnboardingIssueFfi> =
    buildList {
        findings.filter { it.endpoint != null && it.endpoint == endpoint }.mapTo(this) { it.issue }
        if (disposition == OnboardingRelayTagDispositionFfi.REMOVED) {
            removalReasons.mapNotNullTo(this) { reason ->
                when (reason) {
                    OnboardingRelayRemovalReasonFfi.NONE -> null
                    OnboardingRelayRemovalReasonFfi.RETIRED -> OnboardingIssueFfi.RETIRED_RELAY
                    OnboardingRelayRemovalReasonFfi.AUTHENTICATION_REQUIRED ->
                        OnboardingIssueFfi.AUTHENTICATION_REQUIRED
                    OnboardingRelayRemovalReasonFfi.PAYMENT_REQUIRED -> OnboardingIssueFfi.PAYMENT_REQUIRED
                }
            }
        }
    }.distinct()
        .filterNot { suppressRetiredReason && it == OnboardingIssueFfi.RETIRED_RELAY }

/** Formats combined roles for a grouped relay change, preserving duplicate entry counts when roles repeat. */
@Composable
private fun groupedRoleLabel(roles: List<OnboardingRelayTagRoleFfi>): String {
    val distinct = roles.distinct()
    val base =
        when {
            distinct.containsAll(listOf(OnboardingRelayTagRoleFfi.READ, OnboardingRelayTagRoleFfi.WRITE)) &&
                distinct.all {
                    it == OnboardingRelayTagRoleFfi.READ ||
                        it == OnboardingRelayTagRoleFfi.WRITE ||
                        it == OnboardingRelayTagRoleFfi.UNMARKED
                } -> stringResource(R.string.setup_review_role_both)
            else -> distinct.map { stringResource(relayReviewRoleLabel(it)) }.joinToString(" · ")
        }
    return if (roles.size > distinct.size) {
        pluralStringResource(R.plurals.setup_relay_role_entries, roles.size, base, roles.size)
    } else {
        base
    }
}

/** Quotes opaque fields as JSON while keeping relay URL slashes readable. */
internal fun relayTagJson(fields: List<String>): String =
    StringWriter()
        .also { output ->
            JsonWriter(output).use { json ->
                json.beginArray()
                fields.forEach { json.value(it) }
                json.endArray()
            }
        }.toString()

/** Plain role names keep the action and capability separate. */
private fun relayReviewRoleLabel(role: OnboardingRelayTagRoleFfi): Int =
    when (role) {
        OnboardingRelayTagRoleFfi.READ -> R.string.setup_review_role_read
        OnboardingRelayTagRoleFfi.WRITE -> R.string.setup_review_role_write
        OnboardingRelayTagRoleFfi.UNMARKED -> R.string.setup_review_role_both
        OnboardingRelayTagRoleFfi.INBOX -> R.string.setup_review_role_inbox
        OnboardingRelayTagRoleFfi.OTHER -> R.string.setup_review_role_other
    }
