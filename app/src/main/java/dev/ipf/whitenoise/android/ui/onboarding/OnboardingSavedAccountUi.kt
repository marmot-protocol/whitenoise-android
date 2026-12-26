package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.amoledSecondaryOutlineBorder
import dev.ipf.whitenoise.android.ui.common.amoledSecondaryOutlinedButtonColors
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

data class OnboardingSavedAccountUi(
    val label: String,
    val accountIdHex: String,
    val displayName: String,
    val shortIdentity: String,
    val avatarUrl: String?,
    val recoveryRequired: Boolean = false,
    /** Another of the account's devices unlinked this one, so it can only be removed here and signed in anew. */
    val unlinked: Boolean = false,
    val npub: String = "",
) {
    /** True when tapping this saved account triggers destructive recovery or unlinked-profile removal. */
    val isDestructiveAction: Boolean get() = recoveryRequired || unlinked
}

/** Selects the saved account surfaced on the Welcome screen, matching [OnboardingSavedAccountActions]. */
internal fun primarySavedAccount(
    accounts: List<OnboardingSavedAccountUi>,
    reactivatingAccountLabel: String?,
): OnboardingSavedAccountUi? = accounts.firstOrNull { it.label == reactivatingAccountLabel } ?: accounts.firstOrNull()

internal fun onboardingSavedAccounts(appState: WhiteNoiseAppState): List<OnboardingSavedAccountUi> =
    appState.accounts
        .filter { it.localSigning || it.externalSigning }
        .sortedBy { !it.signedOut }
        .map { account ->
            val shortIdentity = appState.shortNpub(account.accountIdHex)
            OnboardingSavedAccountUi(
                label = account.label,
                accountIdHex = account.accountIdHex,
                displayName = appState.displayName(account.accountIdHex).ifBlank { shortIdentity },
                shortIdentity = shortIdentity,
                avatarUrl = appState.avatarUrl(account.accountIdHex),
                recoveryRequired = appState.onboardingRecoveryRequired(account.label),
                unlinked = account.unlinked,
                npub = appState.npubForDisplay(account.accountIdHex),
            )
        }

internal const val ONBOARDING_SAVED_ACCOUNT_TAG = "onboarding-saved-account"

/** Existing retained-account resume and destructive-recovery consent behind the primary action. */
@Composable
@Suppress("FunctionNaming")
internal fun OnboardingSavedAccountActions(
    accounts: List<OnboardingSavedAccountUi>,
    reactivatingAccountLabel: String?,
    enabled: Boolean,
    onContinue: (String) -> Unit,
    onRecover: (String) -> Unit = {},
) {
    var pickerVisible by remember { mutableStateOf(false) }
    var recoveryAccountLabel by remember { mutableStateOf<String?>(null) }
    val recoveryEnabled by rememberUpdatedState(enabled && reactivatingAccountLabel == null)
    val continuing = primarySavedAccount(accounts, reactivatingAccountLabel)

    /** Selects a saved account, routing recovery-required accounts to their prompt. */
    fun select(account: OnboardingSavedAccountUi) {
        if (!recoveryEnabled) return
        pickerVisible = false
        if (account.isDestructiveAction) recoveryAccountLabel = account.label else onContinue(account.label)
    }
    continuing?.let { account ->
        val actionLoading = reactivatingAccountLabel == account.label
        val actionModifier = Modifier.fillMaxWidth().testTag(ONBOARDING_SAVED_ACCOUNT_TAG)
        if (account.isDestructiveAction) {
            WhiteNoiseOutlinedButton(
                onClick = { select(account) },
                enabled = enabled,
                loading = actionLoading,
                loadingLabel = stringResource(R.string.onboarding_signing_in),
                border = amoledSecondaryOutlineBorder(enabled || actionLoading),
                colors = amoledSecondaryOutlinedButtonColors(actionLoading),
                modifier = actionModifier,
            ) { Text(onboardingSavedAccountActionLabel(account)) }
        } else {
            WhiteNoiseButton(
                onClick = { select(account) },
                enabled = enabled,
                loading = actionLoading,
                loadingLabel = stringResource(R.string.onboarding_signing_in),
                modifier = actionModifier,
            ) { Text(onboardingSavedAccountActionLabel(account)) }
        }
        if (accounts.size > 1) {
            TextButton(onClick = { pickerVisible = true }, enabled = enabled) {
                Text(stringResource(R.string.onboarding_choose_profile))
            }
        }
    }
    if (pickerVisible) {
        RetainedProfilesSheet(
            accounts = accounts,
            enabled = recoveryEnabled,
            onSelect = ::select,
            onDismiss = { pickerVisible = false },
        )
    }
    val recoveryAccount = accounts.firstOrNull { it.label == recoveryAccountLabel }
    val currentRecoveryAccount by rememberUpdatedState(recoveryAccount)
    val currentOnRecover by rememberUpdatedState(onRecover)
    if (recoveryAccount != null && recoveryEnabled) {
        SavedAccountConsentDialog(
            ownerKey = recoveryAccount,
            unlinked = recoveryAccount.unlinked,
            onDismiss = { recoveryAccountLabel = null },
            onConfirm = {
                if (recoveryEnabled && currentRecoveryAccount == recoveryAccount) {
                    recoveryAccountLabel = null
                    currentOnRecover(recoveryAccount.label)
                }
            },
        )
    }
}

/**
 * Native retained identities use the shared sheet and 48 dp production avatars; selection never creates an
 * identity.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RetainedProfilesSheet(
    accounts: List<OnboardingSavedAccountUi>,
    enabled: Boolean,
    onSelect: (OnboardingSavedAccountUi) -> Unit,
    onDismiss: () -> Unit,
) {
    WhiteNoiseTerminalBottomSheet(onDismiss = onDismiss) { terminal ->
        WhiteNoiseSheetHeader(
            stringResource(R.string.onboarding_choose_profile),
            onClose = { terminal.close(onDismiss) },
        )
        WhiteNoiseLazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
            items(accounts, key = OnboardingSavedAccountUi::label) { account ->
                val titleIsKey = abbreviatesPublicKey(account.displayName, account.npub)
                ListItem(
                    headlineContent = {
                        if (titleIsKey) {
                            PublicKeyCopyText(account.displayName, account.npub, enabled = enabled)
                        } else {
                            EmojiLabel(account.displayName)
                        }
                    },
                    supportingContent =
                        if (titleIsKey) {
                            null
                        } else {
                            { PublicKeyCopyText(account.shortIdentity, account.npub, enabled = enabled) }
                        },
                    leadingContent = {
                        Avatar(
                            title = account.displayName,
                            seed = account.accountIdHex,
                            size = WhiteNoiseSizes.AvatarPicker,
                            pictureUrl = account.avatarUrl,
                            pictureDomain = AvatarImageLoader.publicProfiles(),
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    modifier =
                        Modifier.clickable(
                            enabled = enabled,
                            role = Role.Button,
                        ) { terminal.close(account, onSelect) },
                )
            }
        }
    }
}

/** Recovery labels continue to name the potentially destructive operation instead of implying an ordinary resume. */
@Composable
private fun onboardingSavedAccountActionLabel(account: OnboardingSavedAccountUi): String =
    if (account.unlinked) {
        stringResource(R.string.unlinked_account_remove_for, account.displayName)
    } else if (account.recoveryRequired) {
        stringResource(R.string.onboarding_recover_setup_for, account.displayName)
    } else {
        stringResource(R.string.onboarding_continue_as, account.displayName)
    }

/** Both profile pickers use the same explicit account recovery consent. */
@Composable
@Suppress("FunctionNaming")
internal fun SavedAccountConsentDialog(
    ownerKey: Any,
    unlinked: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = if (unlinked) R.string.device_unlinked_title else R.string.onboarding_recover_setup_title
    val detail =
        if (unlinked) R.string.unlinked_account_remove_detail else R.string.onboarding_recover_setup_explanation
    val confirm =
        if (unlinked) R.string.unlinked_account_remove_confirm else R.string.onboarding_recover_setup_confirm
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        ownerKey = ownerKey,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(detail), Modifier.fadingVerticalScroll()) },
        confirmButton = {
            TextButton(onClick = { close(onConfirm) }) { Text(stringResource(confirm)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
