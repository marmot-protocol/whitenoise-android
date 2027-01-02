@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.overrideCount
import dev.ipf.whitenoise.android.state.settingForAccount
import dev.ipf.whitenoise.android.state.settingForDevice
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.toggleSetting
import dev.ipf.whitenoise.android.state.updateSetting
import dev.ipf.whitenoise.android.translation.ScopedTranslationSettingsLink
import dev.ipf.whitenoise.android.translation.ScopedTranslationSettingsPage
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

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
                if (spec == TRANSLATION_TARGET) TRANSLATION_ENABLED.key.id else spec.key.id,
                summary = spec.description.takeUnless { spec == TRANSLATION_ENABLED },
                alias = spec.aliases,
                account = true,
            )
        }

/** The test tag of [spec]'s row on the Chat defaults page. */
internal fun chatDefaultsRowTag(spec: ScopedSettingSpec<*>): String = "settings.account.${spec.key.id}"

/** The active account's reading preferences and chat controls, which its chats can override. */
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
    var editing by rememberSaveable(accountRef, owner.accountIdHex) { mutableStateOf<String?>(null) }
    Column(
        modifier = Modifier.testTag("settings.chat_defaults.group"),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        AccountReadingSection(appState, accountRef, owner) { editing = it }
        SettingsSection(stringResource(R.string.chat_settings_controls))
        val controls = chatControlSpecs.mapNotNull { accountRowState(appState, it, accountRef, owner) }
        SettingsGroup(destination = SettingsDetail.ChatDefaults, surface = "chat-defaults-controls") {
            accountScopedRows(controls) { editing = it }
        }
    }
    val onDismiss = { editing = null }
    when (val open = SCOPED_SETTINGS.firstOrNull { it.key.id == editing }) {
        null -> Unit
        TRANSLATION_ENABLED, TRANSLATION_TARGET -> {
            val mode = accountEditRequest(appState, TRANSLATION_ENABLED, accountRef, owner, onDismiss)
            val target = accountEditRequest(appState, TRANSLATION_TARGET, accountRef, owner, onDismiss)
            if (mode != null && target != null) {
                ScopedTranslationSettingsPage(
                    mode = mode,
                    language = target,
                    languageTag = chatDefaultsRowTag(TRANSLATION_TARGET),
                    onDismiss = onDismiss,
                    openLanguageOnEntry = open == TRANSLATION_TARGET,
                )
            }
        }
        else -> AccountSettingPicker(appState, open, accountRef, owner, onDismiss)
    }
}

/** Keeps both translation results searchable and lets a target-language result open the catalog directly. */
@Composable
private fun AccountReadingSection(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    owner: SettingOwner,
    onOpen: (String) -> Unit,
) {
    val rows = chatReadingSpecs.mapNotNull { accountRowState(appState, it, accountRef, owner) }
    val mode = appState.settingForAccount(TRANSLATION_ENABLED.key, accountRef) ?: return
    val target = appState.settingForAccount(TRANSLATION_TARGET.key, accountRef) ?: return
    val fromLanguageSearch = LocalSettingsSearchTarget.current?.id == "ChatDefaults.${TRANSLATION_TARGET.key.id}"
    SettingsSection(stringResource(R.string.chat_settings_reading_appearance))
    SettingsGroup(destination = SettingsDetail.ChatDefaults, surface = "chat-defaults-reading") {
        row(TRANSLATION_ENABLED.key.id) { rowContext ->
            ScopedTranslationSettingsLink(rowContext, mode, target, chatDefaultsRowTag(TRANSLATION_ENABLED)) {
                onOpen(if (fromLanguageSearch) TRANSLATION_TARGET.key.id else TRANSLATION_ENABLED.key.id)
            }
        }
        accountScopedRows(rows, onOpen)
    }
}

/** Reveals each individual setting at its existing search row ID. */
private fun SettingsGroupScope.accountScopedRows(
    rows: List<ScopedSettingRowState>,
    onOpen: (String) -> Unit,
) {
    rows.forEach { state ->
        scopedSettingRow(state, chatDefaultsRowTag(state.spec)) { onOpen(state.spec.key.id) }
    }
}

/** An account’s effective value, or no row while the owner is loading. */
@Composable
private fun <T : Any> accountRowState(
    appState: WhiteNoiseAppState,
    spec: ScopedSettingSpec<T>,
    accountRef: String?,
    owner: SettingOwner,
): ScopedSettingRowState? {
    val boolSpec = spec.inlineBooleanSpec
    if (boolSpec != null) {
        val setting = appState.settingForAccount(boolSpec.key, accountRef) ?: return null
        val device = appState.settingForDevice(boolSpec.key)
        val customizedChats = appState.scopedSettings.overrideCount(owner, setOf(boolSpec.key))
        return boolSpec.rowState(
            resolved = setting,
            level = SettingLevel.Account,
            booleanState =
                ScopedBooleanSwitchState(
                    checked = setting.value,
                    parentValue = device.value,
                    customizedChats = customizedChats,
                    onToggle = { appState.toggleSetting(boolSpec.key, SettingScope.Account(owner)) },
                    onResetToDefault = { appState.updateSetting(boolSpec.key, SettingScope.Account(owner), null) },
                ),
        )
    }
    val setting = appState.settingForAccount(spec.key, accountRef) ?: return null
    return spec.rowState(setting, SettingLevel.Account)
}

/** Saves the choice to [accountRef], the account that opened the picker. */
@Composable
private fun <T : Any> AccountSettingPicker(
    appState: WhiteNoiseAppState,
    spec: ScopedSettingSpec<T>,
    accountRef: String?,
    owner: SettingOwner,
    onDismiss: () -> Unit,
) {
    val request = accountEditRequest(appState, spec, accountRef, owner, onDismiss) ?: return
    ScopedSettingPicker(spec, request)
}

/** The edit request and override count for the account that opened the page. */
private fun <T : Any> accountEditRequest(
    appState: WhiteNoiseAppState,
    spec: ScopedSettingSpec<T>,
    accountRef: String?,
    owner: SettingOwner,
    onDismiss: () -> Unit,
): ScopedSettingEditRequest<T>? {
    val resolved = appState.settingForAccount(spec.key, accountRef) ?: return null
    return ScopedSettingEditRequest(
        explicit = resolved.explicitValue,
        parent = appState.settingForDevice(spec.key),
        onDismiss = onDismiss,
        onSelect = { appState.updateSetting(spec.key, SettingScope.Account(owner), it) },
        level = SettingLevel.Account,
        appState = appState,
        customizedChats = appState.scopedSettings.overrideCount(owner, setOf(spec.key)),
    )
}
