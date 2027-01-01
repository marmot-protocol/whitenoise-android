@file:Suppress("FunctionNaming") // Compose UI functions follow the framework naming convention.

package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import dev.ipf.whitenoise.android.ui.theme.statusColors

/** Native checkpoint history with optional cleanup alongside warnings on a passed relay step. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetupChecklist(
    state: AccountSetupState,
    onAction: (SetupRequest) -> Unit,
    onEdit: (OnboardingStepFfi, OnboardingActionFfi, ULong) -> Unit,
) {
    val snapshot = state.snapshot ?: return
    val offerCleanup =
        state.editor == null &&
            !state.showsSetupFailure &&
            !state.busy &&
            !snapshot.cancellationPending &&
            snapshot.proposal == null
    Column {
        snapshot.steps.forEach { step ->
            val status = stringResource(setupStatusTitle(step.status))
            ListItem(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {
                            stateDescription = status
                            liveRegion = LiveRegionMode.Polite
                        }.testTag("setup-step-${step.step.name}"),
                leadingContent = { SetupStatusIcon(step.status) },
                supportingContent = { Text(status, Modifier.clearAndSetSemantics {}) },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                content = { Text(stringResource(setupStepTitle(step.step))) },
            )
            val cleanup = OnboardingActionFfi.REMOVE_UNUSABLE_RELAYS
            val canRemove =
                offerCleanup && step.status == OnboardingStatusFfi.PASSED && cleanup in step.actions
            SetupPassedWarnings(step.passedWarnings(), canRemove, step.step) {
                SetupOfferedAction(state, cleanup, false, onAction, onEdit, step = step.step)
            }
        }
    }
}

/** Visible labels accompany the prototype status artwork; icons never duplicate the spoken status. */
@Composable
internal fun SetupStatusIcon(status: OnboardingStatusFfi) {
    val success = MaterialTheme.statusColors.success
    val warning = MaterialTheme.statusColors.warning
    Box(Modifier.size(24.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        when (status) {
            OnboardingStatusFfi.CHECKING -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            OnboardingStatusFfi.PASSED -> Icon(painterResource(R.drawable.ic_check), null, tint = success)
            OnboardingStatusFfi.SKIPPED -> Text("—", color = MaterialTheme.colorScheme.onSurfaceVariant)
            OnboardingStatusFfi.PENDING -> Text("○", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> Icon(painterResource(R.drawable.ic_warning), null, tint = warning)
        }
    }
}

/** Separates publication consequences and recovery guidance from the surrounding form fields. */
@Composable
internal fun SetupNotice(text: String) {
    Surface(
        color =
            if (isAmoledSurfaceTheme()) {
                MaterialTheme.colorScheme.surface
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        shape = MaterialTheme.shapes.medium,
        border = amoledOutlineBorder(),
    ) {
        Text(
            text,
            Modifier.fillMaxWidth().padding(Dimens.spaceMd),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Localized labels for the native step contract. */
internal fun setupStepTitle(value: OnboardingStepFfi): Int =
    when (value) {
        OnboardingStepFfi.PROFILE -> R.string.setup_step_profile
        OnboardingStepFfi.FOLLOWS -> R.string.setup_step_follows
        OnboardingStepFfi.RELAYS -> R.string.setup_step_relays
        OnboardingStepFfi.INBOX_RELAYS -> R.string.setup_step_inbox_relays
        OnboardingStepFfi.SINGLE_DEVICE -> R.string.setup_device_stage
        OnboardingStepFfi.KEY_PACKAGE -> R.string.setup_step_key_package
    }

/** Localized labels for the native status contract. */
internal fun setupStatusTitle(value: OnboardingStatusFfi): Int =
    when (value) {
        OnboardingStatusFfi.PENDING -> R.string.setup_status_pending
        OnboardingStatusFfi.CHECKING -> R.string.setup_status_checking
        OnboardingStatusFfi.PASSED -> R.string.setup_status_passed
        OnboardingStatusFfi.NEEDS_INPUT -> R.string.setup_status_needs_input
        OnboardingStatusFfi.RETRYABLE_FAILURE -> R.string.setup_status_retryable_failure
        OnboardingStatusFfi.WAITING_FOR_SIGNER -> R.string.setup_status_signer_pending
        OnboardingStatusFfi.SKIPPED -> R.string.setup_status_skipped
    }

/** Localized labels for the native action contract. */
internal fun setupActionTitle(value: OnboardingActionFfi): Int =
    when (value) {
        OnboardingActionFfi.RETRY -> R.string.setup_action_retry
        OnboardingActionFfi.CONTINUE_WITHOUT -> R.string.setup_continue_without_profile
        OnboardingActionFfi.USE_RECOMMENDED_RELAYS -> R.string.setup_review_suggested_changes
        OnboardingActionFfi.REMOVE_UNUSABLE_RELAYS -> R.string.setup_action_remove_unusable_relays
        OnboardingActionFfi.EDIT_RELAYS -> R.string.setup_action_edit_relays
        OnboardingActionFfi.EDIT_PROFILE -> R.string.setup_action_edit_profile
        OnboardingActionFfi.EDIT_FOLLOWS -> R.string.setup_action_edit_follows
        OnboardingActionFfi.APPROVE_REPAIR -> R.string.setup_action_approve_repair
        OnboardingActionFfi.CANCEL_REPAIR -> R.string.setup_action_cancel_repair
        OnboardingActionFfi.RECONNECT_SIGNER -> R.string.setup_reconnect_signer
        OnboardingActionFfi.EDIT_DISCOVERY_RELAYS -> R.string.setup_action_edit_discovery_relays
        OnboardingActionFfi.CONTINUE_ANYWAY -> R.string.setup_acknowledge_single_device
        OnboardingActionFfi.CANCEL_ONBOARDING -> R.string.setup_action_cancel_onboarding
    }

/** Localized labels for the native finding contract. */
@Suppress("CyclomaticComplexMethod") // Exhaustive native finding-to-resource mapping.
internal fun setupFindingTitle(value: OnboardingIssueFfi): Int =
    when (value) {
        OnboardingIssueFfi.MISSING -> R.string.setup_finding_missing
        OnboardingIssueFfi.MALFORMED -> R.string.setup_finding_malformed
        OnboardingIssueFfi.FUTURE_DATED -> R.string.setup_finding_future_dated
        OnboardingIssueFfi.INVALID_RELAY -> R.string.setup_finding_invalid_relay
        OnboardingIssueFfi.RETIRED_RELAY -> R.string.setup_finding_retired_relay
        OnboardingIssueFfi.UNSAFE_RELAY -> R.string.setup_finding_unsafe_relay
        OnboardingIssueFfi.UNREACHABLE -> R.string.setup_finding_unreachable
        OnboardingIssueFfi.TIMED_OUT -> R.string.setup_finding_timed_out
        OnboardingIssueFfi.AUTHENTICATION_REQUIRED -> R.string.setup_finding_authentication_required
        OnboardingIssueFfi.PAYMENT_REQUIRED -> R.string.setup_finding_payment_required
        OnboardingIssueFfi.ACCESS_RESTRICTED -> R.string.setup_finding_access_restricted
        OnboardingIssueFfi.NO_USABLE_ROUTE -> R.string.setup_finding_no_usable_route
        OnboardingIssueFfi.PUBLICATION_FAILED -> R.string.setup_finding_publication_failed
        OnboardingIssueFfi.SIGNER_UNAVAILABLE -> R.string.setup_finding_signer_unavailable
        OnboardingIssueFfi.SIGNER_REJECTED -> R.string.setup_finding_signer_rejected
        OnboardingIssueFfi.RECORD_CHANGED -> R.string.setup_finding_record_changed
        OnboardingIssueFfi.INTERRUPTED -> R.string.setup_finding_interrupted
        OnboardingIssueFfi.TOO_MANY_RELAYS -> R.string.setup_finding_too_many_relays
        OnboardingIssueFfi.MULTI_DEVICE_UNSUPPORTED -> R.string.setup_finding_multi_device_unsupported
        OnboardingIssueFfi.OTHER_INSTALLATION_POSSIBLE -> R.string.setup_device_found
        OnboardingIssueFfi.DISCOVERY_INCOMPLETE -> R.string.setup_finding_discovery_incomplete
        OnboardingIssueFfi.INSPECTION_COMPLETED -> R.string.setup_finding_inspection_completed
        OnboardingIssueFfi.RATE_LIMITED -> R.string.setup_finding_rate_limited
    }
