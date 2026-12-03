package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.TtsAutoReadOverride
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.resolveConversationAutoRead
import dev.ipf.whitenoise.android.ui.group.ConversationMuteControl
import dev.ipf.whitenoise.android.ui.group.MuteDurationHost
import dev.ipf.whitenoise.android.ui.group.isCurrentGroupMutationOwner
import dev.ipf.whitenoise.android.ui.group.rememberConversationMuteControl

internal class ConversationHeaderAccountActions(
    val readAloudOn: Boolean?,
    val muteControl: ConversationMuteControl?,
)

/** Reads the optional controls from the active account and mounts the mute duration picker. */
@Composable
@NonRestartableComposable
internal fun rememberConversationHeaderAccountActions(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    headerShortcuts: List<HeaderShortcut>,
): ConversationHeaderAccountActions {
    val headerSettingsOwner = controller.isCurrentGroupMutationOwner(appState, appState.runtimeGeneration)
    val readAloudOn =
        if (headerSettingsOwner && HeaderShortcut.ReadAloud in headerShortcuts && appState.ttsCanOfferPlayback) {
            val autoRead by appState.ttsAutoReadPreferences.state.collectAsState()
            controller.boundAccountRef?.let {
                resolveConversationAutoRead(
                    autoRead.globalDefaultEnabled,
                    appState.ttsAutoReadPreferences.overrideFor(it, controller.group.groupIdHex),
                )
            }
        } else {
            null
        }
    val muteControl =
        if (headerSettingsOwner && HeaderShortcut.MuteUnmute in headerShortcuts) {
            rememberConversationMuteControl(appState, controller)
        } else {
            null
        }
    muteControl?.let { MuteDurationHost(it) }
    return ConversationHeaderAccountActions(readAloudOn, muteControl)
}

/** Rechecks account ownership because it can change between composition and the tap. */
internal fun toggleHeaderReadAloud(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    on: Boolean?,
) {
    if (!controller.isCurrentGroupMutationOwner(appState, appState.runtimeGeneration)) return
    appState.setConversationAutoReadOverride(
        controller.group.groupIdHex,
        if (on == true) TtsAutoReadOverride.OFF else TtsAutoReadOverride.ON,
    )
}
