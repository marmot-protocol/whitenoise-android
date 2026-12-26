package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.amoledSecondaryOutlineBorder
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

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
internal const val ONBOARDING_SAVED_ACCOUNT_CONFIRM_TAG = "onboarding-saved-account-confirm"
internal const val ONBOARDING_SAVED_PROFILE_CARD_TAG = "onboarding.saved_profile.card"
internal const val ONBOARDING_CHOOSE_PROFILE_TAG = "onboarding.saved_profile.choose"

/** Existing retained-account resume and destructive-recovery consent inside the saved-profile card. */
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
        SavedProfileCard(
            account = account,
            hasMultipleAccounts = accounts.size > 1,
            enabled = enabled,
            loading = reactivatingAccountLabel == account.label,
            onSelect = { select(account) },
            onChooseProfile = { pickerVisible = true },
        )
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

/** Card surfacing the primary retained profile and, when several exist, an inline profile switcher row. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun SavedProfileCard(
    account: OnboardingSavedAccountUi,
    hasMultipleAccounts: Boolean,
    enabled: Boolean,
    loading: Boolean,
    onSelect: () -> Unit,
    onChooseProfile: () -> Unit,
) {
    val amoled = isAmoledSurfaceTheme()
    val border =
        if (!amoled) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        } else if (account.isDestructiveAction) {
            amoledSecondaryOutlineBorder(enabled || loading)
        } else {
            amoledOutlineBorder(enabled || loading)
        }
    val containerColor =
        if (amoled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainerLowest
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(ONBOARDING_SAVED_PROFILE_CARD_TAG),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = border,
    ) {
        Column(Modifier.fillMaxWidth()) {
            SavedProfileRow(account = account, enabled = enabled, loading = loading, onSelect = onSelect)
            if (hasMultipleAccounts) {
                AppDivider(modifier = Modifier.padding(horizontal = Dimens.spaceLg))
                ChooseProfileRow(enabled = enabled, onClick = onChooseProfile)
            }
        }
    }
}

/** Tappable primary row inside [SavedProfileCard] showing avatar, name, status subtitle, and chevron/spinner. */
@Composable
@Suppress("FunctionNaming")
private fun SavedProfileRow(
    account: OnboardingSavedAccountUi,
    enabled: Boolean,
    loading: Boolean,
    onSelect: () -> Unit,
) {
    val actionLabel = onboardingSavedAccountActionLabel(account)
    val subtitleRes =
        when {
            loading -> R.string.onboarding_signing_in
            account.unlinked -> R.string.onboarding_saved_profile_remove
            account.recoveryRequired -> R.string.onboarding_recover_setup_confirm
            else -> R.string.onboarding_saved_profile_continue
        }
    val colors = MaterialTheme.colorScheme
    val subtitleColor = if (account.unlinked && !loading) colors.error else colors.onSurfaceVariant
    val inProgressDescription = stringResource(R.string.button_in_progress)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(ONBOARDING_SAVED_ACCOUNT_TAG)
                .alpha(if (enabled || loading) 1f else DISABLED_ROW_ALPHA)
                .semantics(mergeDescendants = true) {
                    contentDescription = actionLabel
                    if (loading) {
                        stateDescription = inProgressDescription
                        liveRegion = LiveRegionMode.Polite
                    }
                }.clickable(enabled = enabled && !loading, role = Role.Button, onClick = onSelect)
                .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
    ) {
        Avatar(
            title = account.displayName,
            seed = account.accountIdHex,
            size = WhiteNoiseSizes.AvatarPicker,
            pictureUrl = account.avatarUrl,
            pictureDomain = AvatarImageLoader.publicProfiles(),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
            EmojiLabel(
                text = account.displayName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(stringResource(subtitleRes), style = MaterialTheme.typography.bodySmall, color = subtitleColor)
        }
        if (loading) {
            val spinnerModifier =
                Modifier.size(WhiteNoiseButtonDefaults.LoadingIndicatorSize).clearAndSetSemantics { }
            CircularProgressIndicator(modifier = spinnerModifier, strokeWidth = 2.dp)
        } else {
            Icon(painterResource(R.drawable.ic_chevron_right), null, tint = colors.onSurfaceVariant)
        }
    }
}

/** Compact secondary row inside [SavedProfileCard] that opens the retained-profiles sheet. */
@Composable
@Suppress("FunctionNaming")
private fun ChooseProfileRow(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val contentAlpha = if (enabled) 1f else DISABLED_ROW_ALPHA
    val iconTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(ONBOARDING_CHOOSE_PROFILE_TAG)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_switch_account),
            contentDescription = null,
            tint = iconTint,
        )
        Text(
            text = stringResource(R.string.onboarding_choose_profile),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
            modifier = Modifier.weight(1f),
        )
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = iconTint,
        )
    }
}

private const val DISABLED_ROW_ALPHA = 0.38f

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
            TextButton(
                onClick = { close(onConfirm) },
                modifier = Modifier.testTag(ONBOARDING_SAVED_ACCOUNT_CONFIRM_TAG),
            ) { Text(stringResource(confirm)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
