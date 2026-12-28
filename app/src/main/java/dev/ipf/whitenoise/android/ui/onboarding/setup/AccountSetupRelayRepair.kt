@file:Suppress("FunctionNaming") // Compose functions use framework naming.

package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.util.JsonWriter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import dev.ipf.marmotkit.OnboardingRelayTagDispositionFfi
import dev.ipf.marmotkit.OnboardingRelayTagRoleFfi
import dev.ipf.marmotkit.OnboardingRepairProposalFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.Dimens
import java.io.StringWriter

/** The approval surface shows every changed native entry and its exact endpoint or opaque fields. */
@Composable
internal fun SetupRelayRepairContent(
    repair: OnboardingRelayRepairFfi,
    findings: List<OnboardingFindingFfi> = emptyList(),
) {
    val displayLabels = setupRelayDisplayLabels(repair.changes.mapNotNull { it.endpoint })
    if (repair.mode == OnboardingRelayRepairModeFfi.MANUAL_REVIEW) {
        Text(stringResource(R.string.setup_repair_manual))
    }
    groupRelayChanges(repair.changes.filter { it.disposition != OnboardingRelayTagDispositionFfi.RETAINED })
        .forEach { SetupRelayChange(it, findings, displayLabels) }
}

/** The shared Details region holds unchanged relay entries and the collapsed Technical details section. */
@Composable
internal fun SetupRelayRepairDetails(
    repair: OnboardingRelayRepairFfi,
    findings: List<OnboardingFindingFfi> = emptyList(),
    technicalFindings: List<Pair<OnboardingStepFfi?, OnboardingFindingFfi>> = findings.map { null to it },
) {
    val displayLabels = setupRelayDisplayLabels(repair.changes.mapNotNull { it.endpoint })
    val retained =
        groupRelayChanges(repair.changes.filter { it.disposition == OnboardingRelayTagDispositionFfi.RETAINED })
    if (retained.isNotEmpty()) {
        Text(stringResource(R.string.setup_unchanged_relays), style = MaterialTheme.typography.titleMedium)
        retained.forEach { SetupRelayChange(it, findings, displayLabels) }
    }
    SetupTechnicalDetailsSection(repair, technicalFindings)
}

/**
 * Collapsed Technical details toggle inside expanded Details, revealing stage-labeled raw native check states
 * (`context · purpose · outcome`), exact raw proposal endpoints, and any ordered repair declaration records on demand.
 */
@Composable
internal fun SetupTechnicalDetailsSection(
    repair: OnboardingRelayRepairFfi?,
    findings: List<Pair<OnboardingStepFfi?, OnboardingFindingFfi>>,
    proposal: OnboardingRepairProposalFfi? = null,
) {
    val technicalFindings = findings.filter { it.second.hasDiagnosticEvidence() }.distinct()
    val rawProposal =
        proposal?.takeIf { candidate ->
            val hasRelays = candidate.readRelays.isNotEmpty() || candidate.writeRelays.isNotEmpty()
            candidate.relayRepair == null && candidate.step != OnboardingStepFfi.PROFILE && hasRelays
        }
    if (repair == null && rawProposal == null && technicalFindings.isEmpty()) return
    var technicalExpanded by rememberSaveable { mutableStateOf(false) }
    val toggleState =
        stringResource(
            if (technicalExpanded) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed,
        )
    Row(
        modifier =
            Modifier
                .defaultMinSize(minHeight = TechnicalDisclosureMinTouchHeight)
                .clickable(role = Role.Button, onClick = { technicalExpanded = !technicalExpanded })
                .testTag("setup.repair.technical")
                .semantics { stateDescription = toggleState },
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.setup_technical_details),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Icon(
            painterResource(R.drawable.ic_expand_more),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier =
                Modifier
                    .size(TechnicalChevronSize)
                    .rotate(if (technicalExpanded) TECHNICAL_CHEVRON_EXPANDED else 0f),
        )
    }
    if (technicalExpanded) {
        SetupTechnicalFindingStates(technicalFindings)
        repair?.let { SetupRelayRepairTechnicalData(it) }
        rawProposal?.let { SetupProposalRawRelayLists(it) }
    }
}

/** Stage-labeled raw native check states (`context · purpose · outcome`) shown under expanded Technical details. */
@Composable
private fun SetupTechnicalFindingStates(findings: List<Pair<OnboardingStepFfi?, OnboardingFindingFfi>>) {
    if (findings.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        findings.forEach { (step, finding) ->
            val stateLine =
                stringResource(
                    R.string.setup_finding_check,
                    stringResource(setupFindingContextTitle(finding.context)),
                    stringResource(setupFindingPurposeTitle(finding.purpose)),
                    stringResource(setupFindingOutcomeTitle(finding.outcome)),
                )
            step?.let {
                Text(
                    stringResource(setupStepTitle(it)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val endpoint = finding.endpoint?.takeIf { it.isNotBlank() }
            if (endpoint != null) {
                Text(
                    endpoint,
                    style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Ltr),
                )
            }
            Text(
                stateLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Exact raw relay endpoints for proposals without a typed native relay-repair record. */
@Composable
private fun SetupProposalRawRelayLists(proposal: OnboardingRepairProposalFfi) {
    val primaryTitle =
        if (proposal.step == OnboardingStepFfi.INBOX_RELAYS) {
            R.string.setup_inbox_list
        } else {
            R.string.setup_read_list
        }
    Text(stringResource(primaryTitle), style = MaterialTheme.typography.titleSmall)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        SetupNotice(proposal.readRelays.joinToString("\n").ifEmpty { stringResource(R.string.setup_empty_list) })
    }
    if (proposal.step == OnboardingStepFfi.RELAYS || proposal.writeRelays.isNotEmpty()) {
        Text(stringResource(R.string.setup_write_list), style = MaterialTheme.typography.titleSmall)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            SetupNotice(proposal.writeRelays.joinToString("\n").ifEmpty { stringResource(R.string.setup_empty_list) })
        }
    }
}

/** Raw ordered native record tags and event content shown only when Technical details is expanded. */
@Composable
private fun SetupRelayRepairTechnicalData(repair: OnboardingRelayRepairFfi) {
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

/** A native change keeps its endpoint, role, disposition and relevant finding together. */
@Composable
private fun SetupRelayChange(
    change: GroupedRelayChange,
    findings: List<OnboardingFindingFfi>,
    displayLabels: Map<String, String>,
) {
    val (iconRes, headingRes) = relayChangeHeader(change)
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
            Icon(painterResource(iconRes), null, Modifier.size(20.dp))
            Text(stringResource(headingRes), style = MaterialTheme.typography.titleSmall)
        }
        Text(
            change.endpoint?.let { displayLabels[it] ?: setupRelayDisplayName(it) }
                ?: stringResource(R.string.setup_relay_other_entry),
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
        )
        val roleText =
            if (OnboardingRelayTagRoleFfi.UNMARKED in change.roles ||
                (OnboardingRelayTagRoleFfi.READ in change.roles && OnboardingRelayTagRoleFfi.WRITE in change.roles)
            ) {
                stringResource(R.string.setup_review_role_both)
            } else {
                change.roles
                    .map { stringResource(relayReviewRoleLabel(it)) }
                    .distinct()
                    .joinToString(" · ")
            }
        Text(
            roleText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val endpointFindings = findings.filter { it.endpoint != null && it.endpoint == change.endpoint }.distinct()
        endpointFindings.forEach {
            SetupFindingEvidence(it)
            Text(stringResource(setupFindingTitle(it.issue)), style = MaterialTheme.typography.bodySmall)
        }
        change.removalReasons
            .mapNotNull { removalReasonIssue(change.disposition, it) }
            .distinct()
            .filter { reason -> endpointFindings.none { it.issue == reason } }
            .forEach { Text(stringResource(setupFindingTitle(it)), style = MaterialTheme.typography.bodySmall) }
    }
}

/** Icon and heading resources for a relay change row, distinguishing relay URLs from opaque entries. */
private fun relayChangeHeader(change: GroupedRelayChange): Pair<Int, Int> =
    when (change.disposition) {
        OnboardingRelayTagDispositionFfi.REMOVED ->
            R.drawable.ic_delete to
                if (change.endpoint == null) R.string.setup_detail_to_remove else R.string.setup_relay_to_remove
        OnboardingRelayTagDispositionFfi.ADDED ->
            R.drawable.ic_add to
                if (change.endpoint == null) R.string.setup_detail_to_add else R.string.setup_relay_to_add
        OnboardingRelayTagDispositionFfi.RETAINED -> R.drawable.ic_check to R.string.setup_relay_unchanged
    }

/** Why MDK removes this entry, when no finding beside it already says so. */
private fun removalReasonIssue(
    disposition: OnboardingRelayTagDispositionFfi,
    reason: OnboardingRelayRemovalReasonFfi,
): OnboardingIssueFfi? =
    if (disposition != OnboardingRelayTagDispositionFfi.REMOVED) {
        null
    } else {
        when (reason) {
            OnboardingRelayRemovalReasonFfi.NONE -> null
            OnboardingRelayRemovalReasonFfi.RETIRED -> OnboardingIssueFfi.RETIRED_RELAY
            OnboardingRelayRemovalReasonFfi.AUTHENTICATION_REQUIRED -> OnboardingIssueFfi.AUTHENTICATION_REQUIRED
            OnboardingRelayRemovalReasonFfi.PAYMENT_REQUIRED -> OnboardingIssueFfi.PAYMENT_REQUIRED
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

private val TechnicalDisclosureMinTouchHeight = 48.dp
private val TechnicalChevronSize = 18.dp
private const val TECHNICAL_CHEVRON_EXPANDED = 180f
