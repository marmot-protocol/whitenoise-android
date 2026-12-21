@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.SCOPED_SETTINGS
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.settingChatParent
import dev.ipf.whitenoise.android.state.settingForChat
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.toggleSetting
import dev.ipf.whitenoise.android.state.updateSetting
import dev.ipf.whitenoise.android.translation.ScopedTranslationSettingsPage
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET
import dev.ipf.whitenoise.android.ui.settings.ScopedBooleanSwitchState
import dev.ipf.whitenoise.android.ui.settings.ScopedSettingPicker
import dev.ipf.whitenoise.android.ui.settings.ScopedSettingRowState
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.inlineBooleanSpec
import dev.ipf.whitenoise.android.ui.settings.rowState
import dev.ipf.whitenoise.android.ui.settings.scopedSettingRow

/** The test tag of [spec]'s row in a chat's Chat settings. */
internal fun chatSettingRowTag(spec: ScopedSettingSpec<*>): String = "chat_info.${spec.key.id}"

/** The chat overview combines translation settings and hides group-only controls from DMs. */
internal fun chatScopedSettings(isDm: Boolean): List<ScopedSettingSpec<*>> =
    SCOPED_SETTINGS.filterNot { spec ->
        spec == TRANSLATION_TARGET || (isDm && spec.groupsOnly)
    }

/** Each scoped setting's row state in this chat. */
@Composable
internal fun chatScopedRowStates(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    isDm: Boolean,
): List<ScopedSettingRowState> = chatScopedSettings(isDm).map { chatRowState(appState, controller, it) }

/** The row of [spec] in this chat, resolved for the chat's own account. */
@Composable
private fun <T : Any> chatRowState(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    spec: ScopedSettingSpec<T>,
): ScopedSettingRowState {
    val groupIdHex = controller.group.groupIdHex
    val accountRef = controller.boundAccountRef
    val boolSpec = spec.inlineBooleanSpec
    if (boolSpec != null) {
        val resolved = appState.settingForChat(boolSpec.key, groupIdHex, accountRef)
        val parent = appState.settingChatParent(boolSpec.key, accountRef)
        val owner = appState.settingOwner(accountRef)
        return boolSpec.rowState(
            resolved = resolved,
            level = SettingLevel.Chat,
            booleanState =
                ScopedBooleanSwitchState(
                    checked = resolved.value,
                    parentValue = parent.value,
                    enabled = owner != null,
                    onToggle = {
                        owner?.let { appState.toggleSetting(boolSpec.key, SettingScope.Chat(it, groupIdHex)) }
                    },
                    onResetToDefault = {
                        owner?.let { appState.updateSetting(boolSpec.key, SettingScope.Chat(it, groupIdHex), null) }
                    },
                ),
        )
    }
    val resolved = appState.settingForChat(spec.key, groupIdHex, accountRef)
    return spec.rowState(resolved, SettingLevel.Chat)
}

/** Adds a row per scoped setting in [rows]; tapping one passes its setting id to [onOpen]. */
internal fun SettingsGroupScope.chatScopedSettingRows(
    rows: List<ScopedSettingRowState>,
    onOpen: (String) -> Unit,
) {
    rows.forEach { state ->
        scopedSettingRow(state, chatSettingRowTag(state.spec)) { onOpen(state.spec.key.id) }
    }
}

/** The picker of setting [settingId] in this chat; Default follows the chat's account, or the device before then. */
@Composable
internal fun ChatScopedSettingPicker(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    settingId: String,
    isDm: Boolean,
    onDismiss: () -> Unit,
) {
    val spec = chatScopedSettings(isDm).firstOrNull { it.key.id == settingId } ?: return
    if (spec == TRANSLATION_ENABLED) {
        ScopedTranslationSettingsPage(
            appState.chatSettingEditRequest(controller, TRANSLATION_ENABLED, onDismiss),
            appState.chatSettingEditRequest(controller, TRANSLATION_TARGET, onDismiss),
            chatSettingRowTag(TRANSLATION_TARGET),
            onDismiss,
        )
    } else {
        ChatSettingPicker(appState, controller, spec, onDismiss)
    }
}

/** The picker of [spec] in this chat; it saves to the chat's own account. */
@Composable
private fun <T : Any> ChatSettingPicker(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    spec: ScopedSettingSpec<T>,
    onDismiss: () -> Unit,
) {
    ScopedSettingPicker(spec, appState.chatSettingEditRequest(controller, spec, onDismiss))
}

/** The edit request of [spec] in this chat, for a picker or a page of its own. */
internal fun <T : Any> WhiteNoiseAppState.chatSettingEditRequest(
    controller: ConversationController,
    spec: ScopedSettingSpec<T>,
    onDismiss: () -> Unit,
): ScopedSettingEditRequest<T> {
    val groupIdHex = controller.group.groupIdHex
    val accountRef = controller.boundAccountRef
    val owner = settingOwner(accountRef)
    return ScopedSettingEditRequest(
        explicit = settingForChat(spec.key, groupIdHex, accountRef).explicitValue,
        parent = settingChatParent(spec.key, accountRef),
        onDismiss = onDismiss,
        onSelect = { value -> owner?.let { updateSetting(spec.key, SettingScope.Chat(it, groupIdHex), value) } },
        level = SettingLevel.Chat,
        appState = this,
    )
}
