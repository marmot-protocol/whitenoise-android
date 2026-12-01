@file:Suppress("FunctionName")

package dev.ipf.whitenoise.android.ui.share

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.chats.newchat.personKeyPlacement
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Lets a share target pick which signed-in account sends when more than one is available. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShareChatPickerAccountSheet(
    appState: WhiteNoiseAppState,
    accounts: List<AccountSummaryFfi>,
    selectedAccountRef: String?,
    onChooseAccount: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal =
        rememberSheetTerminalMotion(sheetState, Triple(appState, appState.activeAccountRef, appState.runtimeGeneration))
    WhiteNoiseModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = { terminal.close(onDismiss) },
    ) {
        ShareChatPickerAccountSheetContent(
            appState = appState,
            accounts = accounts,
            selectedAccountRef = selectedAccountRef,
            onChooseAccount = { accountRef ->
                terminal.close(accountRef) { selected ->
                    onChooseAccount(selected)
                    // Choosing the current account or a now-rejected target must still retire this sheet.
                    onDismiss()
                }
            },
        )
    }
}

/** Sheet body: a title, its explanation and one person row per account, in one radio group. */
@Composable
internal fun ShareChatPickerAccountSheetContent(
    appState: WhiteNoiseAppState,
    accounts: List<AccountSummaryFfi>,
    selectedAccountRef: String?,
    onChooseAccount: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth().testTag(SHARE_CHAT_PICKER_ACCOUNT_SHEET_TEST_TAG)) {
        WhiteNoiseSheetHeader(stringResource(R.string.share_choose_sending_account))
        Text(
            stringResource(R.string.share_choose_sending_account_description),
            modifier = Modifier.padding(horizontal = WhiteNoiseSheetInset).padding(bottom = WhiteNoiseSpacing.Related),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        WhiteNoiseLazyColumn(
            Modifier
                .fillMaxWidth()
                .heightIn(max = AccountListMaxHeight)
                .padding(bottom = WhiteNoiseSheetInset)
                .selectableGroup(),
        ) {
            itemsIndexed(accounts, key = { _, account -> account.label }) { index, account ->
                ShareChatPickerAccountItem(
                    appState = appState,
                    account = account,
                    index = index,
                    count = accounts.size,
                    selected = account.label == selectedAccountRef,
                    onChooseAccount = onChooseAccount,
                )
            }
        }
    }
}

/**
 * Shows a sending identity on the shared [PersonRow] with its public profile, keeping own-account avatars public.
 * The whole row is one radio target and the current account carries a trailing check.
 */
@Composable
private fun ShareChatPickerAccountItem(
    appState: WhiteNoiseAppState,
    account: AccountSummaryFfi,
    index: Int,
    count: Int,
    selected: Boolean,
    onChooseAccount: (String) -> Unit,
) {
    val accountTitle = appState.networkDisplayName(account.accountIdHex)
    val npub = appState.npubForDisplay(account.accountIdHex)
    val key = personKeyPlacement(accountTitle, appState.shortNpub(account.accountIdHex), npub)
    PersonRow(
        index = index,
        count = count,
        title = accountTitle,
        subtitle = key.subtitle,
        avatarSeed = account.accountIdHex,
        avatarUrl = appState.avatarUrl(account.accountIdHex),
        avatarDomain = AvatarImageLoader.publicProfiles(),
        publicKey = key.publicKey,
        publicKeyInTitle = key.inTitle,
        modifier =
            Modifier.selectable(selected = selected, role = Role.RadioButton) { onChooseAccount(account.label) },
        trailing =
            if (selected) {
                { Icon(painterResource(R.drawable.ic_check), contentDescription = null) }
            } else {
                null
            },
    )
}

/** The account list scrolls past this height, so many signed-in accounts never push the sheet off screen. */
private val AccountListMaxHeight = 360.dp
