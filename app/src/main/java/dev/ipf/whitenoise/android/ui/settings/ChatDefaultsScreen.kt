@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SCOPED_SETTINGS
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.overrideCount
import dev.ipf.whitenoise.android.state.settingForAccount
import dev.ipf.whitenoise.android.state.settingForDevice
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.updateSettingForAccount
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** Search entries for the Account hub's Chat defaults row and each setting on that page, built from the registry. */
internal fun chatDefaultsSearchEntries(): List<SettingsSearchEntry> =
    listOf(
        hubEntry(
            "Account.chat_defaults",
            R.string.chat_defaults,
            R.string.account,
            SettingsDetail.Account,
            "search.Account.1",
            "chat_defaults",
            account = true,
        ),
    ) +
        SCOPED_SETTINGS.map { spec ->
            hubEntry(
                "ChatDefaults.${spec.key.id}",
                spec.title,
                R.string.chat_defaults,
                SettingsDetail.ChatDefaults,
                "search.ChatDefaults.1",
                spec.key.id,
                summary = spec.description,
                alias = spec.aliases,
                account = true,
            )
        }

/** The test tag of [spec]'s row on the Chat defaults page. */
internal fun chatDefaultsRowTag(spec: ScopedSettingSpec<*>): String = "settings.account.${spec.key.id}"

/** The active account's Chat defaults: one row per scoped setting, which its chats follow unless they choose. */
@Composable
internal fun ChatDefaultsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    SettingsScaffold(title = stringResource(R.string.chat_defaults), onBack = onBack) {
        SettingsList {
            item(key = "search.ChatDefaults.1") { ChatDefaultsGroup(appState) }
        }
    }
}

/** The active account's scoped settings rows and the picker of the one being edited. */
@Composable
private fun ChatDefaultsGroup(appState: WhiteNoiseAppState) {
    val accountRef = appState.activeAccountRef
    val owner = appState.settingOwner(accountRef) ?: return
    // Keyed on the account so a switch closes the picker instead of saving the choice to the new account.
    var editing by rememberSaveable(accountRef) { mutableStateOf<String?>(null) }
    val rows = SCOPED_SETTINGS.mapNotNull { accountRowState(appState, it, accountRef, owner) }
    SettingsGroup(
        modifier = Modifier.testTag("settings.chat_defaults.group"),
        destination = SettingsDetail.ChatDefaults,
        surface = "chat-defaults",
    ) {
        rows.forEach { state ->
            scopedSettingRow(state, chatDefaultsRowTag(state.spec)) { editing = state.spec.key.id }
        }
    }
    val open = SCOPED_SETTINGS.firstOrNull { it.key.id == editing }
    if (open != null) {
        AccountSettingPicker(appState, open, accountRef) { editing = null }
    }
}

/** The account row of [spec] with its customized-chat count, or null before the account loads. */
@Composable
private fun <T : Any> accountRowState(
    appState: WhiteNoiseAppState,
    spec: ScopedSettingSpec<T>,
    accountRef: String?,
    owner: SettingOwner,
): ScopedSettingRowState? {
    val resolved = appState.settingForAccount(spec.key, accountRef) ?: return null
    return spec.rowState(resolved, appState.scopedSettings.overrideCount(owner, setOf(spec.key)))
}

/** The account picker; it saves to [accountRef], the account it opened for, whatever account is active by then. */
@Composable
private fun <T : Any> AccountSettingPicker(
    appState: WhiteNoiseAppState,
    spec: ScopedSettingSpec<T>,
    accountRef: String?,
    onDismiss: () -> Unit,
) {
    val resolved = appState.settingForAccount(spec.key, accountRef) ?: return
    ScopedSettingPicker(
        spec,
        ScopedSettingEditRequest(
            explicit = resolved.explicitValue,
            parent = appState.settingForDevice(spec.key),
            onDismiss = onDismiss,
            onSelect = { appState.updateSettingForAccount(spec.key, it, accountRef) },
            appState = appState,
        ),
    )
}
