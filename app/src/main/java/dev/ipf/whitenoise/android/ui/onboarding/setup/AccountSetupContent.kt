@file:Suppress("FunctionNaming") // Compose screen functions use the framework naming convention.

package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingFindingFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayRepairModeFfi
import dev.ipf.marmotkit.OnboardingRepairProposalFfi
import dev.ipf.marmotkit.OnboardingSingleDeviceNoticeFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.marmotkit.OnboardingStepStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerApprovalPrompt
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerApprovalPromptBody
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.openRemoteSignerApproval
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.flow.first

private val DisclosureMinTouchHeight = 48.dp
private val DisclosureChevronSize = 18.dp
private const val EXPANDED_CHEVRON_ROTATION = 180f

/** Lifecycle-aware route; the process-owned controller survives Activity recreation and signer handoff. */
@Composable
internal fun AccountSetupScreen(
    controller: AccountSetupController,
    randomName: (String?) -> String,
    appLock: AppLockController? = null,
    onLater: () -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val (signerApproval, onFinishSignerApproval) = rememberSetupSignerApproval(controller, state.busy)
    LaunchedEffect(controller, lifecycleOwner, appLock) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // The lock decision can still be pending when the Activity resumes.
            snapshotFlow { appLock?.screenVisible != true && appLock?.evaluationPending != true }.first { it }
            controller.foregroundRetry.onForegrounded()
        }
    }
    AccountSetupContent(
        state,
        controller::submit,
        { step, action, revision -> controller.edit(step, action, revision) },
        controller::updateEditor,
        {
            controller.state.value.editor
                ?.let { controller.submit(it.request()) }
        },
        controller::dismissEditor,
        { controller.reconnect() },
        controller::openChats,
        onLater,
        randomName,
        controller::toggleDetails,
        { step, endpoint, revision, epoch ->
            controller.edit(step, OnboardingActionFfi.EDIT_RELAYS, revision, endpoint, epoch)
        },
        signerApproval = signerApproval,
        onOpenSignerApproval = context::openRemoteSignerApproval,
        onFinishSignerApproval = onFinishSignerApproval,
        directory = { SavedDirectoryAction(controller, state) },
    )
}

/** A focused native decision, with diagnostic history available on demand. */
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
internal fun AccountSetupContent(
    state: AccountSetupState,
    onAction: (SetupRequest) -> Unit,
    onEdit: (OnboardingStepFfi, OnboardingActionFfi, ULong) -> Unit,
    onEditorChange: (SetupEditor) -> Unit,
    onSaveEditor: () -> Unit,
    onDismissEditor: () -> Unit,
    onReconnect: () -> Unit,
    onOpenChats: () -> Unit,
    onLater: () -> Unit,
    randomName: (String?) -> String,
    onToggleDetails: () -> Unit = {},
    onRemoveRelay: (OnboardingStepFfi, String, ULong, String?) -> Unit = { _, _, _, _ -> },
    signerApproval: RemoteSignerApprovalPrompt? = null,
    onOpenSignerApproval: (String) -> Boolean = { false },
    onFinishSignerApproval: (String) -> Unit = {},
    directory: @Composable () -> Unit = {},
) {
    val step = state.currentStep
    val snapshot = state.snapshot
    val renderedRevision = snapshot?.revision
    val renderedEpoch = snapshot?.recoveryEpoch
    val fields = state.editor?.let { rememberSetupEditorFields(snapshot?.accountIdHex, it, onEditorChange) }
    val back: () -> Unit = {
        when {
            state.busy -> onLater()
            state.editor != null -> onDismissEditor()
            snapshot != null &&
                step != null &&
                snapshot.proposal?.step == step.step &&
                OnboardingActionFfi.CANCEL_REPAIR in step.actions &&
                OnboardingActionFfi.APPROVE_REPAIR in step.actions ->
                onAction(
                    SetupRequest(
                        checkNotNull(renderedRevision),
                        step.step,
                        OnboardingActionFfi.CANCEL_REPAIR,
                        recoveryEpoch = renderedEpoch,
                    ),
                )
            else -> onLater()
        }
    }
    BackHandler(onBack = back)
    val actions: @Composable ColumnScope.() -> Unit = {
        SetupPinnedActions(
            state,
            fields,
            onAction,
            onEdit,
            onEditorChange,
            onSaveEditor,
            onDismissEditor,
            onReconnect,
            onOpenChats,
            onRemoveRelay,
            signerApproval = signerApproval,
            onOpenSignerApproval = onOpenSignerApproval,
            onFinishSignerApproval = onFinishSignerApproval,
        )
    }
    SetupPage(
        stringResource(R.string.setup_title),
        back,
        actions.takeIf { state.hasPinnedActionsFor(signerApproval) },
    ) {
        SetupStageProgress(state)
        SetupErrors(state, onReconnect)
        if (signerApproval != null && snapshot?.ready != true) RemoteSignerApprovalPromptBody(signerApproval)
        SetupSurfaceBody(state, snapshot, step, fields, randomName)
        directory()
        SetupDetailsDisclosure(state, snapshot, step, onToggleDetails, onAction, onEdit)
    }
}

/** Left-aligned Details toggle and expanded diagnostics; hidden on Stage 1 when no findings or options exist. */
@Composable
private fun SetupDetailsDisclosure(
    state: AccountSetupState,
    snapshot: OnboardingSnapshotFfi?,
    step: OnboardingStepStateFfi?,
    onToggleDetails: () -> Unit,
    onAction: (SetupRequest) -> Unit,
    onEdit: (OnboardingStepFfi, OnboardingActionFfi, ULong) -> Unit,
) {
    val isEmptyProfileStage =
        step?.step == OnboardingStepFfi.PROFILE &&
            snapshot?.proposal?.step != step.step &&
            step.findings.isEmpty()
    val hideStageOneEmptyDetails =
        isEmptyProfileStage && !state.hasAlternativeActions && !state.detailsExpanded
    val hideDetails = snapshot == null || state.busy || snapshot.ready
    if (hideDetails || hideStageOneEmptyDetails) return
    val detailStateId =
        if (state.detailsExpanded) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed
    val detailState = stringResource(detailStateId)
    Row(
        modifier =
            Modifier
                .defaultMinSize(minHeight = DisclosureMinTouchHeight)
                .clickable(role = Role.Button, onClick = onToggleDetails)
                .testTag("setup-details")
                .semantics { stateDescription = detailState },
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(if (state.detailsExpanded) R.string.setup_hide_details else R.string.setup_details),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Icon(
            painterResource(R.drawable.ic_expand_more),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier =
                Modifier
                    .size(DisclosureChevronSize)
                    .rotate(if (state.detailsExpanded) EXPANDED_CHEVRON_ROTATION else 0f),
        )
    }
    if (state.detailsExpanded) {
        SetupDetails(state, onAction, onEdit)
        SetupAlternativeActions(state, onAction, onEdit)
    }
}

/** Renders the active setup surface body. */
@Composable
private fun SetupSurfaceBody(
    state: AccountSetupState,
    snapshot: OnboardingSnapshotFfi?,
    step: OnboardingStepStateFfi?,
    fields: SetupEditorFields?,
    randomName: (String?) -> String,
) {
    when (state.setupSurface()) {
        SetupSurface.Editor -> {
            val editor = checkNotNull(state.editor)
            Text(
                stringResource(
                    if (editor.action == OnboardingActionFfi.EDIT_PROFILE) {
                        R.string.setup_action_edit_profile
                    } else {
                        R.string.setup_action_edit_relays
                    },
                ),
                style = MaterialTheme.typography.titleLarge,
            )
            SetupEditorContent(editor, checkNotNull(fields), state.busy, randomName, step?.findings.orEmpty())
            state.relayRemovalIssue?.let { issue ->
                WhiteNoiseCallout(
                    text =
                        stringResource(
                            if (issue == RelayRemovalIssue.UNSAFE_DECLARATION) {
                                R.string.setup_repair_edit_unavailable
                            } else {
                                R.string.setup_add_relay_before_saving
                            },
                        ),
                    icon = R.drawable.ic_error,
                    isError = true,
                )
            }
        }
        SetupSurface.Ready -> SetupProgress(ready = true)
        SetupSurface.Progress -> {
            SetupProgress()
            if (snapshot != null && step != null) SetupOperationNotice(snapshot, step, showCancellation = true)
        }
        SetupSurface.Decision -> {
            if (step != null) {
                SetupDecisionHeading(state)
                SetupStepExplanation(state)
                SetupDecisionContent(state)
                SetupDirectRelayRemoval(state)
                if (snapshot?.proposal?.relayRepair != null &&
                    OnboardingActionFfi.APPROVE_REPAIR in step.actions
                ) {
                    Text(
                        stringResource(R.string.setup_relay_publication_scope),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

/** Names the single exact endpoint the pinned Remove action takes into native review. */
@Composable
private fun SetupDirectRelayRemoval(state: AccountSetupState) {
    val step = state.currentStep
    val endpoint = state.directRemovalEndpoint()
    if (state.snapshot == null || step == null || endpoint == null) return
    val displayLabels = setupRelayDisplayLabels(step.findings.mapNotNull { it.endpoint })
    Text(
        displayLabels[endpoint] ?: setupRelayDisplayName(endpoint),
        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
    )
    if (setupDecisionHeadingTitleRes(state) != R.string.setup_relay_retired_title) {
        Text(
            stringResource(setupFindingTitle(OnboardingIssueFfi.RETIRED_RELAY)),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    step.findings
        .filter { it.issue == OnboardingIssueFfi.RETIRED_RELAY && it.endpoint == endpoint }
        .distinct()
        .forEach { SetupFindingEvidence(it) }
}

/**
 * Separates connection failure from a decision that became stale. Resume is pinned with the other actions, except in
 * the editor, where it stays here so the keyboard keeps room for the field being edited.
 */
@Composable
private fun SetupErrors(
    state: AccountSetupState,
    onReconnect: () -> Unit,
) {
    if (state.showsSetupFailure) {
        WhiteNoiseCallout(
            text = stringResource(if (state.staleDecision) R.string.setup_stale else R.string.setup_retry_help),
            modifier = Modifier.testTag("setup-failure"),
            icon = R.drawable.ic_error,
            isError = true,
        )
        if (state.editor != null && state.snapshot?.ready != true) {
            WhiteNoiseOutlinedButton(
                onClick = onReconnect,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth().testTag("setup-resume-checks"),
            ) { Text(stringResource(R.string.setup_resume_checks)) }
        }
    }
}

/** Only native-offered actions are displayed; an empty follow list is never published by this flow. */
@Composable
private fun SetupDecisionContent(state: AccountSetupState) {
    val snapshot = state.snapshot ?: return
    state.currentStep?.let { step ->
        if (step.step == OnboardingStepFfi.PROFILE &&
            snapshot.proposal?.step != step.step &&
            OnboardingActionFfi.CONTINUE_WITHOUT in step.actions
        ) {
            Text(
                stringResource(R.string.setup_optional_profile_help),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SetupOperationNotice(snapshot, step)
        SetupStepFindings(state, snapshot, step)
        if (step.step == OnboardingStepFfi.SINGLE_DEVICE) {
            SetupSingleDeviceNotice(snapshot.singleDeviceNotice)
        }
        snapshot.proposal?.takeIf { it.step == step.step }?.let { proposal ->
            if (OnboardingActionFfi.APPROVE_REPAIR !in step.actions) {
                val publicationExplained = state.stepGuidance()?.problem == R.string.setup_problem_publication_failed
                val displayLabels = setupRelayDisplayLabels(step.findings.mapNotNull { it.endpoint })
                step.findings.distinct().forEach { finding ->
                    val summarized = publicationExplained && finding.issue == OnboardingIssueFfi.PUBLICATION_FAILED
                    SetupFindingContent(
                        finding,
                        showTitle = !summarized && !snapshot.deviceNoticeCovers(step.step, finding),
                        step = step.step,
                        displayLabels = displayLabels,
                    )
                }
            }
            SetupProposalContent(proposal, step.findings)
        }
    }
}

/** Keeps findings already summarized in the heading available under Details. */
@Composable
private fun SetupStepFindings(
    state: AccountSetupState,
    snapshot: OnboardingSnapshotFfi,
    step: OnboardingStepStateFfi,
) {
    if (step.step == OnboardingStepFfi.PROFILE || snapshot.proposal?.step == step.step) return
    val directRemovalEndpoint = state.directRemovalEndpoint()
    val deviceStep = step.step == OnboardingStepFfi.SINGLE_DEVICE
    val focusedTimeout = state.focusesRelayTimeout()
    val singleRetiredHeading =
        setupDecisionHeadingTitleRes(state) == R.string.setup_relay_retired_title &&
            step.hasSingleRetiredEndpointOnly()
    if (focusedTimeout) SetupRelayTimeoutHosts(step.findings)
    val displayLabels = setupRelayDisplayLabels(step.findings.mapNotNull { it.endpoint })
    step.findings
        .distinct()
        .filterNot { finding ->
            val routineDeviceNotice = deviceStep && state.routineDeviceNotice
            val directRemovalFinding =
                directRemovalEndpoint != null &&
                    finding.issue == OnboardingIssueFfi.RETIRED_RELAY &&
                    finding.endpoint == directRemovalEndpoint
            val summarizedTimeout = focusedTimeout && finding.issue == OnboardingIssueFfi.TIMED_OUT
            routineDeviceNotice || directRemovalFinding || summarizedTimeout
        }.forEach { finding ->
            val repeatedRetiredTitle = singleRetiredHeading && finding.issue == OnboardingIssueFfi.RETIRED_RELAY
            SetupFindingContent(
                finding,
                showTitle = !repeatedRetiredTitle && !snapshot.deviceNoticeCovers(step.step, finding),
                step = step.step,
                displayLabels = displayLabels,
            )
        }
}

/** Distinguishes a saved cancellation from an approved publication that must finish before cancellation. */
@Composable
private fun SetupOperationNotice(
    snapshot: OnboardingSnapshotFfi,
    step: OnboardingStepStateFfi,
    showCancellation: Boolean = false,
) {
    if (snapshot.cancellationPending) {
        if (showCancellation) SetupNotice(stringResource(R.string.setup_cancellation_saved_pending))
    } else if (snapshot.proposal?.step == step.step &&
        snapshot.proposal?.relayRepair?.mode != OnboardingRelayRepairModeFfi.MANUAL_REVIEW &&
        OnboardingActionFfi.APPROVE_REPAIR !in step.actions
    ) {
        SetupNotice(stringResource(R.string.setup_approval_saved_pending))
    }
}

/** State the discovery once, then explain what the user can do with their other devices. */
@Composable
private fun SetupSingleDeviceNotice(notice: OnboardingSingleDeviceNoticeFfi?) {
    val evidence = setupDeviceEvidence(notice)
    evidence?.let { SetupNotice(setupDeviceFinding(it)) }
    setupDeviceExplanation(evidence).forEach { Text(stringResource(it)) }
}

/** Shows usable relay routes and explains recommendation preservation versus custom replacement. */
@Composable
private fun SetupProposalContent(
    proposal: OnboardingRepairProposalFfi,
    findings: List<OnboardingFindingFfi>,
) {
    if (proposal.step == OnboardingStepFfi.PROFILE) {
        Text(stringResource(R.string.setup_profile_scope_help))
        proposal.profile?.let { profile ->
            EmojiLabel(profile.displayName.orEmpty())
            EmojiLabel(profile.about.orEmpty())
        }
    } else if (proposal.relayRepair != null) {
        // MDK built this on a check some source never answered, so approving it is the user's informed risk.
        if (proposal.inconclusive) SetupNotice(stringResource(R.string.setup_repair_inconclusive_warning))
        SetupRelayRepairContent(checkNotNull(proposal.relayRepair), findings)
    } else {
        if (proposal.inconclusive) SetupNotice(stringResource(R.string.setup_repair_inconclusive_warning))
        if (proposal.previousEventId != null) SetupNotice(stringResource(R.string.setup_replacement_warning))
        val listTitle =
            if (proposal.step == OnboardingStepFfi.INBOX_RELAYS) {
                R.string.setup_inbox_list
            } else {
                R.string.setup_read_list
            }
        val displayLabels = setupRelayDisplayLabels(proposal.readRelays + proposal.writeRelays)
        Text(stringResource(listTitle), style = MaterialTheme.typography.labelLarge)
        SetupNotice(
            proposal.readRelays
                .joinToString("\n") { displayLabels[it] ?: setupRelayDisplayName(it) }
                .ifEmpty { stringResource(R.string.setup_empty_list) },
        )
        if (proposal.step == OnboardingStepFfi.RELAYS) {
            Text(stringResource(R.string.setup_write_list), style = MaterialTheme.typography.labelLarge)
            SetupNotice(
                proposal.writeRelays
                    .joinToString("\n") { displayLabels[it] ?: setupRelayDisplayName(it) }
                    .ifEmpty { stringResource(R.string.setup_empty_list) },
            )
        }
    }
}

internal val setupEditorActions =
    setOf(
        OnboardingActionFfi.EDIT_PROFILE,
        OnboardingActionFfi.EDIT_RELAYS,
        OnboardingActionFfi.EDIT_DISCOVERY_RELAYS,
    )
