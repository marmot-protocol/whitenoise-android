package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingDeviceDiscoveryFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.marmotkit.OnboardingStepStateFfi
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable

/** Pure projection of the current native grant, including the focused exact Remove choice. */
internal data class AccountSetupActionPlan(
    val primary: OnboardingActionFfi?,
    val secondary: OnboardingActionFfi?,
    val directRemove: Boolean,
)

internal data class StageProgressSummary(
    val total: Int,
    val completed: Int,
    val currentIndex: Int,
    val current: OnboardingStepStateFfi?,
)

internal fun resolveStageProgress(state: AccountSetupState): StageProgressSummary {
    val allSteps = state.snapshot?.steps.orEmpty()
    val rawCurrent = state.currentStep
    val hideAutoSingleDevice =
        linkedDevicesAvailable() &&
            !state.singleDeviceManualOnReadyOrCompleted &&
            (rawCurrent?.step != OnboardingStepFfi.SINGLE_DEVICE || state.autoSingleDeviceHiddenInProgress)
    val steps =
        if (hideAutoSingleDevice) allSteps.filterNot { it.step == OnboardingStepFfi.SINGLE_DEVICE } else allSteps
    val current = rawCurrent?.takeUnless { hideAutoSingleDevice && it.step == OnboardingStepFfi.SINGLE_DEVICE }
    val completed =
        steps.count { it.status == OnboardingStatusFfi.PASSED || it.status == OnboardingStatusFfi.SKIPPED }
    val currentIndex = current?.let { selected -> steps.indexOfFirst { it.step == selected.step } + 1 } ?: 0
    return StageProgressSummary(steps.size, completed, currentIndex, current)
}

/**
 * Orders the actions offered by the current native decision, including the exact relay removal path. Only actions that
 * can move the step forward are pinned: a discovery-relay change only changes where records are looked up, so it stays
 * under Details, and a failed check keeps Try again on screen.
 */
internal fun AccountSetupState.actionPlan(offered: List<OnboardingActionFfi>): AccountSetupActionPlan {
    val directRemove = directRemoveAvailable(offered)
    val pinnable = offered.filterNot { it == OnboardingActionFfi.EDIT_DISCOVERY_RELAYS }
    val primary = preferredAction(pinnable) ?: if (directRemove) null else fallbackAction(pinnable)
    val keepRetry =
        currentStep?.status == OnboardingStatusFfi.RETRYABLE_FAILURE &&
            snapshot?.cancellationPending != true &&
            OnboardingActionFfi.RETRY in offered &&
            primary != OnboardingActionFfi.RETRY &&
            primary != OnboardingActionFfi.RECONNECT_SIGNER
    val secondary =
        when {
            keepRetry -> OnboardingActionFfi.RETRY
            directRemove -> OnboardingActionFfi.EDIT_RELAYS
            else -> pinnable.firstOrNull { it != primary && it !in unpinnedSecondary && !duplicates(primary, it) }
        }
    return AccountSetupActionPlan(primary, secondary, directRemove)
}

internal val AccountSetupState.blocksSetupActions: Boolean
    get() = error || staleDecision || optionalMetadataPending

/** Pins a pending approval, reconnect or other native decision ahead of ordinary relay choices. */
private fun AccountSetupState.preferredAction(offered: List<OnboardingActionFfi>): OnboardingActionFfi? {
    val snapshot = checkNotNull(snapshot)
    val step = checkNotNull(currentStep)
    return when {
        snapshot.cancellationPending -> offered.firstOrNull()
        OnboardingActionFfi.APPROVE_REPAIR in offered -> OnboardingActionFfi.APPROVE_REPAIR
        step.step == OnboardingStepFfi.PROFILE && OnboardingActionFfi.CONTINUE_WITHOUT in offered ->
            OnboardingActionFfi.CONTINUE_WITHOUT
        step.step == OnboardingStepFfi.SINGLE_DEVICE && OnboardingActionFfi.CONTINUE_ANYWAY in offered ->
            OnboardingActionFfi.CONTINUE_ANYWAY
        OnboardingActionFfi.RECONNECT_SIGNER in offered -> OnboardingActionFfi.RECONNECT_SIGNER
        else -> null
    }
}

/** Removing unusable relays fixes the cause; a failed check is retried before anything is replaced. */
private fun AccountSetupState.fallbackAction(offered: List<OnboardingActionFfi>): OnboardingActionFfi? {
    val failedCheck = currentStep?.status == OnboardingStatusFfi.RETRYABLE_FAILURE
    return when {
        OnboardingActionFfi.REMOVE_UNUSABLE_RELAYS in offered -> OnboardingActionFfi.REMOVE_UNUSABLE_RELAYS
        failedCheck && OnboardingActionFfi.RETRY in offered -> OnboardingActionFfi.RETRY
        OnboardingActionFfi.USE_RECOMMENDED_RELAYS in offered -> OnboardingActionFfi.USE_RECOMMENDED_RELAYS
        OnboardingActionFfi.RETRY in offered -> OnboardingActionFfi.RETRY
        else -> offered.firstOrNull { it != OnboardingActionFfi.CANCEL_ONBOARDING }
    }
}

private val unpinnedSecondary = setOf(OnboardingActionFfi.CANCEL_ONBOARDING, OnboardingActionFfi.RETRY)

/** Both relay repair actions open the same native preview, so one button is enough. */
private fun duplicates(
    primary: OnboardingActionFfi?,
    candidate: OnboardingActionFfi,
): Boolean =
    primary == OnboardingActionFfi.REMOVE_UNUSABLE_RELAYS &&
        candidate == OnboardingActionFfi.USE_RECOMMENDED_RELAYS

private fun AccountSetupState.directRemoveAvailable(offered: List<OnboardingActionFfi>): Boolean =
    OnboardingActionFfi.EDIT_RELAYS in offered && directRemovalEndpoint() != null

/** Navigates once after native setup finishes and auto-acknowledges completed routine single-device checks. */
internal class AccountSetupAutomation {
    private var opened = false
    private var acknowledgedDecision: Pair<ULong, String?>? = null

    /** Clears any latched auto-ack decision so a retry or reconnect at the same revision can run again. */
    fun clearAcknowledged(decisionKey: Pair<ULong, String?>? = null) {
        if (decisionKey == null || acknowledgedDecision == decisionKey) {
            acknowledgedDecision = null
        }
    }

    /**
     * Failed activation retains a manual retry, while routine completion needs no extra tap. A routine, completed
     * single-device check is acknowledged once per revision/epoch without blocking onboarding.
     */
    fun advance(
        state: AccountSetupState,
        acknowledgeSingleDevice: (OnboardingSnapshotFfi) -> Unit = {},
        openChats: () -> Unit,
    ) {
        val snapshot = state.snapshot ?: return
        val ready = snapshot.ready && !snapshot.cancellationPending
        val interrupted = state.busy || state.error || state.staleDecision
        if (ready && !interrupted && !opened) {
            opened = true
            openChats()
            return
        }
        if (state.autoAcknowledgeSingleDevice) {
            val decisionKey = snapshot.revision to snapshot.recoveryEpoch
            if (acknowledgedDecision != decisionKey) {
                acknowledgedDecision = decisionKey
                acknowledgeSingleDevice(snapshot)
            }
        }
    }
}

/** Follow-list checks advance in the background; a missing profile keeps its edit-or-skip choice. */
internal val AccountSetupState.optionalMetadataPending: Boolean
    get() {
        val optional = currentStep?.step == OnboardingStepFfi.FOLLOWS
        val interrupted = snapshot?.cancellationPending == true
        return optional && !interrupted && snapshot?.proposal == null
    }

/**
 * Routine completed single-device checks (with known discovery outcome) can be acknowledged automatically when
 * linked devices are enabled; builds without linked devices, unknown/incomplete discovery, check failures, and
 * pending cancellations retain explicit controls.
 */
internal val AccountSetupState.autoAcknowledgeSingleDevice: Boolean
    get() = !busy && autoAckEligibleIgnoringBusy

/** Whether Stage 5 was manually confirmed (unknown/incomplete discovery or non-routine finding) and stays counted. */
private val AccountSetupState.singleDeviceManualOnReadyOrCompleted: Boolean
    get() {
        val snapshot = snapshot ?: return false
        val step = snapshot.steps.firstOrNull { it.step == OnboardingStepFfi.SINGLE_DEVICE } ?: return false
        if (step.status != OnboardingStatusFfi.PASSED && step.status != OnboardingStatusFfi.SKIPPED) return false
        val notice = snapshot.singleDeviceNotice
        val manualNotice =
            notice != null && (!notice.discoveryComplete || notice.discovery == OnboardingDeviceDiscoveryFfi.UNKNOWN)
        return manualNotice || step.findings.any { it.issue !in routineDeviceFindings }
    }

/** Whether Stage 5 is still checking discovery or qualifies for silent auto-ack, keeping 5-stage progress steady. */
private val AccountSetupState.autoSingleDeviceHiddenInProgress: Boolean
    get() {
        val step = currentStep ?: return false
        if (!linkedDevicesAvailable() || step.step != OnboardingStepFfi.SINGLE_DEVICE) return false
        if (step.status == OnboardingStatusFfi.CHECKING) return true
        return autoAckEligibleIgnoringBusy
    }

/**
 * Whether Stage 5 qualifies for silent auto-acknowledgement independent of [AccountSetupState.busy], so stage progress
 * stays consistent while an auto-ack is in flight without collapsing a manual Stage 5 confirmation from 6 to 5.
 */
private val AccountSetupState.autoAckEligibleIgnoringBusy: Boolean
    get() {
        val notice = snapshot?.singleDeviceNotice ?: return false
        val step = currentStep ?: return false
        val interrupted = error || disconnected || staleDecision || snapshot.cancellationPending
        return linkedDevicesAvailable() &&
            !interrupted &&
            snapshot.proposal == null &&
            step.step == OnboardingStepFfi.SINGLE_DEVICE &&
            step.status == OnboardingStatusFfi.NEEDS_INPUT &&
            OnboardingActionFfi.CONTINUE_ANYWAY in step.actions &&
            step.findings.all { it.issue in routineDeviceFindings } &&
            notice.discoveryComplete &&
            notice.discovery != OnboardingDeviceDiscoveryFfi.UNKNOWN
    }

/** Routine device consent needs one action; interrupted discovery and native recovery retain their controls. */
internal val AccountSetupState.routineDeviceNotice: Boolean
    get() {
        val step = currentStep ?: return false
        val interrupted = busy || error || disconnected || staleDecision || snapshot?.cancellationPending == true
        return !interrupted &&
            snapshot?.proposal == null &&
            step.step == OnboardingStepFfi.SINGLE_DEVICE &&
            step.status == OnboardingStatusFfi.NEEDS_INPUT &&
            OnboardingActionFfi.CONTINUE_ANYWAY in step.actions &&
            step.findings.all { it.issue in routineDeviceFindings }
    }

private val routineDeviceFindings =
    setOf(OnboardingIssueFfi.MULTI_DEVICE_UNSUPPORTED, OnboardingIssueFfi.OTHER_INSTALLATION_POSSIBLE)
