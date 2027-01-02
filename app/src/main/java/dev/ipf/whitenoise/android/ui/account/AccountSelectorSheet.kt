package dev.ipf.whitenoise.android.ui.account

import android.util.Log
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountShowsUnreadDot
import dev.ipf.whitenoise.android.state.confirmedUnreadCountForAccount
import dev.ipf.whitenoise.android.state.endedStartupChatsHidden
import dev.ipf.whitenoise.android.state.recoverSavedProfileSetup
import dev.ipf.whitenoise.android.ui.common.AccountActionColors
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.accountActionColors
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.devices.UnlinkedProfileRemoval
import dev.ipf.whitenoise.android.ui.devices.asksToRemoveUnlinkedProfile
import dev.ipf.whitenoise.android.ui.onboarding.SavedAccountConsentDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import kotlinx.coroutines.CancellationException

internal const val ACCOUNT_SELECTOR_CONTENT_TAG = "account-selector-content"

internal data class AccountSelectorAccountState(
    val label: String,
    val accountIdHex: String,
    val isReadOnly: Boolean,
    val isSignedOut: Boolean,
    val isActive: Boolean,
    /** Another of the account's devices unlinked this one, so the profile can only be removed here. */
    val isUnlinked: Boolean = false,
    val signerNeedsAttention: Boolean = false,
)

internal data class AccountSelectorState(
    val accounts: List<AccountSelectorAccountState>,
    val refreshing: Boolean,
)

/** Presentation state for the account selector: ordered accounts, the active one and the refresh flag. */
internal fun accountSelectorState(
    accounts: List<AccountSummaryFfi>,
    activeAccountRef: String?,
    refreshing: Boolean,
    signerNeedsAttention: (String) -> Boolean = { false },
): AccountSelectorState =
    AccountSelectorState(
        accounts =
            accounts.map { account ->
                AccountSelectorAccountState(
                    label = account.label,
                    accountIdHex = account.accountIdHex,
                    isReadOnly = !account.localSigning && !account.externalSigning,
                    isSignedOut = account.signedOut,
                    isActive = account.label == activeAccountRef,
                    isUnlinked = account.unlinked,
                    signerNeedsAttention =
                        !account.unlinked && !account.signedOut && signerNeedsAttention(account.accountIdHex),
                )
            },
        refreshing = refreshing,
    )

/** Existing content callers retain their native snapshot and callbacks while using the shared switcher composition. */
@Suppress("LongParameterList", "FunctionNaming")
@Composable
internal fun AccountSelectorContent(
    state: AccountSelectorState,
    displayName: (String) -> String,
    shortNpub: (String) -> String,
    avatarUrl: (String) -> String?,
    unreadCountForAccount: (String) -> ULong,
    actionColorsForAccount: @Composable (String) -> AccountActionColors? = { null },
    onSwitchAccount: (String) -> Unit,
    onAddAccount: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ProfileSwitcherSheet(
        state,
        displayName,
        shortNpub,
        avatarUrl,
        unreadCountForAccount,
        onSwitchAccount,
        onAddAccount,
        modifier,
        actionColorsForAccount = actionColorsForAccount,
    )
}

/** Native refresh retains cached rows; the visible sheet owns guarded selection intent, never background completion. */
@OptIn(ExperimentalMaterial3Api::class)
// Refresh, selection and Material exit share one account-scoped composition.
@Suppress("LongMethod", "FunctionNaming", "CyclomaticComplexMethod")
@Composable
internal fun AccountSelectorSheet(
    appState: WhiteNoiseAppState,
    onDismiss: () -> Unit,
    onAddAccount: () -> Unit,
    onAccountSwitched: () -> Unit,
    onSwitchAccepted: () -> Unit = {},
    onSettings: (() -> Unit)? = null,
    onAddAccountOrigin: (Rect?) -> Unit = {},
    onAddAccountContour: (SettingsContour?) -> Unit = {},
) {
    val runtime = appState.runtimeGeneration
    val sourceAccount = appState.activeAccountRef
    val selection = rememberProfileSwitcherSelection(appState, runtime, sourceAccount, onSwitchAccepted)
    val dismiss by rememberUpdatedState(onDismiss)
    val switched by rememberUpdatedState(onAccountSwitched)
    val add by rememberUpdatedState(onAddAccount)
    val settings by rememberUpdatedState(onSettings)
    val selectorState = rememberAccountSelectorState(appState, runtime)
    val identities = remember(appState, runtime) { ProfileSwitcherIdentities(appState.profiles) }
    var recovery by remember(selection) { mutableStateOf<ProfileSetupRecovery?>(null) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheetState, selection to sourceAccount)

    // Account/runtime invalidation and successful activation must dispose immediately.

    fun close() {
        selection.close()
        dismiss()
    }

    fun closeWithMotion(action: () -> Unit) {
        if (!terminal.acceptsInput || appState.profileSwitcherBlocked()) return
        selection.cancelPending()
        terminal.close {
            if (appState.runtimeGeneration == runtime &&
                appState.activeAccountRef == sourceAccount &&
                !appState.profileSwitcherBlocked()
            ) {
                action()
            }
        }
    }
    LaunchedEffect(appState.signOutInProgress, appState.wipeInProgress, appState.retainedAccountReactivationRef) {
        if (appState.profileSwitcherBlocked()) close()
    }
    WhiteNoiseModalBottomSheet(
        onDismissRequest = { closeWithMotion { dismiss() } },
        sheetState = sheetState,
        interactionEnabled = terminal.acceptsInput && !appState.profileSwitcherBlocked(),
    ) {
        ProfileSwitcherSheet(
            state = selectorState,
            displayName = identities::displayName,
            shortNpub = identities::shortNpub,
            npub = identities::npub,
            avatarUrl = identities::avatarUrl,
            unreadCountForAccount = appState::confirmedUnreadCountForAccount,
            hasUnreadForAccount = appState::accountShowsUnreadDot,
            actionColorsForAccount = { accountRef -> accountActionColors(appState, accountRef) },
            enabled = terminal.acceptsInput && !appState.profileSwitcherBlocked(),
            pendingLabel = selection.pendingLabel,
            onSelectProfile = { label ->
                val unlinked = appState.accounts.filter { it.unlinked }.map { it.label }
                if (asksToRemoveUnlinkedProfile(label, unlinked)) {
                    // An unlinked profile cannot be switched to, and its question must not sit behind this sheet.
                    closeWithMotion {
                        dismiss()
                        UnlinkedProfileRemoval.ask(label)
                    }
                } else if (appState.onboardingRecoveryRequired(label)) {
                    captureProfileSetupRecovery(appState, selection, sourceAccount, label)?.let { recovery = it }
                } else {
                    selection.select(appState, label) {
                        close()
                        switched()
                    }
                }
            },
            onAddProfileOrigin = onAddAccountOrigin,
            onAddProfileContour = onAddAccountContour,
            onAddProfile = { if (!appState.profileSwitcherBlocked()) closeWithMotion { add() } },
            onDismiss = { closeWithMotion { dismiss() } },
            onSettings =
                settings?.let {
                    {
                        if (!appState.profileSwitcherBlocked()) {
                            closeWithMotion {
                                dismiss()
                                settings?.invoke()
                            }
                        }
                    }
                },
        )
    }
    recovery?.let { request ->
        ProfileSetupRecoveryConsent(
            appState,
            request,
            runtime,
            sourceAccount,
            onDismiss = { if (recovery == request) recovery = null },
        )
    }
}

/** Keeps a choice in flight if startup removes the sheet while leaving its account and runtime current. */
@Composable
private fun rememberProfileSwitcherSelection(
    appState: WhiteNoiseAppState,
    runtime: Int,
    sourceAccount: String?,
    onAccepted: () -> Unit,
): ProfileSwitcherSelection {
    val accepted by rememberUpdatedState(onAccepted)
    val selection = remember(appState, runtime, sourceAccount) { ProfileSwitcherSelection { accepted() } }
    DisposableEffect(selection) {
        onDispose {
            selection.detach(
                preservePending =
                    appState.endedStartupChatsHidden &&
                        appState.activeAccountRef == sourceAccount &&
                        appState.runtimeGeneration == runtime,
            )
        }
    }
    return selection
}

/** Maintains the cached selector rows while refreshing account inventory for the current runtime. */
@Composable
private fun rememberAccountSelectorState(
    appState: WhiteNoiseAppState,
    runtime: Int,
): AccountSelectorState {
    var refreshing by remember(appState, runtime) { mutableStateOf(true) }
    LaunchedEffect(appState, runtime) {
        try {
            appState.refreshAccounts()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            Log.w("AccountSelectorSheet", "account_refresh_failed_using_cache")
        } finally {
            refreshing = false
        }
    }
    val signerStatuses by appState.remoteSigners.statuses.collectAsStateWithLifecycle()
    return accountSelectorState(appState.accounts, appState.activeAccountRef, refreshing) {
        signerStatuses[it]?.health?.needsAttention == true
    }
}

private data class ProfileSetupRecovery(
    val label: String,
    val copy: Long,
    val selectionEpoch: Long,
)

/** Captures the profile copy and selection after confirming the sheet still owns the active account. */
private fun captureProfileSetupRecovery(
    appState: WhiteNoiseAppState,
    selection: ProfileSwitcherSelection,
    sourceAccount: String?,
    label: String,
): ProfileSetupRecovery? {
    val selectionEpoch = sourceAccount?.let(appState.accountSwitchHandoff::captureForAccount) ?: return null
    selection.cancelPending()
    return ProfileSetupRecovery(label, appState.accountSession.copyLifetimes.capture(label), selectionEpoch)
}

/** Keeps the recovery confirmation tied to the profile copy selected in this switcher. */
@Composable
@Suppress("FunctionNaming")
private fun ProfileSetupRecoveryConsent(
    appState: WhiteNoiseAppState,
    request: ProfileSetupRecovery,
    runtime: Int,
    sourceAccount: String?,
    onDismiss: () -> Unit,
) {
    /** A later account selection or replacement invalidates the consent. */
    fun isCurrent(): Boolean =
        appState.runtimeGeneration == runtime &&
            appState.activeAccountRef == sourceAccount &&
            appState.accountSwitchHandoff.isCurrent(request.selectionEpoch) &&
            appState.accountSession.copyLifetimes.isCurrent(request.label, request.copy) &&
            !appState.profileSwitcherBlocked() &&
            appState.accountSetup.controller == null &&
            appState.accounts.any { it.label == request.label && !it.unlinked }

    if (isCurrent() && appState.onboardingRecoveryRequired(request.label)) {
        SavedAccountConsentDialog(
            ownerKey = request,
            unlinked = false,
            onDismiss = onDismiss,
            onConfirm = {
                onDismiss()
                appState.launchMutation {
                    appState.recoverSavedProfileSetup(request.label, request.selectionEpoch, ::isCurrent)
                }
            },
        )
    }
}
