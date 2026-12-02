package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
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
)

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
    val continuing = accounts.firstOrNull { it.label == reactivatingAccountLabel } ?: accounts.firstOrNull()

    /** Selects a saved account, routing recovery-required accounts to their prompt. */
    fun select(account: OnboardingSavedAccountUi) {
        if (!recoveryEnabled) return
        pickerVisible = false
        val needsConsent = account.recoveryRequired || account.unlinked
        if (needsConsent) recoveryAccountLabel = account.label else onContinue(account.label)
    }
    continuing?.let { account ->
        WhiteNoiseButton(
            onClick = { select(account) },
            enabled = enabled,
            loading = reactivatingAccountLabel == account.label,
            loadingLabel = stringResource(R.string.onboarding_signing_in),
            modifier = Modifier.fillMaxWidth().testTag(ONBOARDING_SAVED_ACCOUNT_TAG),
        ) { Text(onboardingSavedAccountActionLabel(account)) }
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
        WhiteNoiseAlertDialog(
            onDismissRequest = { recoveryAccountLabel = null },
            ownerKey = recoveryAccount,
            title = { Text(stringResource(savedAccountConsentTitle(recoveryAccount))) },
            text = { Text(stringResource(savedAccountConsentDetail(recoveryAccount))) },
            confirmButton = {
                TextButton(onClick = {
                    close {
                        if (recoveryEnabled && currentRecoveryAccount == recoveryAccount) {
                            recoveryAccountLabel = null
                            currentOnRecover(recoveryAccount.label)
                        }
                    }
                }) { Text(stringResource(savedAccountConsentConfirm(recoveryAccount))) }
            },
            dismissButton = {
                TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/**
 * Native retained identities use the shared sheet and 48 dp production avatars; selection never creates an
 * identity.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming")
internal fun RetainedProfilesSheet(
    accounts: List<OnboardingSavedAccountUi>,
    enabled: Boolean,
    onSelect: (OnboardingSavedAccountUi) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheetState, sheetState)
    WhiteNoiseModalBottomSheet(sheetState = sheetState, onDismissRequest = { terminal.close(onDismiss) }) {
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

/** The consent title: an unlinked device is named as such, anything else is setup recovery. */
private fun savedAccountConsentTitle(account: OnboardingSavedAccountUi): Int =
    if (account.unlinked) R.string.device_unlinked_title else R.string.onboarding_recover_setup_title

/** What the user agrees to: removing an unlinked account from this device, or recovering its setup. */
private fun savedAccountConsentDetail(account: OnboardingSavedAccountUi): Int =
    if (account.unlinked) R.string.unlinked_account_remove_detail else R.string.onboarding_recover_setup_explanation

/** The confirming action, which names the removal for an unlinked account. */
private fun savedAccountConsentConfirm(account: OnboardingSavedAccountUi): Int =
    if (account.unlinked) R.string.unlinked_account_remove_confirm else R.string.onboarding_recover_setup_confirm
