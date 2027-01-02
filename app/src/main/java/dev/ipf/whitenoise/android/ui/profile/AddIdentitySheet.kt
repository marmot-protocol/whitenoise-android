package dev.ipf.whitenoise.android.ui.profile

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityEntryInput
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.removeUnlinkedAccount
import dev.ipf.whitenoise.android.ui.common.NativeFeedbackDialog
import dev.ipf.whitenoise.android.ui.common.SecureSecretSurface
import dev.ipf.whitenoise.android.ui.common.clearSensitiveClipboard
import dev.ipf.whitenoise.android.ui.common.plainText
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.devices.UnlinkedProfileRemovalDialog
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingAction
import dev.ipf.whitenoise.android.ui.onboarding.SignInStep
import dev.ipf.whitenoise.android.ui.onboarding.importIdentityErrorRes
import dev.ipf.whitenoise.android.ui.onboarding.rememberAmberSignerAvailable
import dev.ipf.whitenoise.android.ui.onboarding.rememberDirectoryDraft
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerEntry
import dev.ipf.whitenoise.android.ui.onboarding.remotesigner.RemoteSignerFlow
import dev.ipf.whitenoise.android.ui.onboarding.signInAfterRemovalConsent
import dev.ipf.whitenoise.android.ui.onboarding.signInStepFor
import dev.ipf.whitenoise.android.ui.settings.SettingsContour

/** Full-screen Add Profile entry; shared Sign Up and the existing import/Amber owners perform native work. */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun AddIdentitySheet(
    appState: WhiteNoiseAppState,
    origin: Rect? = null,
    sourceContour: SettingsContour? = null,
    startSigningIn: Boolean = false,
    onDismiss: () -> Unit,
) {
    SecureSecretSurface()
    val context = LocalContext.current
    val dismiss by rememberUpdatedState(onDismiss)
    val activeAtOpen = remember(appState) { appState.activeAccountRef }
    val runtimeAtOpen = remember(appState) { appState.runtimeGeneration }
    val session =
        remember(appState) {
            AddProfileSession(
                ownerAvailable = {
                    appState.activeAccountRef == activeAtOpen &&
                        appState.runtimeGeneration == runtimeAtOpen &&
                        !appState.signOutInProgress &&
                        !appState.wipeInProgress &&
                        appState.retainedAccountReactivationRef == null &&
                        appState.accountSetup.controller == null
                },
                onDismiss = { dismiss() },
            )
        }
    val directory = rememberDirectoryDraft(appState)
    var removalRequest by remember(session) { mutableStateOf<Pair<String, String>?>(null) }
    val amberSignerAvailable = rememberAmberSignerAvailable(appState)
    var remoteSigner by remember(session) { mutableStateOf<RemoteSignerEntry?>(null) }
    val signingInState = remember(session) { mutableStateOf(startSigningIn) }
    DisposableEffect(session) { onDispose { session.dispose() } }
    LaunchedEffect(
        appState.activeAccountRef,
        appState.runtimeGeneration,
        appState.accountSetup.controller,
        appState.signOutInProgress,
        appState.wipeInProgress,
        appState.retainedAccountReactivationRef,
    ) {
        if (!session.ownsEntry()) session.dismiss()
    }

    /** Runs an onboarding action as the sheet's single in-flight work item. */
    fun start(
        action: OnboardingAction,
        work: suspend () -> Unit,
    ) {
        if (!session.begin(action)) return
        appState.launchMutation {
            val previousToast = appState.toast
            val previousNotice = appState.transientNotice
            try {
                if (session.ownsEntry()) {
                    work()
                    session.recordNativeFeedback(
                        action,
                        previousToast,
                        appState.toast,
                        previousNotice,
                        appState.transientNotice,
                    )
                }
            } finally {
                session.finish(action)
            }
        }
    }

    /** Imports the entered key. */
    fun startImport(
        confirmedRemoval: String? = null,
        expectedSubmitted: String? = null,
    ) {
        val submitted = "${session.signInField.key.text}"
        if (submitted.isBlank() || (expectedSubmitted != null && submitted != expectedSubmitted)) return

        fun reportError(message: Int) {
            if (confirmedRemoval != null && !session.ownsEntry()) appState.present(message) else session.error(message)
        }
        start(OnboardingAction.Importing) {
            val step =
                if (confirmedRemoval == null) {
                    signInStepFor(directory.importKey(submitted), submitted)
                } else {
                    signInAfterRemovalConsent(
                        confirmedRemoval,
                        submitted,
                        appState::removeUnlinkedAccount,
                        directory::importKey,
                    )
                }
            when (step) {
                SignInStep.SignedIn, SignInStep.SetupStarted, SignInStep.SavedNotOpened ->
                    session.finishIdentityImport(context, submitted, step, ::reportError)
                // Recovery requires its existing dedicated consent route; adding a profile never implies that grant.
                SignInStep.AskRecoveryConsent -> reportError(importIdentityErrorRes(submitted))
                is SignInStep.AskRemovalConsent ->
                    if (session.ownsEntry()) {
                        removalRequest = step.accountRef to submitted
                    } else {
                        reportError(R.string.unlinked_account_remove_failed)
                    }
                is SignInStep.InlineError -> reportError(step.messageRes)
            }
        }
    }
    MeasuredPlaybackDialog(
        origin = origin,
        sourceContour = sourceContour,
        ownerKey = session,
        onDismissRequest = session::dismiss,
        onSourceDismiss = session::dismiss,
        properties =
            DialogProperties(
                securePolicy = SecureFlagPolicy.SecureOn,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        remoteSigner?.let { entry ->
            RemoteSignerFlow(
                appState,
                onClose = { remoteSigner = null },
                onFinished = session::dismiss,
                entry = entry,
            )
            return@MeasuredPlaybackDialog
        }
        AddAccountSheetContent(
            directory = directory,
            signingInState = signingInState,
            signInBackDismisses = startSigningIn,
            amberSignerAvailable = amberSignerAvailable,
            inFlightAction = session.action,
            importErrorRes = session.errorRes,
            onCreate = { session.createProfile(appState, directory::beginSignUp) },
            onLoginWithAmber = { start(OnboardingAction.AmberLogin) { directory.loginWithAmber() } },
            onIdentityChange = {
                removalRequest = null
                session.edit(it)
            },
            onErrorChange = session::error,
            onImport = { startImport() },
            signInField = session.signInField,
            amberSignInStage = appState.amberSignInStage,
            onBack = this.dismiss,
            onUseRemoteSigner = { entry ->
                if (session.action == OnboardingAction.Idle) remoteSigner = entry.withRestriction(directory.restricted)
            },
        )
        removalRequest?.let { (label, submittedKey) ->
            UnlinkedProfileRemovalDialog(
                signingIn = true,
                onCancel = { removalRequest = null },
                onRemove = {
                    if (removalRequest == (label to submittedKey)) {
                        removalRequest = null
                        startImport(label, submittedKey)
                    }
                },
            )
        }
        session.feedback?.let { AddProfileFeedbackDialog(it, session::dismissFeedback) }
    }
}

/** Clears the submitted key and keeps this sheet visible when the saved profile could not open. */
private fun AddProfileSession.finishIdentityImport(
    context: Context,
    submitted: String,
    step: SignInStep,
    reportError: (Int) -> Unit,
) {
    clearSubmittedIdentityClipboard(context, submitted)
    if (step == SignInStep.SavedNotOpened) {
        signInField.replaceText("")
        reportError(SignInStep.SavedNotOpened.messageRes)
    } else {
        dismiss()
    }
}

/** Clears only the submitted plaintext key; a late accepted import cannot erase a replacement clipboard. */
internal fun clearSubmittedIdentityClipboard(
    context: Context,
    submitted: String,
) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip =
        try {
            clipboard.primaryClip
        } catch (_: SecurityException) {
            null
        } ?: return
    val current =
        clip
            .takeIf { it.itemCount == 1 }
            ?.plainText(context)
            ?.let(IdentityEntryInput::pasteValue)
    val normalizedSubmitted = IdentityEntryInput.pasteValue(submitted) ?: submitted.trim()
    if (current == normalizedSubmitted) clearSensitiveClipboard(context)
}

/** Keeps the native create/Amber result visible above the secure full-screen window, including safe-report Copy. */
@Suppress("FunctionNaming")
@Composable
internal fun AddProfileFeedbackDialog(
    feedback: ToastMessage,
    onDismiss: () -> Unit,
) = NativeFeedbackDialog(
    feedback = feedback,
    onDismiss = onDismiss,
    tagPrefix = "add-profile-feedback",
)

/** Keep the sheet usable if a previous attempt still owns the native session. */
private fun AddProfileSession.createProfile(
    app: WhiteNoiseAppState,
    beginSignUp: () -> Unit,
) {
    if (!begin(OnboardingAction.Creating)) return
    beginSignUp()
    if (app.profileSignUpForPresentation != null) dismiss() else finish(OnboardingAction.Creating)
}
