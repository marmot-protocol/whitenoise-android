package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi

/** Pure projection of the current native grant, including the focused exact Remove choice. */
internal data class AccountSetupActionPlan(
    val primary: OnboardingActionFfi?,
    val secondary: OnboardingActionFfi?,
    val directRemove: Boolean,
)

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

/** Navigates once after native setup finishes; durable progress remains in MDK. */
internal class AccountSetupAutomation {
    private var opened = false

    /** Failed activation retains a manual retry, while routine completion needs no extra tap. */
    fun advance(
        state: AccountSetupState,
        openChats: () -> Unit,
    ) {
        val ready = state.snapshot?.let { it.ready && !it.cancellationPending } == true
        val interrupted = state.busy || state.error || state.staleDecision
        if (ready && !interrupted && !opened) {
            opened = true
            openChats()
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
