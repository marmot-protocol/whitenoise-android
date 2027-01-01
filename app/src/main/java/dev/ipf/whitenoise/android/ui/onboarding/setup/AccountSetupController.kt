package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingRelayRepairFfi
import dev.ipf.marmotkit.OnboardingSingleDeviceNoticeFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.marmotkit.OnboardingStepStateFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.canonicalNpubFromHex
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/** Screen-only drafts survive rotation and signer handoff within this process; MDK owns all durable progress. */
internal data class SetupEditor(
    val revision: ULong,
    val step: OnboardingStepFfi,
    val action: OnboardingActionFfi,
    val reads: String = "",
    val writes: String = "",
    val displayName: String = "",
    val about: String = "",
    val originalProfile: UserProfileMetadataFfi? = null,
    val displayNameEdited: Boolean = false,
    val aboutEdited: Boolean = false,
    val originalReads: String = "",
    val originalWrites: String = "",
    val relayDeclaration: OnboardingRelayRepairFfi? = null,
    val recoveryEpoch: String? = null,
)

/** Immutable presentation envelope around the authoritative native snapshot. */
internal enum class RelayRemovalIssue { UNSAFE_DECLARATION, ADD_REQUIRED_RELAY }

internal data class AccountSetupState(
    val snapshot: OnboardingSnapshotFfi? = null,
    val busy: Boolean = false,
    val disconnected: Boolean = false,
    val error: Boolean = false,
    val staleDecision: Boolean = false,
    val editor: SetupEditor? = null,
    val detailsExpanded: Boolean = false,
    val relayRemovalIssue: RelayRemovalIssue? = null,
    val removalReview: Boolean = false,
    /** MDK's saved choice to keep setup off public indexers, read on each mount; null until read or if unreadable. */
    val selectedRelaysOnly: Boolean? = null,
    /** Cached display name for this account when known; falls back to shortened npub instead of raw hex. */
    val accountDisplayName: String? = null,
) {
    val accountLabel: String
        get() {
            val proposedName = snapshot?.proposal?.profile?.displayName
            val named = accountDisplayName?.takeIf { it.isNotBlank() } ?: proposedName?.takeIf { it.isNotBlank() }
            if (named != null) return named
            val hex = snapshot?.accountIdHex ?: return ""
            return canonicalNpubFromHex(hex)?.let { IdentityFormatter.short(it, prefix = 12, suffix = 6) }
                ?: IdentityFormatter.short(hex)
        }

    val completedSteps: Int
        get() =
            snapshot?.steps?.count {
                it.status == OnboardingStatusFfi.PASSED || it.status == OnboardingStatusFfi.SKIPPED
            } ?: 0

    val currentStep: OnboardingStepStateFfi?
        get() {
            val current = snapshot ?: return null
            val cancellation =
                current.steps.firstOrNull {
                    current.cancellationPending && OnboardingActionFfi.CANCEL_ONBOARDING in it.actions
                }
            // A cleanup proposal can belong to a step which is already marked Passed.
            val relayProposal = current.proposal?.takeIf { it.relayRepair != null && it.step in relaySetupSteps }
            val proposedStep = current.steps.firstOrNull { it.step == relayProposal?.step }
            return cancellation ?: proposedStep ?: current.steps.firstOrNull {
                it.status != OnboardingStatusFfi.PASSED && it.status != OnboardingStatusFfi.SKIPPED
            }
        }
}

/** Serializes user decisions and fences callbacks to one account and runtime generation. */
internal class AccountSetupController(
    val account: String,
    private val client: AccountSetupClient,
    parentScope: CoroutineScope,
    private val isCurrent: () -> Boolean,
    /** Activates this account and reports whether it did; a declined activation stays retryable (#3697). */
    private val onReady: suspend () -> Boolean,
    private val onCancelled: () -> Unit,
    /** Emits each time usable internet returns. */
    connectivityRestored: Flow<Long> = emptyFlow(),
    private val automaticRetryAllowed: () -> Boolean = { true },
    /**
     * Durably persists the post-setup link offer before acknowledging a completed routine single-device check.
     * Returning false aborts acknowledgement so process death cannot lose the offer.
     */
    private val onBeforeAutoAcknowledgeSingleDevice: suspend (OnboardingSingleDeviceNoticeFfi) -> Boolean = { true },
    private val accountDisplayName: () -> String? = { null },
) {
    private val lifetime = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifetime)
    private val mutableState = MutableStateFlow(AccountSetupState(accountDisplayName = accountDisplayName()))
    val state = mutableState.asStateFlow()
    private var reader: Job? = null
    private val automation = AccountSetupAutomation()
    private var readinessDelivered = false
    val foregroundRetry = SetupForegroundRetry(::retryFailedCheck)

    /** Optional remote-signer browser-approval bridge bound by [AccountSetupCoordinator]. */
    internal var signerApproval: SetupSignerApprovalPort? = null

    init {
        scope.launch {
            state.collect { current ->
                if (isCurrent()) {
                    automation.advance(
                        current,
                        acknowledgeSingleDevice = { snapshot ->
                            val decisionKey = snapshot.revision to snapshot.recoveryEpoch
                            val request =
                                SetupRequest(
                                    revision = snapshot.revision,
                                    step = OnboardingStepFfi.SINGLE_DEVICE,
                                    action = OnboardingActionFfi.CONTINUE_ANYWAY,
                                    recoveryEpoch = snapshot.recoveryEpoch,
                                )
                            if (!mutableState.canAct(request, account, isCurrent())) {
                                automation.clearAcknowledged(decisionKey)
                            } else {
                                operate {
                                    client.autoAcknowledgeSingleDevice(
                                        request = request,
                                        account = account,
                                        state = mutableState,
                                        isCurrent = isCurrent,
                                        accept = ::accept,
                                        onBeforeAck = onBeforeAutoAcknowledgeSingleDevice,
                                        onCancelled = onCancelled,
                                        onAborted = { automation.clearAcknowledged(decisionKey) },
                                    )
                                }
                            }
                        },
                        openChats = ::openChats,
                    )
                }
            }
        }
        scope.launch { connectivityRestored.collect { retryFailedCheck() } }
    }

    /** Keeps diagnostics and secondary controls out of the default decision screen. */
    fun toggleDetails() {
        mutableState.value = mutableState.value.copy(detailsExpanded = !mutableState.value.detailsExpanded)
    }

    /** Cancels and drains commands/readers before the owning runtime can be released. */
    suspend fun close() {
        lifetime.cancelAndJoin()
    }

    /** Preview only the destinations belonging to this mount. */
    val setupDestinations = client::setupDestinations

    /** Accept the request before the dialog exits, or leave the draft open if another operation won. */
    fun reconnect(change: Boolean? = null): Boolean {
        if (change != null && state.value.selectedRelaysOnly != !change) return false
        return operate {
            if (change != null) client.changeDirectoryRestriction(change)
            automation.clearAcknowledged()
            reader?.cancelAndJoin()
            // Read MDK's saved choice on every mount, so a resumed or restarted setup shows the one MDK enforces.
            val restricted = runCatchingCancellable { client.selectedRelaysOnly() }.getOrNull()
            mutableState.value = mutableState.value.copy(selectedRelaysOnly = restricted)
            val subscription = client.subscribe()
            reader =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        accept(subscription.snapshot())
                        mutableState.value = mutableState.value.copy(disconnected = false)
                        while (isCurrent()) {
                            val next = subscription.next() ?: break
                            accept(next)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (isCurrent()) mutableState.value = mutableState.value.copy(error = true)
                    } finally {
                        subscription.close()
                        if (isCurrent()) mutableState.value = mutableState.value.copy(disconnected = true)
                    }
                }
            accept(client.run())
        }
    }

    /**
     * Rechecks readiness even when the ready stream already terminated, and activates the account. Only
     * a successful activation suppresses later attempts.
     */
    fun openChats() {
        operate {
            val latest = client.snapshot()
            if (latest != null) accept(latest)
            val readyForThisAccount =
                latest?.let {
                    it.ready &&
                        it.accountIdHex == account &&
                        !it.cancellationPending &&
                        it.revision == mutableState.value.snapshot?.revision
                } == true
            if (readyForThisAccount && isCurrent() && !readinessDelivered) {
                // Latch only a real activation: a normally declined one must leave Open Chats retryable.
                readinessDelivered = onReady()
            }
        }
    }

    /** Makes one automatic attempt for this wake, leaving Try again available on a transient failure. */
    fun retryFailedCheck() {
        if (!automaticRetryAllowed()) return
        val request = mutableState.value.retryableCheckRequest() ?: return
        operate {
            val result = runCatchingCancellable { client.retryFailedCheck(request, automaticRetryAllowed) }
            val latest = result.getOrElse { runCatchingCancellable { client.snapshot() }.getOrNull() }
            latest?.let(::accept)
            val status = mutableState.value.currentStep?.status
            // Native may have reset the step before the connection failed. Resume can advance it again.
            val interruptedCheck = status == OnboardingStatusFfi.PENDING || status == OnboardingStatusFfi.CHECKING
            if (result.isFailure && interruptedCheck) result.getOrThrow()
        }
    }

    /** Rejects repeated taps and stale rendered actions before issuing any protocol mutation. */
    fun submit(request: SetupRequest) {
        if (!mutableState.canAct(request, account, isCurrent())) return
        if (request.action == OnboardingActionFfi.EDIT_RELAYS &&
            mutableState.value.editor?.canReviewRelayEdit != true
        ) {
            return
        }
        operate {
            val latest = client.snapshot()
            if (latest == null || !latest.matchesDecision(account, request)) {
                latest?.let(::accept)
                mutableState.value = mutableState.value.copy(staleDecision = true)
            } else {
                val result = client.execute(request)
                if (result == null) {
                    if (isCurrent()) onCancelled()
                } else {
                    accept(result)
                    mutableState.value =
                        mutableState.value.copy(
                            editor = null,
                            detailsExpanded = false,
                            relayRemovalIssue = null,
                            removalReview = false,
                        )
                }
            }
        }
    }

    /** Loads authoritative relay/profile data before exposing an editor; failures never create an empty replacement. */
    fun edit(
        step: OnboardingStepFfi,
        action: OnboardingActionFfi,
        revision: ULong,
        endpoint: String? = null,
        recoveryEpoch: String? = mutableState.value.snapshot?.recoveryEpoch,
    ) {
        val request = SetupRequest(revision, step, action, recoveryEpoch = recoveryEpoch)
        if (!mutableState.canAct(request, account, isCurrent())) return
        if (endpoint == null) {
            operate { client.loadSetupEditor(request, mutableState, account, isCurrent, ::accept) }
        } else {
            val displayed = mutableState.value.snapshot
            if (displayed != null && mutableState.value.matchesRenderedRelayRemoval(request, endpoint)) {
                operate {
                    AccountSetupRelayRemoval(client, account, isCurrent, mutableState, ::accept)
                        .prepare(request, displayed, endpoint)
                }
            }
        }
    }

    /** Updates only the draft associated with the currently displayed editor. */
    fun updateEditor(editor: SetupEditor) {
        val previous = mutableState.value.editor ?: return
        if (!isCurrent() || mutableState.value.busy) return
        if (previous.revision == editor.revision &&
            mutableState.value.snapshot?.revision == editor.revision &&
            previous.recoveryEpoch == editor.recoveryEpoch
        ) {
            mutableState.value =
                mutableState.value.copy(
                    editor =
                        editor.copy(
                            displayNameEdited =
                                previous.displayNameEdited || editor.displayName != previous.displayName,
                            aboutEdited = previous.aboutEdited || editor.about != previous.about,
                        ),
                    relayRemovalIssue = null,
                )
        }
    }

    /** Discards the editor's native preview before returning to relay choices; failed cleanup stays retryable. */
    fun dismissEditor() {
        val current = mutableState.value
        if (current.busy || !isCurrent()) return
        val preview = current.snapshot.takeIf { current.editor?.action == OnboardingActionFfi.EDIT_RELAYS }
        if (preview == null) {
            mutableState.value = current.copy(editor = null, relayRemovalIssue = null)
        } else {
            operate {
                val latest = client.discardRelayPreview(preview) ?: client.snapshot()
                latest?.let(::accept)
                if (isCurrent()) mutableState.value = mutableState.value.copy(editor = null, relayRemovalIssue = null)
            }
        }
    }

    /** Owns one foreground operation at a time without logging keys or raw engine errors. */
    private fun operate(block: suspend () -> Unit): Boolean {
        if (!isCurrent() || !lifetime.isActive || mutableState.value.busy) return false
        mutableState.value = mutableState.value.copy(busy = true, error = false, staleDecision = false)
        scope.launch {
            try {
                block()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (isCurrent()) mutableState.value = mutableState.value.copy(error = true)
            } finally {
                if (isCurrent()) mutableState.value = mutableState.value.copy(busy = false)
            }
        }
        return true
    }

    /** Ignores callbacks from another account or an earlier persisted revision. */
    private fun accept(snapshot: OnboardingSnapshotFfi) {
        if (!isCurrent() || snapshot.accountIdHex != account) return
        val current = mutableState.value
        if (snapshot.revision >= (current.snapshot?.revision ?: 0uL)) {
            mutableState.value =
                current.copy(
                    snapshot = snapshot,
                    editor =
                        current.editor?.takeIf {
                            it.revision == snapshot.revision &&
                                it.recoveryEpoch == snapshot.recoveryEpoch
                        },
                )
        }
    }
}

/** Grants must match the reviewed recovery epoch as well as the proposal or checkpoint revision. */
internal fun OnboardingSnapshotFfi.matchesDecision(
    account: String,
    request: SetupRequest,
): Boolean {
    val actions =
        steps
            .firstOrNull { it.step == request.step }
            ?.actions
            .orEmpty()
    val expectedRevision =
        if (request.action == OnboardingActionFfi.APPROVE_REPAIR) {
            proposal?.takeIf { it.step == request.step }?.revision
        } else {
            revision
        }
    val grantsConsent =
        request.action == OnboardingActionFfi.APPROVE_REPAIR ||
            request.action == OnboardingActionFfi.CONTINUE_ANYWAY
    val requiresEpoch = grantsConsent || request.action in setupEditorActions
    val epochMatches = (!requiresEpoch && request.recoveryEpoch == null) || request.recoveryEpoch == recoveryEpoch
    val editsTypedPreview =
        request.action == OnboardingActionFfi.EDIT_RELAYS &&
            proposal?.step == request.step &&
            proposal?.relayRepair != null &&
            OnboardingActionFfi.APPROVE_REPAIR in actions
    return accountIdHex == account &&
        (request.action in actions || editsTypedPreview) &&
        request.revision == expectedRevision &&
        epochMatches
}

/** Converts an editor draft into a proposal request without approving publication. */
internal fun SetupEditor.request(): SetupRequest {
    val editor = this
    val profile = editor.originalProfile ?: UserProfileMetadataFfi(null, null, null, null, null, null, null)
    return SetupRequest(
        editor.revision,
        editor.step,
        editor.action,
        recoveryEpoch = editor.recoveryEpoch,
        readRelays =
            editor.reads
                .lines()
                .map(String::trim)
                .filter(String::isNotEmpty),
        writeRelays =
            editor.writes
                .lines()
                .map(String::trim)
                .filter(String::isNotEmpty),
        profile =
            profile.copy(
                displayName = if (editor.displayNameEdited) editor.displayName.trim() else profile.displayName,
                about = if (editor.aboutEdited) editor.about.trim() else profile.about,
            ),
    )
}

/** Exact rendered grant and finding stay bound to the selected retired endpoint. */
private fun AccountSetupState.matchesRenderedRelayRemoval(
    request: SetupRequest,
    endpoint: String,
): Boolean {
    val selected = currentStep ?: return false
    val validTarget = request.action == OnboardingActionFfi.EDIT_RELAYS && endpoint.isNotBlank()
    val matchingStep = selected.step == request.step
    val matchingFinding =
        selected.findings.any {
            it.issue == OnboardingIssueFfi.RETIRED_RELAY &&
                it.endpoint == endpoint &&
                OnboardingActionFfi.EDIT_RELAYS in it.actions
        }
    return validTarget && matchingStep && matchingFinding
}

/**
 * Persists any link offer from the completed device discovery BEFORE acknowledging the routine single-device
 * check, so process death between acknowledgement and opening Chats never loses the offer.
 */
@Suppress("LongParameterList")
private suspend fun AccountSetupClient.autoAcknowledgeSingleDevice(
    request: SetupRequest,
    account: String,
    state: MutableStateFlow<AccountSetupState>,
    isCurrent: () -> Boolean,
    accept: (OnboardingSnapshotFfi) -> Unit,
    onBeforeAck: suspend (OnboardingSingleDeviceNoticeFfi) -> Boolean,
    onCancelled: () -> Unit,
    onAborted: () -> Unit,
) {
    var settled = false
    try {
        val latest = snapshot()
        val latestNotice = latest?.singleDeviceNotice
        val stillAutoAck =
            latest != null &&
                AccountSetupState(snapshot = latest).autoAcknowledgeSingleDevice &&
                latest.matchesDecision(account, request)
        if (!stillAutoAck || latestNotice == null) {
            latest?.let(accept)
            if (latest == null || !latest.matchesDecision(account, request)) {
                state.value = state.value.copy(staleDecision = true)
            }
            return
        }
        if (!onBeforeAck(latestNotice)) {
            state.value = state.value.copy(error = true)
            return
        }
        val result = execute(request)
        if (result == null) {
            if (isCurrent()) onCancelled()
        } else {
            accept(result)
            state.value =
                state.value.copy(
                    editor = null,
                    detailsExpanded = false,
                    relayRemovalIssue = null,
                    removalReview = false,
                )
        }
        settled = true
    } finally {
        if (!settled) onAborted()
    }
}

/** Keeps a long-lived editor request inside the controller's serialized operation without adding controller state. */
private suspend fun AccountSetupClient.loadSetupEditor(
    request: SetupRequest,
    state: MutableStateFlow<AccountSetupState>,
    account: String,
    isCurrent: () -> Boolean,
    accept: (OnboardingSnapshotFfi) -> Unit,
) {
    val latest = snapshot()
    if (latest == null || !latest.matchesDecision(account, request)) {
        latest?.let(accept)
        state.value = state.value.copy(staleDecision = true)
    } else if (request.action == OnboardingActionFfi.EDIT_RELAYS) {
        val discarded =
            installRelayPreview(request.step) { preview ->
                val editor = preview.relayEditor(request)
                val matchesLoad = preview.matchesRelayEditorLoad(account, request, state.value.snapshot)
                if (!isCurrent() || !matchesLoad) {
                    false
                } else {
                    accept(preview)
                    state.value = state.value.copy(editor = editor)
                    true
                }
            }
        discarded?.let(accept)
    } else {
        val existing = state.value.editor
        val profile = if (request.action == OnboardingActionFfi.EDIT_PROFILE) profile() else null
        val currentRevision = state.value.snapshot?.revision == request.revision
        val currentEpoch = state.value.snapshot?.recoveryEpoch == request.recoveryEpoch
        if (isCurrent() && currentRevision && currentEpoch) {
            state.value = state.value.copy(editor = existing.forRequest(request, profile))
        }
    }
}

/** Checks the rendered native decision before entering the controller's single-flight operation. */
private fun MutableStateFlow<AccountSetupState>.canAct(
    request: SetupRequest,
    account: String,
    isCurrent: Boolean,
): Boolean {
    val current = value
    val snapshot = current.snapshot
    if (!isCurrent || current.busy || snapshot == null) return false
    val valid = snapshot.matchesDecision(account, request)
    if (!valid) value = current.copy(staleDecision = true)
    return valid
}

/** Projects only a matching native relay proposal into an editor bound to that preview's revision and epoch. */
internal fun OnboardingSnapshotFfi.relayEditor(request: SetupRequest): SetupEditor {
    val repair = checkNotNull(proposal?.takeIf { it.step == request.step }?.relayRepair)
    return SetupEditor(revision, request.step, request.action, recoveryEpoch = recoveryEpoch)
        .withRelayDeclaration(repair)
}

/** Reuses a current draft or prefills profile metadata without losing fields the editor does not expose. */
private fun SetupEditor?.forRequest(
    request: SetupRequest,
    profile: UserProfileMetadataFfi?,
): SetupEditor =
    this?.takeIf { it.step == request.step && it.action == request.action }?.copy(revision = request.revision)
        ?: SetupEditor(
            request.revision,
            request.step,
            request.action,
            displayName = profile?.displayName ?: profile?.name.orEmpty(),
            about = profile?.about.orEmpty(),
            originalProfile = profile,
            recoveryEpoch = request.recoveryEpoch,
        )

/** Delivers one wake per observed background transition of this retained controller. */
internal class SetupForegroundRetry(
    private val retry: () -> Unit,
) {
    private var backgrounded = false

    /** Records a warm return even if the Activity is recreated in the same process. */
    fun onBackgrounded() {
        backgrounded = true
    }

    /** Delivers a wake after an observed stop. A newly mounted controller starts without one. */
    fun onForegrounded() {
        if (!backgrounded) return
        backgrounded = false
        retry()
    }
}
