@file:Suppress("FunctionNaming") // Compose UI functions follow the framework naming convention.

package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingFindingFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayRepairFfi
import dev.ipf.marmotkit.OnboardingRelayTagRoleFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.marmotkit.OnboardingStepStateFfi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** The simplified timeout view is for an active relay check whose primary action is Retry. */
internal fun AccountSetupState.focusesRelayTimeout(): Boolean {
    val step = currentStep ?: return false
    val proposalStep = snapshot?.proposal?.step
    val activeDecision = !disconnected && snapshot?.cancellationPending == false && proposalStep != step.step
    val relayTimeout =
        step.step in relaySetupSteps && step.findings.any { it.issue == OnboardingIssueFfi.TIMED_OUT }
    val retryFirst =
        !blocksSetupActions &&
            step.status != OnboardingStatusFfi.WAITING_FOR_SIGNER &&
            actionPlan(step.actions).primary == OnboardingActionFfi.RETRY
    return activeDecision && relayTimeout && retryFirst
}

/** Name timed-out hosts, falling back to distinct display labels when two endpoints collide. */
@Composable
internal fun SetupRelayTimeoutHosts(findings: List<OnboardingFindingFfi>) {
    val endpoints =
        findings
            .filter { it.issue == OnboardingIssueFfi.TIMED_OUT }
            .mapNotNull { it.endpoint?.takeIf(String::isNotBlank) }
            .distinct()
    val hostLabels =
        endpoints.associateWith { endpoint ->
            Uri.parse(endpoint).host?.takeIf(String::isNotBlank) ?: setupRelayDisplayName(endpoint)
        }
    val labelCounts = hostLabels.values.groupingBy { it }.eachCount()
    val displayLabels = setupRelayDisplayLabels(endpoints)
    endpoints.forEach { endpoint ->
        val hostLabel = hostLabels.getValue(endpoint)
        val label = if (labelCounts[hostLabel] == 1) hostLabel else displayLabels.getValue(endpoint)
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
        )
    }
}

internal val relaySetupSteps = setOf(OnboardingStepFfi.RELAYS, OnboardingStepFfi.INBOX_RELAYS)
internal val relaySetupActions = setOf(OnboardingActionFfi.USE_RECOMMENDED_RELAYS, OnboardingActionFfi.EDIT_RELAYS)

/** One offered retired endpoint can be removed directly only before any native proposal exists. */
internal fun AccountSetupState.directRemovalEndpoint(): String? {
    val step = currentStep ?: return null
    val canEdit =
        OnboardingActionFfi.EDIT_RELAYS in step.actions &&
            OnboardingActionFfi.REMOVE_UNUSABLE_RELAYS !in step.actions
    return if (step.step in relaySetupSteps && snapshot?.proposal == null && canEdit) {
        step.findings
            .filter { it.issue == OnboardingIssueFfi.RETIRED_RELAY && OnboardingActionFfi.EDIT_RELAYS in it.actions }
            .mapNotNull { it.endpoint?.takeIf(String::isNotBlank) }
            .distinct()
            .singleOrNull()
    } else {
        null
    }
}

/** True when [OnboardingStepStateFfi.findings] names one unambiguous retired endpoint and no other issue. */
internal fun OnboardingStepStateFfi.hasSingleRetiredEndpointOnly(): Boolean {
    if (findings.isEmpty() || findings.any { it.issue != OnboardingIssueFfi.RETIRED_RELAY }) return false
    return findings.mapNotNull { it.endpoint?.takeIf(String::isNotBlank) }.distinct().size == 1
}

/** Projects exact native endpoint strings; no endpoint classification or route selection happens here. */
internal fun SetupEditor.withRelayDeclaration(repair: OnboardingRelayRepairFfi): SetupEditor {
    val reads =
        repair.beforeTags
            .filter { it.role in relayReadRoles }
            .mapNotNull { it.endpoint }
            .joinToString("\n")
    val writes =
        repair.beforeTags
            .filter { it.role in relayWriteRoles }
            .mapNotNull { it.endpoint }
            .joinToString("\n")
    return copy(
        reads = reads,
        writes = writes,
        originalReads = reads,
        originalWrites = writes,
        relayDeclaration = repair,
    )
}

private val relayReadRoles =
    setOf(OnboardingRelayTagRoleFfi.READ, OnboardingRelayTagRoleFfi.UNMARKED, OnboardingRelayTagRoleFfi.INBOX)
private val relayWriteRoles = setOf(OnboardingRelayTagRoleFfi.WRITE, OnboardingRelayTagRoleFfi.UNMARKED)

/** MDK preserves raw tags; only endpoint text that cannot round-trip through line fields is read-only. */
internal val SetupEditor.canEditRelayDeclaration: Boolean
    get() {
        val tags = relayDeclaration?.beforeTags ?: return false
        return tags.filter { it.role != OnboardingRelayTagRoleFfi.OTHER }.all { tag ->
            val endpoint = tag.endpoint ?: return@all false
            endpoint.isNotBlank() && endpoint == endpoint.trim() && '\n' !in endpoint && '\r' !in endpoint
        }
    }

/** Compares submitted lines so whitespace-only edits cannot create a no-op preview; MDK validates endpoints. */
internal val SetupEditor.canReviewRelayEdit: Boolean
    get() {
        if (!canEditRelayDeclaration) return false
        val edited = request()
        val original = copy(reads = originalReads, writes = originalWrites).request()
        val requiredRelays = if (step == OnboardingStepFfi.INBOX_RELAYS) edited.readRelays else edited.writeRelays
        return requiredRelays.isNotEmpty() &&
            (edited.readRelays != original.readRelays || edited.writeRelays != original.writeRelays)
    }

/** Releases an undisplayed proposal on rejected or failed installation, before runtime ownership ends. */
internal suspend fun AccountSetupClient.installRelayPreview(
    step: OnboardingStepFfi,
    install: (OnboardingSnapshotFfi) -> Boolean,
): OnboardingSnapshotFfi? {
    val preview = previewRelayRepair(step)
    val installed =
        try {
            install(preview)
        } catch (expectedFailure: Exception) {
            discardRelayPreview(preview, expectedFailure)
            throw expectedFailure
        }
    return if (installed) null else discardRelayPreview(preview)
}

/**
 * Discards only the still-current preview while its controller retains runtime ownership.
 * A newer checkpoint, replacement proposal or recovery attempt must remain untouched.
 */
internal suspend fun AccountSetupClient.discardRelayPreview(
    preview: OnboardingSnapshotFfi,
    originalFailure: Exception? = null,
): OnboardingSnapshotFfi? =
    withContext(NonCancellable) {
        try {
            discardOwnedRelayPreview(preview)
        } catch (expectedCleanupFailure: Exception) {
            if (originalFailure == null) throw expectedCleanupFailure
            originalFailure.addSuppressed(expectedCleanupFailure)
            null
        }
    }

/** Cancels through the non-advancing decision path only after re-reading the saved native decision. */
internal suspend fun AccountSetupClient.discardCurrentPreview(preview: OnboardingSnapshotFfi): OnboardingSnapshotFfi? {
    val latest = snapshot()
    return if (latest != null && preview.isCurrentRelayPreview(latest)) {
        execute(
            SetupRequest(
                latest.revision,
                checkNotNull(latest.proposal).step,
                OnboardingActionFfi.CANCEL_REPAIR,
                recoveryEpoch = latest.recoveryEpoch,
            ),
        )
    } else {
        null
    }
}

/** A changed checkpoint or non-cancellable decision cannot be discarded by a superseded editor load. */
internal fun OnboardingSnapshotFfi.isCurrentRelayPreview(latest: OnboardingSnapshotFfi): Boolean {
    val sameCheckpoint =
        latest.accountIdHex == accountIdHex && latest.recoveryEpoch == recoveryEpoch && latest.revision == revision
    val sameProposal = proposal != null && latest.proposal == proposal
    val cancellable =
        !latest.cancellationPending &&
            latest.steps.any { it.step == proposal?.step && OnboardingActionFfi.CANCEL_REPAIR in it.actions }
    return sameCheckpoint && sameProposal && cancellable
}

/** Editor delivery must remain bound to the requested account, recovery attempt and latest visible revision. */
internal fun OnboardingSnapshotFfi.matchesRelayEditorLoad(
    account: String,
    request: SetupRequest,
    current: OnboardingSnapshotFfi?,
): Boolean {
    val owned = accountIdHex == account && recoveryEpoch == request.recoveryEpoch
    val fresh = current != null && current.revision <= revision && current.recoveryEpoch == recoveryEpoch
    return owned && fresh
}
