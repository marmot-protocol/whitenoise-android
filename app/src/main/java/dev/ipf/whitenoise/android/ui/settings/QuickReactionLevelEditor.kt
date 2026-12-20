@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.ipf.whitenoise.android.core.RecentEmojiList
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.QUICK_REACTIONS
import dev.ipf.whitenoise.android.state.QUICK_REACTION_SETTING
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingEditor
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.settingForDevice
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.updateSetting
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseChoiceRow
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerPurpose
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerSheet
import dev.ipf.whitenoise.android.ui.conversation.reactions.ConfigureReactionsSheet
import dev.ipf.whitenoise.android.ui.group.chatSettingEditRequest
import dev.ipf.whitenoise.android.ui.rememberRecentEmojiRecentsOwner

/** Reuses the reaction slots and full emoji picker at each settings level. */
internal object QuickReactionLevelEditor : ScopedSettingEditor<List<String>> {
    /** Shows the actual shortcuts in order as the setting's value. */
    @Composable
    override fun label(value: List<String>): String = value.joinToString(" ")

    /** Opens the account or chat reaction list with its inherited default. */
    @Composable
    override fun Editor(request: ScopedSettingEditRequest<List<String>>) {
        QuickReactionEditor(request)
    }
}

/** The installation default. Double-tap remains a device gesture configured here. */
@Composable
internal fun DeviceQuickReactionEditor(
    appState: WhiteNoiseAppState,
    onDismiss: () -> Unit,
) {
    val resolved = appState.settingForDevice(QUICK_REACTION_SETTING)
    QuickReactionEditor(
        ScopedSettingEditRequest(
            explicit = resolved.explicitValue,
            parent = resolved,
            onDismiss = onDismiss,
            onSelect = { appState.updateSetting(QUICK_REACTION_SETTING, SettingScope.Device, it) },
            level = SettingLevel.Device,
            appState = appState,
        ),
    )
}

/** Opens the shared editor from the reaction gear for the chat bound to this controller. */
@Composable
internal fun ChatQuickReactionEditor(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    onDismiss: () -> Unit,
) {
    val owner = appState.settingOwner(controller.boundAccountRef) ?: return
    key(controller, controller.group.groupIdHex, owner) {
        QuickReactionLevelEditor.Editor(appState.chatSettingEditRequest(controller, QUICK_REACTIONS, onDismiss))
    }
}

/** A slot picker visit keeps the unsaved choices, including when Back returns to the editor. */
@Composable
private fun QuickReactionEditor(request: ScopedSettingEditRequest<List<String>>) {
    val appState = request.appState
    val initial = request.explicit ?: request.parent.value
    var draft by rememberSaveable { mutableStateOf(ArrayList(initial)) }
    var slot by rememberSaveable { mutableStateOf<Int?>(null) }
    val device = request.level == SettingLevel.Device
    var doubleTap by rememberSaveable { mutableStateOf(appState?.swipePreferences?.state?.doubleTapReaction) }
    val pickSlot = slot
    if (pickSlot == null) {
        QuickReactionSlots(request, draft, doubleTap, { doubleTap = it }) { index, choices ->
            draft = ArrayList(choices)
            slot = index
        }
    } else {
        EmojiPickerSheet(
            purpose = EmojiPickerPurpose.CONFIGURE_QUICK_REACTION,
            recentEmojis = rememberRecentEmojiRecentsOwner().recents,
            onDismissRequest = { slot = null },
            onEmojiPicked = { choice ->
                draft = ArrayList(RecentEmojiList.withQuickChoiceAt(draft, pickSlot, choice))
                if (device) doubleTap = doubleTap?.takeIf { it in draft }
                slot = null
            },
        )
    }
}

/** Shows the inherited list first at account and chat level, with the same slot controls at all levels. */
@Composable
private fun QuickReactionSlots(
    request: ScopedSettingEditRequest<List<String>>,
    draft: List<String>,
    doubleTap: String?,
    onDoubleTapChange: (String?) -> Unit,
    onPickSlot: (Int, List<String>) -> Unit,
) {
    val device = request.level == SettingLevel.Device
    ConfigureReactionsSheet(
        current = draft,
        doubleTapReaction = doubleTap.takeIf { device },
        onDoubleTapChange = onDoubleTapChange,
        onDismiss = request.onDismiss,
        onApply = { choices ->
            if (device) request.appState?.swipePreferences?.setDoubleTapReaction(doubleTap?.takeIf { it in choices })
            if (device || request.explicit != null || choices != request.parent.value) request.onSelect(choices)
            request.onDismiss()
        },
        onPickSlot = onPickSlot,
        defaultChoice =
            if (device) {
                null
            } else {
                { current, close ->
                    WhiteNoiseChoiceRow(
                        title = scopedDefaultTitle(request.level),
                        subtitle = scopedDefaultSubtitle(request, QuickReactionLevelEditor.label(request.parent.value)),
                        selected = request.explicit == null && current == request.parent.value,
                        modifier = Modifier.testTag("scoped_setting.reaction.shortcuts.option.default"),
                        onClick = {
                            close {
                                request.onSelect(null)
                                request.onDismiss()
                            }
                        },
                    )
                }
            },
    )
}
