package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityEntryInput
import dev.ipf.whitenoise.android.state.IdentityImportOutcome
import dev.ipf.whitenoise.android.state.WarmResumeRenderedSurface
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.networkPolicyGateway
import dev.ipf.whitenoise.android.state.networkProxySummaryRes
import dev.ipf.whitenoise.android.state.randomProfilePseudonym
import dev.ipf.whitenoise.android.state.recordProductObservation
import dev.ipf.whitenoise.android.state.recoverSavedProfileSetup
import dev.ipf.whitenoise.android.state.removeUnlinkedAccount
import dev.ipf.whitenoise.android.state.signOutHandoverPending
import dev.ipf.whitenoise.android.ui.common.LoadingScreen
import dev.ipf.whitenoise.android.ui.common.WarmResumeUsefulSurface
import dev.ipf.whitenoise.android.ui.devices.UnlinkedProfileRemovalDialog
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerEntry
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerFlow
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryDraft
import dev.ipf.whitenoise.android.ui.settings.NetworkProxyScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Single in-flight onboarding action so the two buttons can never both read as
// busy: each button's spinner keys off its own action, and the shared value
// disables the other while one runs.
internal enum class OnboardingAction { Idle, Creating, Importing, AmberLogin }

internal const val ONBOARDING_OFFLINE_NOTICE_TAG = "onboarding-offline-notice"

// Adaptive cap for the onboarding + sign-in surfaces: on a phone the hero and
// actions fill the width, but on tablets / unfolded foldables / desktop windows
// they stay a readable single column centered in the window rather than
// stretching full-bleed (per the `adaptive` skill's max-content-width guidance).
internal val OnboardingMaxContentWidth = 520.dp

/**
 * Shows loading while sign-out hands over to another profile, first-run Chats whenever a nickname is
 * prepared, since showing it creates nothing, else Welcome. Only Welcome and first-run Chats report as
 * a useful drawn destination.
 */
@Composable
@Suppress("FunctionNaming")
internal fun OnboardingRoute(appState: WhiteNoiseAppState) {
    val nickname = appState.firstRunChats.nickname
    if (appState.signOutHandoverPending()) {
        LoadingScreen()
    } else {
        WarmResumeUsefulSurface {
            if (nickname == null) OnboardingScreen(appState) else FirstRunChatsScreen(appState, nickname)
        }
    }
}

/** The warm-resume trace surface for the onboarding phase, tracing the sign-out handover as loading. */
internal fun WhiteNoiseAppState.onboardingRenderedSurface(): WarmResumeRenderedSurface =
    if (signOutHandoverPending()) WarmResumeRenderedSurface.FullScreenLoading else WarmResumeRenderedSurface.Onboarding

/** Shows the app-owned profile sign-up form; Back cancels setup and dismisses an unsubmitted form. */
@Composable
@Suppress("FunctionNaming")
internal fun ForegroundProfileSignUp(appState: WhiteNoiseAppState) {
    SignUpScreen(
        controller = checkNotNull(appState.profileSignUpForPresentation),
        hasActiveNetwork = appState::hasActiveNetwork,
        randomName = appState::randomProfilePseudonym,
        onBack = { appState.dismissProfileSignUp() },
    )
}

/** Loads Amber signer installation state off-main so onboarding and Add Profile never block on PackageManager IPC. */
@Composable
internal fun rememberAmberSignerAvailable(appState: WhiteNoiseAppState): Boolean {
    val available by
        produceState(initialValue = false, appState) {
            value = withContext(Dispatchers.IO) { appState.isAmberSignerInstalled() }
        }
    return available
}

/** Owns sign-in actions and observes entry only when sharing permission already exists. */
@Composable
@Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod") // Owns the short-lived sign-in state machine.
internal fun OnboardingScreen(
    appState: WhiteNoiseAppState,
    hasActiveNetwork: () -> Boolean = appState::hasActiveNetwork,
    directory: DirectoryDraft = rememberDirectoryDraft(appState),
    onBackFromSignIn: (() -> Unit)? = null,
) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        appState.recordProductObservation(dev.ipf.whitenoise.android.state.ProductObservation.ONBOARDING)
    }
    val signInField = remember { SignInFieldState() }
    val keyField = signInField.key
    var inFlightAction by remember { mutableStateOf(OnboardingAction.Idle) }
    var remoteSigner by remember { mutableStateOf<RemoteSignerEntry?>(null) }
    var networkProxyOpen by rememberSaveable { mutableStateOf(false) }
    val signingInState = remember { mutableStateOf(onBackFromSignIn != null) }
    var importErrorRes by remember { mutableStateOf<Int?>(null) }
    var recoveryConsentVisible by remember { mutableStateOf(false) }
    // The key an acknowledged recovery already ran for, cleared as soon as the
    // field changes, so it never outlives the attempt it belongs to. It stops a
    // failed recovery from steering the user through the prompt on every retry.
    var recoveryConsentedFor by remember { mutableStateOf<String?>(null) }
    // Pairs the unlinked profile ref with the trimmed key submitted for it so typing does not recompose this root.
    var unlinkedProfile by remember(appState.runtimeGeneration) { mutableStateOf<Pair<String, String>?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val amberSignerAvailable = rememberAmberSignerAvailable(appState)
    val networkProxyLabelRes = rememberOnboardingNetworkProxyLabelRes(appState, networkProxyOpen)
    val savedAccounts = onboardingSavedAccounts(appState)

    // Shared by the sign-in attempt and the acknowledged recovery: the busy
    // state flips before the coroutine starts, so the button reads as busy from
    // the tap onward. The idle guard is what makes a second tap in the frame
    // before that flip renders — the consent dialog is still attached — reach
    // no second engine call.
    fun runStep(step: suspend (String) -> SignInStep) {
        if (inFlightAction != OnboardingAction.Idle) return
        val submittedKey = keyField.text.toString().trim()
        inFlightAction = OnboardingAction.Importing
        importErrorRes = null
        appState.launchMutation {
            try {
                when (val outcome = step(submittedKey)) {
                    SignInStep.SignedIn, SignInStep.SetupStarted, SignInStep.SavedNotOpened -> {
                        importErrorRes = finishOnboardingIdentityImport(context, signInField, outcome)
                        recoveryConsentedFor = null
                    }
                    is SignInStep.AskRemovalConsent -> unlinkedProfile = outcome.accountRef to submittedKey
                    SignInStep.AskRecoveryConsent -> recoveryConsentVisible = true
                    is SignInStep.InlineError -> importErrorRes = outcome.messageRes
                }
            } finally {
                inFlightAction = OnboardingAction.Idle
            }
        }
    }

    /** Starts sign-in unless another action or retained reactivation is pending. */
    fun startSignInAction(action: OnboardingAction) {
        if (inFlightAction != OnboardingAction.Idle || appState.retainedAccountReactivationRef != null) return
        when (action) {
            OnboardingAction.Importing ->
                runStep { value -> signInStepFor(directory.importKey(value), value, recoveryConsentedFor) }
            OnboardingAction.AmberLogin -> {
                inFlightAction = OnboardingAction.AmberLogin
                scope.launch {
                    try {
                        directory.loginWithAmber()
                    } finally {
                        inFlightAction = OnboardingAction.Idle
                    }
                }
            }
            OnboardingAction.Idle, OnboardingAction.Creating -> Unit
        }
    }

    unlinkedProfile?.let { (label, submittedKey) ->
        UnlinkedProfileRemovalDialog(
            signingIn = true,
            onCancel = { unlinkedProfile = null },
            onRemove = {
                val key = keyField.text.toString().trim()
                if (unlinkedProfile == (label to submittedKey) && key == submittedKey) {
                    unlinkedProfile = null
                    runStep { currentKey ->
                        val step =
                            signInAfterRemovalConsent(
                                label,
                                currentKey,
                                appState::removeUnlinkedAccount,
                                directory::importKey,
                            )
                        if (step is SignInStep.InlineError) appState.present(step.messageRes)
                        step
                    }
                }
            },
        )
    }

    val signUp = appState.profileSignUpForPresentation
    if (networkProxyOpen) {
        NetworkProxyScreen(appState, onBack = { networkProxyOpen = false }, handleSystemBack = true)
    } else if (remoteSigner != null || signUp != null) {
        OnboardingSubflow(
            appState = appState,
            remoteSigner = remoteSigner,
            signUp = signUp,
            hasActiveNetwork = hasActiveNetwork,
            onCloseRemoteSigner = { remoteSigner = null },
            onFinishedRemoteSigner = {
                signInField.replaceText("")
                remoteSigner = null
            },
        )
    } else {
        OnboardingContent(
            directory = directory,
            signInField = signInField,
            signingInState = signingInState,
            onSignInCancelled = { onBackFromSignIn?.invoke() },
            onOpenNetworkProxy = { networkProxyOpen = true },
            networkProxyLabelRes = networkProxyLabelRes,
            creatingIdentity = false,
            signingInBusy = inFlightAction == OnboardingAction.Importing,
            importErrorRes = importErrorRes,
            onIdentityChange = {
                if (keyField.text.toString() != it) signInField.replaceText(it)
                importErrorRes = null
                unlinkedProfile = null
                // Editing the field ends the attempt the acknowledgement belonged to,
                // so the key it held must not outlive it.
                recoveryConsentedFor = null
            },
            onImportErrorChange = { importErrorRes = it },
            onCreateIdentity = { if (inFlightAction == OnboardingAction.Idle) directory.beginSignUp() },
            onImportIdentity = { _ -> startSignInAction(OnboardingAction.Importing) },
            recoveryConsentVisible = recoveryConsentVisible,
            // The engine needs the same nsec again, so the already-entered value is
            // reused from the field rather than stashed anywhere new — it leaves
            // memory with the rest of the onboarding state.
            onRecoveryConsentConfirm = {
                val value = keyField.text.toString().trim()
                if (recoveryConsentVisible && value.isNotEmpty()) {
                    recoveryConsentVisible = false
                    recoveryConsentedFor = value
                    runStep { currentKey -> recoveryStepFor(directory.recover(currentKey)) }
                }
            },
            // Declining reaches no engine call at all: only the prompt closes, and
            // the entered key and sign-in button stay exactly as they were.
            onRecoveryConsentDismiss = {
                recoveryConsentVisible = false
                importErrorRes = R.string.sign_in_error_setup_recovery_declined
            },
            loggingInWithAmber = inFlightAction == OnboardingAction.AmberLogin,
            amberSignInStage = appState.amberSignInStage,
            amberSignerAvailable = amberSignerAvailable,
            onLoginWithAmber = { startSignInAction(OnboardingAction.AmberLogin) },
            onUseRemoteSigner = { entry ->
                if (inFlightAction == OnboardingAction.Idle) remoteSigner = entry.withRestriction(directory.restricted)
            },
            savedAccounts = savedAccounts,
            reactivatingAccountLabel = appState.retainedAccountReactivationRef,
            onContinueWithSavedAccount = appState::reactivateRetainedAccount,
            onRecoverSavedAccount = { accountRef ->
                if (inFlightAction == OnboardingAction.Idle) {
                    val selectionEpoch = appState.accountSwitchHandoff.capture()
                    inFlightAction = OnboardingAction.Importing
                    appState.launchMutation {
                        try {
                            // The consent covered removing an unlinked account or recovering setup.
                            if (savedAccounts.any { it.label == accountRef && it.unlinked }) {
                                val removed = appState.removeUnlinkedAccount(accountRef)
                                if (!removed) appState.present(R.string.unlinked_account_remove_failed)
                            } else {
                                appState.recoverSavedProfileSetup(accountRef, selectionEpoch)
                            }
                        } finally {
                            inFlightAction = OnboardingAction.Idle
                        }
                    }
                }
            },
        )
    }
}

/** Loads the compact pre-login proxy badge label whenever a non-direct network policy is active or pending. */
@Composable
private fun rememberOnboardingNetworkProxyLabelRes(
    appState: WhiteNoiseAppState,
    refreshKey: Boolean,
): Int? {
    val context = LocalContext.current
    val labelRes by
        produceState<Int?>(initialValue = null, context, appState, refreshKey) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val gateway = networkPolicyGateway(context, appState)
                        val summary =
                            networkProxySummaryRes(
                                gateway.installedStatus(),
                                gateway.loadSavedPolicy(),
                                gateway.isRestartPending(),
                            )
                        summary.takeIf { it != R.string.network_proxy_summary_off }
                    }.getOrNull()
                }
        }
    return labelRes
}

/** Hosts the active remote-signer or sign-up full-screen onboarding flow. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun OnboardingSubflow(
    appState: WhiteNoiseAppState,
    remoteSigner: RemoteSignerEntry?,
    signUp: SignUpController?,
    hasActiveNetwork: () -> Boolean,
    onCloseRemoteSigner: () -> Unit,
    onFinishedRemoteSigner: () -> Unit,
) {
    if (remoteSigner != null) {
        RemoteSignerFlow(
            appState,
            onClose = onCloseRemoteSigner,
            onFinished = onFinishedRemoteSigner,
            entry = remoteSigner,
        )
    } else if (signUp != null) {
        SignUpScreen(
            signUp,
            hasActiveNetwork,
            randomName = appState::randomProfilePseudonym,
            onBack = { appState.dismissProfileSignUp() },
        )
    }
}

/**
 * Inline message for a failed identity import (#795 lud16 pattern): input
 * that isn't even shaped like a key reads as "not a valid key"; a
 * well-formed key that the engine still rejected reads as a retryable
 * sign-in failure.
 */
internal fun importIdentityErrorRes(identity: String): Int =
    when (IdentityEntryInput.classify(identity)) {
        IdentityEntryInput.Kind.Invalid -> R.string.identity_entry_error_invalid_key
        IdentityEntryInput.Kind.PublicKey -> R.string.sign_in_error_public_key
        IdentityEntryInput.Kind.SecretKey -> R.string.identity_entry_error_import_failed
        // Recognized but not yet importable: the engine's login accepts
        // plaintext keys only, so an encrypted backup reads as import-failed.
        IdentityEntryInput.Kind.EncryptedSecretKey -> R.string.identity_entry_error_import_failed
    }

/** What the sign-in surface should do once the engine has answered. */
internal sealed interface SignInStep {
    data object SignedIn : SignInStep

    data object SetupStarted : SignInStep

    /** Discards the submitted key and shows where the import stopped. */
    data object SavedNotOpened : SignInStep {
        val messageRes = R.string.sign_in_profile_saved_not_opened
    }

    data class InlineError(
        val messageRes: Int,
    ) : SignInStep

    /** The exact saved profile MDK refused for this key. */
    data class AskRemovalConsent(
        val accountRef: String,
    ) : SignInStep

    data object AskRecoveryConsent : SignInStep
}

/** Only a completed local cleanup permits importing the key for which the user confirmed removal. */
internal suspend fun signInAfterRemovalConsent(
    label: String,
    key: String,
    remove: suspend (String) -> Boolean,
    signIn: suspend (String) -> IdentityImportOutcome,
): SignInStep {
    if (!remove(label)) return SignInStep.InlineError(R.string.unlinked_account_remove_failed)
    return signInStepFor(signIn(key), key)
}

/**
 * Each account-setup state gets its own message. The two resumable states point
 * at the sign-in button the user already has rather than retrying on their
 * behalf — an automatic retry on this path can loop.
 *
 * [recoveryConsentedFor] is the key an acknowledged recovery already ran for.
 * Asking again for the same key would only walk the user back through the
 * orphaned-KeyPackage acknowledgement the last round already spent, so the
 * repeat reads as a recovery that didn't complete.
 */
internal fun signInStepFor(
    outcome: IdentityImportOutcome,
    identity: String,
    recoveryConsentedFor: String? = null,
): SignInStep =
    when (outcome) {
        IdentityImportOutcome.Success -> SignInStep.SignedIn
        IdentityImportOutcome.SavedNotOpened -> SignInStep.SavedNotOpened
        IdentityImportOutcome.SetupStarted -> SignInStep.SetupStarted
        IdentityImportOutcome.SetupRecoveryRequired ->
            if (identity == recoveryConsentedFor) {
                SignInStep.InlineError(R.string.sign_in_error_setup_recovery_failed)
            } else {
                SignInStep.AskRecoveryConsent
            }
        IdentityImportOutcome.SetupRetryRequired -> SignInStep.InlineError(R.string.sign_in_error_setup_retry)
        IdentityImportOutcome.SetupKeyPackageRecoveryAvailable ->
            SignInStep.InlineError(R.string.sign_in_error_setup_key_package_retry)
        IdentityImportOutcome.SetupResetNotApplicable ->
            SignInStep.InlineError(R.string.sign_in_error_setup_unexpected_state)
        // The key is right, so say what is wrong instead of asking the user to check it.
        is IdentityImportOutcome.Unlinked -> SignInStep.AskRemovalConsent(outcome.accountRef)
        IdentityImportOutcome.Failed -> SignInStep.InlineError(importIdentityErrorRes(identity))
    }

/**
 * Outcomes of the acknowledged recovery attempt. The consent was already
 * carried, so nothing here can ask for it again, and no message may claim the
 * account is untouched: the engine's recovery may have applied part of its work
 * before reporting any of these states.
 */
internal fun recoveryStepFor(outcome: IdentityImportOutcome): SignInStep =
    when (outcome) {
        IdentityImportOutcome.Success -> SignInStep.SignedIn
        IdentityImportOutcome.SavedNotOpened -> SignInStep.SavedNotOpened
        IdentityImportOutcome.SetupStarted -> SignInStep.SetupStarted
        IdentityImportOutcome.SetupRetryRequired -> SignInStep.InlineError(R.string.sign_in_error_setup_retry)
        IdentityImportOutcome.SetupKeyPackageRecoveryAvailable ->
            SignInStep.InlineError(R.string.sign_in_error_setup_key_package_retry)
        IdentityImportOutcome.SetupResetNotApplicable ->
            SignInStep.InlineError(R.string.sign_in_error_setup_recovery_unexpected_state)
        // The key was well-formed enough for the engine to report a setup state a
        // moment ago, so a bare failure here is the recovery failing, not a bad key.
        is IdentityImportOutcome.Unlinked -> SignInStep.InlineError(R.string.error_account_unlinked)
        IdentityImportOutcome.SetupRecoveryRequired,
        IdentityImportOutcome.Failed,
        -> SignInStep.InlineError(R.string.sign_in_error_setup_recovery_failed)
    }
