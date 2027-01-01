package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ExternalAccountSignerFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.AmberSignerController
import dev.ipf.whitenoise.android.amber.PendingSignerBinding
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.onboarding.setup.AccountSetupCoordinator
import dev.ipf.whitenoise.android.ui.onboarding.setup.markPendingForAccount
import dev.ipf.whitenoise.android.ui.onboarding.setup.prepareBeforeCheckpointPersistence
import dev.ipf.whitenoise.android.ui.onboarding.setup.savedSelectedRelaysOnly
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Callbacks [AppIdentityImport] needs from the process-wide app state; every read is live at call time. */
@Suppress("TooManyFunctions") // Process-wide state bridge for identity import, recovery, and wipe gating.
internal interface AppIdentityImportHost {
    val runtimeGeneration: Int

    /** Isolated sign-in tests replace only the signer round trip. */
    val amberPublicKeyRequest: () -> AmberPublicKeyResult
    val accountSession: AppAccountSessionCoordinator
    val accountSetup: AccountSetupCoordinator

    /** Where an entered key is recorded as a saved copy, so a later wipe needs no backup step (#6379). */
    val privateKeyReminders: PrivateKeyReminders

    /** The current runtime, failing like any native call when none is initialized. */
    fun marmot(): MarmotInterface

    /** The current runtime without requiring one. */
    fun marmotOrNull(): MarmotInterface?

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    suspend fun <T> withAccountLifetime(block: suspend () -> T): T

    /** Finishes or blocks interrupted wipes before a sign-in can restore a wiped account's label. */
    suspend fun settleInterruptedWipes()

    suspend fun refreshAccounts()

    suspend fun activateAccountSession(request: AccountSessionActivationRequest): AccountSessionActivationReceipt?

    suspend fun refreshLocalNotificationSettings()

    /** Announces the saved identity and moves to Ready when it opened. */
    fun presentImportedIdentity(opened: Boolean)

    fun warmProfile(accountIdHex: String)

    fun rememberRemoteSignerAccount(
        accountIdHex: String,
        remote: Boolean,
    )

    /** Shows a cancelled notice for a signer rejection, otherwise logs and presents the sign-in failure. */
    fun presentAmberSignInFailure(error: Throwable)
}

/**
 * Owns direct identity import, consent-gated setup recovery and Amber (NIP-55) login that
 * [WhiteNoiseAppState] used to hold inline. Account activation, sign-out and wipe stay in the host.
 */
@Suppress("TooManyFunctions") // One cohesive sign-in owner; each function is one import or login step.
internal class AppIdentityImport(
    private val identityLoginCalls: IdentityLoginCalls?,
    private val amberSigner: AmberSignerController,
    private val marmotIoDispatcher: CoroutineDispatcher,
    private val host: AppIdentityImportHost,
) {
    // Which of the two sequential signer round-trips the Amber sign-in is
    // waiting on (1 = identity request, 2 = identity proof), or null when
    // idle. The prompts are protocol-sequential — the proof can't be built
    // before the signer reveals which key signs it — so the fix for the
    // "sign-in hangs" perception is telling the user where they are.
    var amberSignInStage by mutableStateOf<Int?>(null)
        private set

    /**
     * Reports how the import ended. Failures are reported to the caller (not
     * toasted from here) so the identity-entry form can show a readable inline
     * error next to the field — the raw engine message only goes to the debug
     * log. Staged setup and legacy login both carry [selectedRelaysOnly].
     */
    @Suppress("TooGenericExceptionCaught") // Failures map to a user-facing outcome; cancellation is rethrown.
    internal suspend fun importIdentity(
        identity: String,
        selectedRelaysOnly: Boolean = false,
    ): IdentityImportOutcome {
        val trimmed = identity.trim()
        if (!permitsDirectIdentityImport(trimmed)) return IdentityImportOutcome.Failed
        return try {
            // Read without requiring a runtime, so an injected login seam reaches its engine calls unchanged.
            val originRuntime = host.marmotOrNull()
            val originEpoch = host.runtimeGeneration
            val originSelection = host.accountSession.handoff.capture()
            val ownsOrigin = {
                host.runtimeGeneration == originEpoch &&
                    host.marmotOrNull() === originRuntime &&
                    host.accountSession.handoff.isCurrent(originSelection)
            }
            host.settleInterruptedWipes()
            val setup = beginIdentitySetup(trimmed, originRuntime, originEpoch, ownsOrigin, selectedRelaysOnly)
            if (setup != null) {
                recordEnteredKey(setup.accountIdHex)
                IdentityImportOutcome.SetupStarted
            } else {
                val summary = engineLogin(trimmed, selectedRelaysOnly, ownsOrigin)
                recordEnteredKey(summary.accountIdHex)
                activateImportedIdentity(summary, originRuntime, originEpoch, originSelection)
            }
        } catch (error: Throwable) {
            rethrowIfCancellation(error)
            logRedactedIdentityFailure("identity import", error)
            identityImportOutcome(error)
        }
    }

    /**
     * Consent-gated recovery for an account whose pre-journal setup left an
     * ambiguous partial shape behind. Reachable only after the engine reported
     * [IdentityImportOutcome.SetupRecoveryRequired] and the user affirmed that
     * an already-published KeyPackage may be left orphaned — the engine refuses
     * the rotation without that acknowledgement, so it is never inferred here.
     *
     * The one-call engine API clears the partial shape and retries login
     * itself, so no separate reset step is issued. The retried login carries
     * [selectedRelaysOnly].
     */
    @Suppress("TooGenericExceptionCaught") // Failures map to a user-facing outcome; cancellation is rethrown.
    internal suspend fun recoverIncompleteIdentitySetup(
        identity: String,
        selectedRelaysOnly: Boolean = false,
    ): IdentityImportOutcome {
        val trimmed = identity.trim()
        if (!permitsDirectIdentityImport(trimmed)) return IdentityImportOutcome.Failed
        return try {
            val originRuntime = host.marmotOrNull()
            val originEpoch = host.runtimeGeneration
            val originSelection = host.accountSession.handoff.capture()
            val ownsOrigin = {
                host.runtimeGeneration == originEpoch &&
                    host.marmotOrNull() === originRuntime &&
                    host.accountSession.handoff.isCurrent(originSelection)
            }
            host.settleInterruptedWipes()
            val summary = engineRecoveringLogin(trimmed, selectedRelaysOnly, ownsOrigin)
            recordEnteredKey(summary.accountIdHex)
            activateImportedIdentity(summary, originRuntime, originEpoch, originSelection)
        } catch (error: Throwable) {
            rethrowIfCancellation(error)
            logRedactedIdentityFailure("identity setup recovery", error)
            identityImportOutcome(error)
        }
    }

    /**
     * MDK accepted the key the person just entered for [accountIdHex], so a copy exists outside the app and a later
     * wipe needs no backup step (#6379). One-tap reactivation of a signed-out account enters no key and keeps the
     * recorded stage.
     */
    private fun recordEnteredKey(accountIdHex: String) = host.privateKeyReminders.markKeySaved(accountIdHex)

    /** The import's captured runtime, failing like any native call when the import started without one. */
    @Suppress("MaxLineLength")
    private fun requireImportRuntime(runtime: MarmotInterface?): MarmotInterface = requireNotNull(runtime) { "Marmot is not initialized" }

    /**
     * Only MDK's explicit legacy-account refusal retains the consent-gated old login path. Staged setup carries
     * [selectedRelaysOnly].
     */
    private suspend fun beginIdentitySetup(
        nsec: String,
        originRuntime: MarmotInterface?,
        originEpoch: Int,
        ownsOrigin: () -> Boolean,
        selectedRelaysOnly: Boolean,
    ): OnboardingSnapshotFfi? {
        identityLoginCalls?.let { calls ->
            val snapshot =
                host.withAccountLifetime {
                    if (!ownsOrigin()) throw CancellationException("Import origin was replaced")
                    calls.beginOnboarding(nsec, selectedRelaysOnly)
                }
            snapshot?.let {
                val runtime = requireImportRuntime(originRuntime)
                host.accountSetup.open(it, runtime, originEpoch, ownsOrigin)
            }
            return snapshot
        }
        return try {
            host.accountSetup.begin(nsec, ownsOrigin, selectedRelaysOnly)
        } catch (_: MarmotKitException.OnboardingActionUnavailable) {
            // An unfinished interactive checkpoint is returned by begin, never routed here.
            // MDK also rejects legacy login for interactive ownership as a second barrier.
            null
        }
    }

    /**
     * Imports an identity with public NIP-65 defaults and White Noise key-package and inbox routes, keeping
     * [selectedRelaysOnly].
     */
    private suspend fun engineLogin(
        nsec: String,
        selectedRelaysOnly: Boolean,
        ownsOrigin: () -> Boolean,
    ): AccountSummaryFfi =
        host.withAccountLifetime {
            if (!ownsOrigin()) throw CancellationException("Import origin was replaced")
            engineLoginLocked(nsec, selectedRelaysOnly)
        }

    /** Runs the legacy login inside the account lifetime that [engineLogin] holds. */
    private suspend fun engineLoginLocked(
        nsec: String,
        selectedRelaysOnly: Boolean,
    ): AccountSummaryFfi {
        val relays = MarmotClient.bootstrapRelays
        val injected = identityLoginCalls
        if (injected != null) return injected.login(nsec, whiteNoiseNip65Relays, relays, selectedRelaysOnly)
        return host.marmotIo { login(nsec, whiteNoiseNip65Relays, relays, whiteNoiseInboxRelays, selectedRelaysOnly) }
    }

    /**
     * Recovers an incomplete setup only after the consent prompt confirms the invitation-key risk.
     * The acknowledgement is constant; recovery keeps the same NIP-65 and inbox defaults, and [selectedRelaysOnly],
     * as login.
     */
    private suspend fun engineRecoveringLogin(
        nsec: String,
        selectedRelaysOnly: Boolean,
        ownsOrigin: () -> Boolean,
    ): AccountSummaryFfi =
        host.withAccountLifetime {
            if (!ownsOrigin()) throw CancellationException("Import origin was replaced")
            engineRecoveringLoginLocked(nsec, selectedRelaysOnly)
        }

    /** Runs consented recovery inside the account lifetime that [engineRecoveringLogin] holds. */
    private suspend fun engineRecoveringLoginLocked(
        nsec: String,
        selectedRelaysOnly: Boolean,
    ): AccountSummaryFfi {
        val relays = MarmotClient.bootstrapRelays
        val injected = identityLoginCalls
        if (injected != null) {
            return injected.loginRecoveringIncompleteSetup(
                nsec,
                whiteNoiseNip65Relays,
                relays,
                acknowledgePossibleKeyPackageOrphan = true,
                selectedRelaysOnly = selectedRelaysOnly,
            )
        }
        return host.marmotIo {
            loginRecoveringIncompleteSetup(
                nsec,
                whiteNoiseNip65Relays,
                relays,
                acknowledgePossibleKeyPackageOrphan = true,
                inboxRelays = whiteNoiseInboxRelays,
                selectedRelaysOnly = selectedRelaysOnly,
            )
        }
    }

    /**
     * Pending setup keeps its route; only a completed activation receipt can announce an imported identity.
     * An import that started without a runtime fails its ownership check like any native call.
     */
    internal suspend fun activateImportedIdentity(
        summary: AccountSummaryFfi,
        expectedRuntime: MarmotInterface?,
        expectedEpoch: Int,
        expectedSelection: Long? = null,
    ): IdentityImportOutcome {
        val runtime = requireImportRuntime(expectedRuntime)
        val ownsRuntime = { host.runtimeGeneration == expectedEpoch && host.marmotOrNull() === runtime }
        host.withAccountLifetime {
            if (!ownsRuntime()) throw CancellationException("Import runtime was replaced")
            host.marmotIo { enforceAppOwnedAttachmentAcquisitionPolicy(listOf(summary.label)) }
        }
        host.refreshAccounts()
        requireCurrentImportSelection(expectedSelection)
        var refusedSelection: Long? = null
        val receipt =
            host.activateAccountSession(
                AccountSessionActivationRequest(
                    summary.label,
                    shouldActivate = ownsRuntime,
                    onStoredStartupRefused = { refusedSelection = it },
                ),
            )
        refusedSelection?.let { generation ->
            requireCurrentImportSelection(generation, ownsRuntime())
            return IdentityImportOutcome.SavedNotOpened
        }
        if (receipt != null) {
            host.accountSession.finishImportedIdentity(
                receipt = receipt,
                refreshSettings = host::refreshLocalNotificationSettings,
                publishReady = { host.presentImportedIdentity(opened = true) },
                warmProfile = { host.warmProfile(summary.accountIdHex) },
            )
        }
        return IdentityImportOutcome.Success
    }

    /** Retires a superseded receipt before it can announce saved or opened feedback. */
    private fun requireCurrentImportSelection(
        selection: Long?,
        runtimeCurrent: Boolean = true,
    ) {
        if (!runtimeCurrent || (selection != null && !host.accountSession.handoff.isCurrent(selection))) {
            throw CancellationException("Import selection was replaced")
        }
    }

    // The submitted nsec can surface in the engine's error text, so redact
    // before logging (mirrors exportActiveAccountNsec) and don't pass the raw
    // throwable to the logger, whose stack trace would echo the unredacted
    // message.
    private fun logRedactedIdentityFailure(
        stage: String,
        error: Throwable,
    ) {
        appStateDebug { "$stage failed: ${DiagnosticFormatter.redactError(error.readableMessage())}" }
    }

    /**
     * Opens staged Amber setup or legacy login with public NIP-65 defaults and White Noise inbox routes.
     * Re-registers the signer before exposing the account; failures keep existing accounts intact. Either path
     * carries [selectedRelaysOnly].
     */
    @Suppress("TooGenericExceptionCaught") // Failures map to a user-facing outcome; cancellation is rethrown.
    suspend fun loginWithAmber(selectedRelaysOnly: Boolean = false) {
        try {
            val runtime = host.marmot()
            val epoch = host.runtimeGeneration
            val selection = host.accountSession.handoff.capture()

            fun requireRuntime() {
                if (
                    host.runtimeGeneration != epoch ||
                    host.marmotOrNull() !== runtime ||
                    !host.accountSession.handoff.isCurrent(selection)
                ) {
                    throw CancellationException("Amber owner was replaced")
                }
            }
            host.settleInterruptedWipes()
            requireRuntime()
            amberSignInStage = 1
            val reported = withContext(Dispatchers.IO) { host.amberPublicKeyRequest() }

            // Normalize npub/hex to the account's canonical hex so login and signer re-registration
            // share the same current_user.
            val pubkeyHex =
                host.withAccountLifetime {
                    requireRuntime()
                    withContext(marmotIoDispatcher) { runtime.accountIdHex(reported.pubkey) }
                }
                    ?: throw MarmotKitException.Runtime("signer returned an invalid public key")
            amberSignInStage = 2
            completeAmberLogin(
                runtime,
                epoch,
                selection,
                pubkeyHex,
                reported.signerPackage,
                selectedRelaysOnly,
                ::requireRuntime,
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            if (error !is AccountWipeCleanupPending) host.presentAmberSignInFailure(error)
        } finally {
            amberSignInStage = null
        }
    }

    /** Opens staged setup for the verified signer, or the legacy login, each carrying [selectedRelaysOnly]. */
    @Suppress("LongParameterList")
    private suspend fun completeAmberLogin(
        runtime: MarmotInterface,
        epoch: Int,
        selection: Long,
        pubkeyHex: String,
        signerPackage: String,
        selectedRelaysOnly: Boolean,
        requireRuntime: () -> Unit,
    ) {
        val pendingBinding = amberSigner.createPendingBinding(signerPackage)
        try {
            val loginSigner = amberSigner.buildSigner(pubkeyHex, pendingBinding)
            val started =
                beginAmberOnboarding(
                    runtime,
                    pubkeyHex,
                    loginSigner,
                    signerPackage,
                    pendingBinding,
                    selectedRelaysOnly,
                    requireRuntime,
                )
            if (started != null) {
                val snapshot = started
                requireRuntime()
                host.rememberRemoteSignerAccount(pubkeyHex, remote = false)
                host.accountSetup.open(snapshot, runtime, epoch) {
                    host.accountSession.handoff.isCurrent(selection)
                }
                return
            }
            val summary =
                loginAmberFallback(
                    runtime,
                    pubkeyHex,
                    loginSigner,
                    signerPackage,
                    pendingBinding,
                    selectedRelaysOnly,
                    requireRuntime,
                )
            host.rememberRemoteSignerAccount(pubkeyHex, remote = false)
            if (activateImportedIdentity(summary, runtime, epoch, selection) == IdentityImportOutcome.SavedNotOpened) {
                host.presentImportedIdentity(opened = false)
            }
        } finally {
            pendingBinding.disarm()
        }
    }

    /** Begins staged external-signer setup with [selectedRelaysOnly], or returns null on MDK's legacy refusal. */
    @Suppress("LongParameterList")
    private suspend fun beginAmberOnboarding(
        runtime: MarmotInterface,
        pubkeyHex: String,
        loginSigner: ExternalAccountSignerFfi,
        signerPackage: String,
        pendingBinding: PendingSignerBinding,
        selectedRelaysOnly: Boolean,
        requireRuntime: () -> Unit,
    ): OnboardingSnapshotFfi? =
        try {
            host.withAccountLifetime {
                requireRuntime()
                host.accountSetup.prepareBeforeCheckpointPersistence(pubkeyHex)
                withContext(NonCancellable + marmotIoDispatcher) {
                    val savedRestricted = !selectedRelaysOnly && runtime.savedSelectedRelaysOnly(pubkeyHex)
                    val options =
                        setupOptions(selectedRelaysOnly, restrictDiscovery = selectedRelaysOnly || savedRestricted)
                    val snapshot = runtime.beginExternalSignerOnboarding(pubkeyHex, loginSigner, options)
                    // Setup eligibility is Compose state; publish the persisted checkpoint from Main.
                    withContext(Dispatchers.Main.immediate) {
                        host.accountSetup.markPendingForAccount(snapshot.accountIdHex)
                    }
                    commitAmberSignerBinding(pubkeyHex, signerPackage)
                    pendingBinding.disarm()
                    snapshot
                }
            }
        } catch (_: MarmotKitException.OnboardingActionUnavailable) {
            null
        }

    private fun commitAmberSignerBinding(
        pubkeyHex: String,
        signerPackage: String,
    ) {
        if (!amberSigner.commitSignerBinding(pubkeyHex, signerPackage)) {
            throw MarmotKitException.Runtime("could not verify the signer app")
        }
    }

    /** Logs the signer in through legacy setup with [selectedRelaysOnly], then re-registers its stable callback. */
    @Suppress("LongParameterList")
    private suspend fun loginAmberFallback(
        runtime: MarmotInterface,
        pubkeyHex: String,
        loginSigner: ExternalAccountSignerFfi,
        signerPackage: String,
        pendingBinding: PendingSignerBinding,
        selectedRelaysOnly: Boolean,
        requireRuntime: () -> Unit,
    ): AccountSummaryFfi {
        val summary =
            host.withAccountLifetime {
                requireRuntime()
                withContext(NonCancellable + marmotIoDispatcher) {
                    val loggedIn =
                        runtime.loginExternalSigner(
                            pubkeyHex,
                            loginSigner,
                            whiteNoiseNip65Relays,
                            MarmotClient.bootstrapRelays,
                            whiteNoiseInboxRelays,
                            selectedRelaysOnly,
                        )
                    commitAmberSignerBinding(pubkeyHex, signerPackage)
                    pendingBinding.disarm()
                    loggedIn
                }
            }
        requireRuntime()
        // Mirror the cold-start restore barrier before exposing the main
        // shell. loginExternalSigner creates and reconciles the account,
        // but a fresh account's worker/relay runtime can still be replacing
        // its setup-time signer as that call returns. Re-registering through
        // the restore path performs one final reconciliation with a stable
        // callback, so an immediate createGroup cannot race that transition
        // and fail until the next process restart (issue #1551).
        host.withAccountLifetime {
            requireRuntime()
            withContext(marmotIoDispatcher) {
                runtime.registerExternalSigner(summary.label, amberSigner.buildSigner(pubkeyHex))
            }
        }
        return summary
    }
}

/** Explains a saved profile when the external sign-in surface closes after linking. */
internal fun WhiteNoiseAppState.presentImportedIdentitySaved() =
    presentTransient(R.string.sign_in_profile_saved_not_opened, kind = TransientNoticeKind.Information)
