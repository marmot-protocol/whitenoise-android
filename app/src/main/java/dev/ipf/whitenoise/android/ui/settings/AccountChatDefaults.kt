@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES_SETTING
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.overrideCount
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesForAccount
import dev.ipf.whitenoise.android.state.wideGroupMessagesForAccount
import dev.ipf.whitenoise.android.state.wideGroupMessagesForDevice
import dev.ipf.whitenoise.android.ui.group.WideGroupMessagesChoiceDialog
import dev.ipf.whitenoise.android.ui.group.wideGroupMessagesSummaryRes
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

internal const val ACCOUNT_WIDE_GROUP_MESSAGES_ROW_TAG = "settings.account.wide_group_messages"

/** The active account's Chat defaults, which its chats follow unless a chat chooses its own value. */
internal fun LazyListScope.accountChatDefaultsItems(appState: WhiteNoiseAppState) {
    if (appState.settingOwner() == null) return
    item(key = "search.Account.2") { SettingsSection(stringResource(R.string.chat_defaults)) }
    item(key = "search.Account.3") { AccountChatDefaultsGroup(appState) }
}

@Composable
private fun AccountChatDefaultsGroup(appState: WhiteNoiseAppState) {
    val accountRef = appState.activeAccountRef
    val owner = appState.settingOwner(accountRef) ?: return
    val resolved = appState.wideGroupMessagesForAccount(accountRef) ?: return
    val customized = appState.scopedSettings.overrideCount(owner, setOf(WIDE_GROUP_MESSAGES_SETTING))
    // Keyed on the account so a switch closes the dialog instead of saving the choice to the new account.
    var choosing by rememberSaveable(accountRef) { mutableStateOf(false) }
    SettingsGroup(destination = SettingsDetail.Account, surface = "account-chat-defaults") {
        row("wide_group_messages") { context ->
            SettingsLink(
                context = context,
                title = stringResource(R.string.wide_group_messages),
                explanation = stringResource(R.string.wide_group_messages_explanation),
                value = stringResource(wideGroupMessagesSummaryRes(resolved)),
                subtitle =
                    customized.takeIf { it > 0 }?.let {
                        pluralStringResource(R.plurals.setting_customized_in_chats, it, it)
                    },
                modifier = Modifier.testTag(ACCOUNT_WIDE_GROUP_MESSAGES_ROW_TAG),
                onClick = { choosing = true },
                leading = { SettingsLeadingIcon(R.drawable.ic_forum) },
            )
        }
    }
    if (choosing) {
        WideGroupMessagesChoiceDialog(
            explicit = resolved.explicitValue,
            parent = appState.wideGroupMessagesForDevice(),
            onDismiss = { choosing = false },
            onSelect = { appState.updateWideGroupMessagesForAccount(it, accountRef) },
        )
    }
}
