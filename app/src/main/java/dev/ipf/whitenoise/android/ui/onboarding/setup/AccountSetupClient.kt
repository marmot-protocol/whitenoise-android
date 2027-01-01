package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.AccountSetupDestinationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingFindingContextFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.marmotkit.OnboardingSubscription
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.whiteNoiseInboxRelays
import dev.ipf.whitenoise.android.state.whiteNoiseNip65Relays
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** A single native subscription, released only after its reader has been cancelled and drained. */
internal interface AccountSetupSubscription {
    /** Returns the subscription’s initial checkpoint without advancing its update stream. */
    fun snapshot(): OnboardingSnapshotFfi

    /** Suspends for the next native checkpoint and returns null when the stream ends. */
    suspend fun next(): OnboardingSnapshotFfi?

    /** Releases native resources off the UI dispatcher, including during reader cancellation. */
    suspend fun close()
}

/** Account-scoped protocol boundary; Android never persists a second setup journal. */
internal interface AccountSetupClient {
    /** Reads the authoritative checkpoint, or null for an account without interactive setup. */
    suspend fun snapshot(): OnboardingSnapshotFfi?

    /** Acquires an owned update stream that the controller must eventually close. */
    suspend fun subscribe(): AccountSetupSubscription

    /** Advances automatic checks until MDK requires a user decision. */
    suspend fun run(): OnboardingSnapshotFfi

    /** Dispatches a user decision with its reviewed proposal data and revision. */
    suspend fun execute(request: SetupRequest): OnboardingSnapshotFfi?

    /** Rechecks the failed checkpoint and foreground eligibility before issuing a serialized native retry. */
    suspend fun retryFailedCheck(
        request: SetupRequest,
        stillAllowed: () -> Boolean,
    ): OnboardingSnapshotFfi?

    /** Creates an unapproved relay preview without advancing optional setup decisions. */
    suspend fun previewRelayRepair(step: OnboardingStepFfi): OnboardingSnapshotFfi

    /** Releases only this exact undisplayed preview; native clients keep its read and cancel in one owned gate. */
    suspend fun discardOwnedRelayPreview(preview: OnboardingSnapshotFfi) = discardCurrentPreview(preview)

    /** Loads existing metadata so profile edits can preserve untouched fields. */
    suspend fun profile(): UserProfileMetadataFfi?

    /** Reads MDK's saved choice to keep this account's setup off public indexers; Android keeps no copy. */
    suspend fun selectedRelaysOnly(): Boolean

    /** Reads the relay roles for this account without starting another lookup. */
    suspend fun setupDestinations(): List<AccountSetupDestinationFfi>

    /** Writes a decision only while this mount still owns the account. */
    suspend fun changeDirectoryRestriction(restricted: Boolean)
}

/** The revision and recovery epoch identify the displayed decision, even when native state advances. */
internal data class SetupRequest(
    val revision: ULong,
    val step: OnboardingStepFfi,
    val action: OnboardingActionFfi,
    val readRelays: List<String> = emptyList(),
    val writeRelays: List<String> = emptyList(),
    val profile: UserProfileMetadataFfi? = null,
    val recoveryEpoch: String? = null,
    val resetRelays: Boolean = false,
)

/** Holds one runtime instance for its entire lifetime; replacement runtimes get a new client. */
@Suppress("TooManyFunctions") // One account's native setup boundary; each function is one MDK setup read or command.
internal class MarmotAccountSetupClient(
    private val marmot: MarmotInterface,
    private val account: String,
    private val withLifetime: suspend (suspend () -> OnboardingSnapshotFfi?) -> OnboardingSnapshotFfi? = { it() },
    private val withOwnedPreviewCleanup:
        suspend (suspend () -> OnboardingSnapshotFfi?) -> OnboardingSnapshotFfi? = withLifetime,
    private val reconnectSigner: suspend () -> Unit = {},
) : AccountSetupClient {
    private val defaults = AccountSetupDefaults(marmot, account)

    /** Reads native setup state away from the UI dispatcher. */
    override suspend fun snapshot(): OnboardingSnapshotFfi? =
        withContext(Dispatchers.IO) {
            marmot.onboardingSnapshot(account)
        }

    /** Reads the saved selected-relays-only choice away from the UI dispatcher. */
    override suspend fun selectedRelaysOnly(): Boolean =
        withContext(Dispatchers.IO) {
            marmot.accountSelectedRelaysOnly(account)
        }

    /** Includes relays already selected by an interrupted setup or an approved repair. */
    override suspend fun setupDestinations(): List<AccountSetupDestinationFfi> {
        var result: List<AccountSetupDestinationFfi>? = null
        withLifetime {
            result = withContext(Dispatchers.IO) { marmot.directoryPreview(account) }
            null
        }
        return checkNotNull(result)
    }

    /** Only this explicit decision can lift the restriction, even on a later login. */
    override suspend fun changeDirectoryRestriction(restricted: Boolean) {
        withLifetime {
            withContext(Dispatchers.IO) {
                marmot.setAccountSelectedRelaysOnly(account, restricted)
                null
            }
        }
    }

    /** Acquires the native stream on IO and releases it if cancellation discards delivery. */
    override suspend fun subscribe(): AccountSetupSubscription {
        var acquired: OnboardingSubscription? = null
        var delivered = false
        try {
            val result =
                withContext(Dispatchers.IO) {
                    val subscription = marmot.subscribeOnboarding(account).also { acquired = it }
                    val initial = subscription.snapshot()
                    object : AccountSetupSubscription {
                        /** Returns the initial snapshot captured when the native subscription was acquired. */
                        override fun snapshot() = initial

                        /**
                         * Forwards the cancellable native update stream without storing a second checkpoint
                         * history.
                         */
                        override suspend fun next() = withContext(Dispatchers.IO) { subscription.next() }

                        /** Releases the acquired native stream after the controller has drained its reader. */
                        override suspend fun close() {
                            withContext(NonCancellable + Dispatchers.IO) { subscription.close() }
                        }
                    }
                }
            delivered = true
            return result
        } finally {
            // withContext can discard its result when the caller is cancelled during dispatch back.
            if (!delivered) withContext(NonCancellable + Dispatchers.IO) { acquired?.close() }
        }
    }

    /** MDK filters implicit indexers on every run. An explicit relay edit would override that filtering. */
    override suspend fun run(): OnboardingSnapshotFfi =
        checkNotNull(
            withLifetime {
                withContext(Dispatchers.IO) {
                    defaults.advance(marmot.runOnboarding(account))
                }
            },
        )

    /** Loads metadata on IO before constructing a profile-edit proposal. */
    override suspend fun profile(): UserProfileMetadataFfi? =
        withContext(Dispatchers.IO) {
            marmot.userProfile(account)
        }

    /** Executes explicit decisions, then advances optional follows. */
    override suspend fun execute(request: SetupRequest): OnboardingSnapshotFfi? {
        // The signer UI waits outside the native lifetime; its registration adapter rechecks the runtime.
        if (request.action == OnboardingActionFfi.RECONNECT_SIGNER) {
            withLifetime { null }
            reconnectSigner()
        }
        return withLifetime {
            withContext(Dispatchers.IO) {
                val result = dispatch(request)
                val cancelledRelayDraft =
                    request.action == OnboardingActionFfi.CANCEL_REPAIR &&
                        request.step in setOf(OnboardingStepFfi.RELAYS, OnboardingStepFfi.INBOX_RELAYS)
                if (result == null || cancelledRelayDraft) result else defaults.advance(result)
            }
        }
    }

    /** Rechecks both the native checkpoint and the signer, which can change since the route mounted. */
    override suspend fun retryFailedCheck(
        request: SetupRequest,
        stillAllowed: () -> Boolean,
    ): OnboardingSnapshotFfi? =
        withLifetime {
            withContext(Dispatchers.IO) {
                val latest = marmot.onboardingSnapshot(account)
                if (latest?.allowsAutomaticRetry(account, request) == true &&
                    marmot.signsLocallyForSetup(account) &&
                    stillAllowed()
                ) {
                    defaults.advance(marmot.retryOnboardingStep(account, request.step))
                } else {
                    latest
                }
            }
        }

    /** Retains ownership until IO delivery succeeds, cleaning up previews discarded by cancellation. */
    override suspend fun previewRelayRepair(step: OnboardingStepFfi): OnboardingSnapshotFfi {
        var acquired: OnboardingSnapshotFfi? = null
        var delivered = false
        var failure: Exception? = null
        try {
            val preview =
                checkNotNull(
                    withLifetime {
                        withContext(Dispatchers.IO) {
                            marmot.proposeOnboardingRelayRepair(account, step).also { acquired = it }
                        }
                    },
                )
            delivered = true
            return preview
        } catch (expectedFailure: Exception) {
            failure = expectedFailure
            throw expectedFailure
        } finally {
            if (!delivered) acquired?.let { discardRelayPreview(it, failure) }
        }
    }

    /** A draining controller may discard its own preview, but never a newer native proposal. */
    override suspend fun discardOwnedRelayPreview(preview: OnboardingSnapshotFfi): OnboardingSnapshotFfi? =
        withOwnedPreviewCleanup {
            withContext(Dispatchers.IO) {
                val latest = marmot.onboardingSnapshot(account)
                if (preview.accountIdHex == account && latest != null && preview.isCurrentRelayPreview(latest)) {
                    marmot.cancelOnboardingRepair(account)
                } else {
                    null
                }
            }
        }

    /** Keeps full replacement an explicit action separate from the default native minimal preview. */
    private suspend fun proposeRelayRepair(request: SetupRequest): OnboardingSnapshotFfi =
        if (request.resetRelays) {
            marmot.proposeOnboardingRelays(
                account,
                request.step,
                if (request.step == OnboardingStepFfi.INBOX_RELAYS) whiteNoiseInboxRelays else whiteNoiseNip65Relays,
                if (request.step == OnboardingStepFfi.RELAYS) whiteNoiseNip65Relays else emptyList(),
            )
        } else {
            marmot.proposeOnboardingRelayRepair(account, request.step)
        }

    /**
     * Native can report a failed approval by saving the refusal checkpoint and throwing. Keep the more specific
     * checkpoint when it belongs to exactly the proposal the user tried to approve.
     */
    private suspend fun approveRepair(request: SetupRequest): OnboardingSnapshotFfi =
        runCatchingCancellable {
            marmot.approveSetupRepair(account, request.revision, request.recoveryEpoch)
        }.getOrElse { error ->
            val latest = runCatchingCancellable { marmot.onboardingSnapshot(account) }.getOrNull()
            if (latest?.reportsFailedApproval(account, request) == true) latest else throw error
        }

    /** Maps each explicit decision to the published native command. */
    private suspend fun dispatch(request: SetupRequest): OnboardingSnapshotFfi? =
        with(request) {
            when (action) {
                OnboardingActionFfi.RETRY -> marmot.retryOnboardingStep(account, step)
                OnboardingActionFfi.CONTINUE_WITHOUT -> marmot.continueOnboardingWithout(account, step)
                // A preview never signs; reset is a separately reviewed, explicit full replacement.
                OnboardingActionFfi.USE_RECOMMENDED_RELAYS, OnboardingActionFfi.REMOVE_UNUSABLE_RELAYS ->
                    proposeRelayRepair(request)
                OnboardingActionFfi.EDIT_RELAYS ->
                    marmot.proposeOnboardingRelays(
                        account,
                        step,
                        readRelays,
                        writeRelays,
                    )
                OnboardingActionFfi.EDIT_DISCOVERY_RELAYS ->
                    marmot.setOnboardingDiscoveryRelays(
                        account,
                        readRelays,
                    )
                OnboardingActionFfi.EDIT_PROFILE ->
                    marmot.proposeOnboardingProfile(
                        account,
                        requireNotNull(profile),
                    )
                OnboardingActionFfi.APPROVE_REPAIR -> approveRepair(request)
                OnboardingActionFfi.CANCEL_REPAIR -> marmot.cancelOnboardingRepair(account)
                OnboardingActionFfi.CONTINUE_ANYWAY ->
                    marmot.acknowledgeSetupSingleDevice(account, revision, recoveryEpoch)
                OnboardingActionFfi.RECONNECT_SIGNER -> {
                    marmot.retryOnboardingStep(account, step)
                }
                OnboardingActionFfi.CANCEL_ONBOARDING -> {
                    marmot.cancelOnboarding(account)
                    null
                }
                OnboardingActionFfi.EDIT_FOLLOWS ->
                    error("Follow-list publication is not part of imported-account setup")
            }
        }
}

/** Checks evidence from the current relay setup attempt, with the proposal invalidated before publication. */
internal fun OnboardingSnapshotFfi.reportsFailedApproval(
    account: String,
    request: SetupRequest,
): Boolean =
    accountIdHex == account &&
        recoveryEpoch == request.recoveryEpoch &&
        revision > request.revision &&
        proposal == null &&
        steps.any { step ->
            step.step == request.step &&
                step.status == OnboardingStatusFfi.RETRYABLE_FAILURE &&
                step.findings.any { it.context == OnboardingFindingContextFfi.REPAIR_APPROVAL }
        }

/** Binds repair consent to its displayed recovery attempt, preserving support for checkpoints without an epoch. */
internal suspend fun MarmotInterface.approveSetupRepair(
    account: String,
    revision: ULong,
    recoveryEpoch: String?,
): OnboardingSnapshotFfi =
    if (recoveryEpoch == null) {
        approveOnboardingRepair(account, revision)
    } else {
        approveOnboardingRepairInEpoch(account, revision, recoveryEpoch)
    }

/** Sends the single-device grant with the epoch from the same snapshot as the reviewed revision. */
internal suspend fun MarmotInterface.acknowledgeSetupSingleDevice(
    account: String,
    revision: ULong,
    recoveryEpoch: String?,
): OnboardingSnapshotFfi =
    if (recoveryEpoch == null) {
        acknowledgeOnboardingSingleDevice(account, revision)
    } else {
        acknowledgeOnboardingSingleDeviceInEpoch(account, revision, recoveryEpoch)
    }

/** Advances optional follow-list setup; relay publication always requires an explicit decision. */
internal class AccountSetupDefaults(
    private val marmot: MarmotInterface,
    private val account: String,
) {
    /** An empty lookup on the checked relays does not prove that an imported identity has no list. */
    suspend fun advance(initial: OnboardingSnapshotFfi): OnboardingSnapshotFfi {
        if (initial.ready || initial.cancellationPending || initial.proposal != null) {
            return initial
        }
        check(initial.accountIdHex == account)
        val step = AccountSetupState(snapshot = initial).currentStep
        return if (step?.step == OnboardingStepFfi.FOLLOWS && OnboardingActionFfi.CONTINUE_WITHOUT in step.actions) {
            marmot.continueOnboardingWithout(account, step.step)
        } else {
            initial
        }
    }
}
