package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.probeGroupRelays
import dev.ipf.whitenoise.android.state.setConversationVibrationPattern
import dev.ipf.whitenoise.android.state.updateGroupRelays
import dev.ipf.whitenoise.android.ui.settings.ChatBubbleColorsScreen
import dev.ipf.whitenoise.android.ui.settings.ChatFolderEditScreen
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph
import java.util.Locale

/** All child routes share one measured container transform and dispose their old controls immediately. */
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
@Composable
@NonRestartableComposable
internal fun GroupDetailsRoute(
    morph: SettingsCardMorph,
    viewport: Any,
    motion: Modifier,
    appState: WhiteNoiseAppState,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalSettingsCardMorph provides morph,
        dev.ipf.whitenoise.android.ui.settings.LocalSettingsNativeViewport provides viewport,
    ) {
        dev.ipf.whitenoise.android.ui.common
            .WindowSecureFlag(enabled = !appState.allowChatScreenshotsInChats)
        Box(Modifier.fillMaxSize().then(motion)) { content() }
    }
}

/** Shows [content] as a child route of the details screen with the screen's shared container transform. */
@Suppress("FunctionNaming", "ComposableNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsSheetInputs.detailsRoute(content: @Composable () -> Unit) {
    GroupDetailsRoute(detailsMorph, detailsViewport, detailsMotion, appState, content)
}

/** The relays child route. */
@Suppress("FunctionNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsRelaysPage(
    inputs: GroupDetailsSheetInputs,
    groupFeedback: @Composable () -> Unit,
    actions: GroupDetailsActions,
) {
    val controller = inputs.controller
    val isDm = inputs.isDm
    val subScreens = inputs.subScreens
    BackHandler { subScreens.close() }
    val saving = inputs.activeMutationState.value?.action == GroupMutationAction.GroupRelays
    val editor =
        GroupRelayEditorHooks(
            enabled = controller.canEditGroupSettings && !inputs.review.mutationsBlocked,
            saving = saving,
            probe = { relays -> controller.probeGroupRelays(relays) },
            onSave = { relays, onSaved ->
                actions.runMutation(
                    action = GroupMutationAction.GroupRelays,
                    mutation = { controller.updateGroupRelays(relays) },
                    onSuccess = onSaved,
                )
            },
        )
    inputs.detailsRoute {
        GroupRelaySettingsScreen(
            relays = controller.group.relays,
            isDm = isDm,
            isAdmin = controller.isSelfAdmin,
            onBack = subScreens::close,
            feedback = groupFeedback,
            editor = editor,
        )
    }
}

/**
 * The details screen's child routes, sheets and dialogs, in the order the screen composes them. Returns true when a
 * child route replaced the details list, so the screen stops there. Recomposes with the screen, so its state reads
 * keep their timing.
 */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "ComposableNaming", "ReturnCount")
@Composable
@NonRestartableComposable
internal fun GroupDetailsSheets(
    inputs: GroupDetailsSheetInputs,
    actions: GroupDetailsActions,
): Boolean {
    val appState = inputs.appState
    val controller = inputs.controller
    val subScreens = inputs.subScreens
    val muteControl = inputs.muteControl
    val conversationTitle = inputs.conversationTitle
    val isDm = inputs.isDm
    val conversationVibrationPattern = inputs.conversationVibrationPattern
    val showBubbleColors = inputs.showBubbleColors
    val showNotificationSettings = inputs.showNotificationSettings
    val showGroupInfo = inputs.showGroupInfo
    var showVibrationPatternDialog by inputs.showVibrationPatternDialogState
    var showEditGroup by inputs.showEditGroupState
    var showFolderCreate by inputs.showFolderCreateState
    val onBack = inputs.onBack

    @Composable
    fun detailsRoute(content: @Composable () -> Unit) {
        GroupDetailsRoute(inputs.detailsMorph, inputs.detailsViewport, inputs.detailsMotion, appState, content)
    }

    if (showBubbleColors) {
        BackHandler { subScreens.close() }
        detailsRoute {
            ChatBubbleColorsScreen(
                appState = appState,
                onBack = subScreens::close,
                groupIdHex = controller.group.groupIdHex,
                destination = "bubble-colors",
            )
        }
        return true
    }

    MuteDurationHost(muteControl)

    if (showNotificationSettings) {
        BackHandler { subScreens.close() }
        detailsRoute {
            ConversationNotificationSettingsScreen(
                appState = appState,
                groupIdHex = controller.group.groupIdHex,
                conversationTitle = conversationTitle,
                conversationAvatarUrl = controller.avatarUrl,
                isDm = isDm,
                isMuted = muteControl.muted,
                muteCommandPending = muteControl.pending,
                muteExpiryMillis = muteControl.mutedUntilMs,
                notifyForMode = muteControl.restoreMode,
                vibrationPattern = conversationVibrationPattern,
                onBack = subScreens::close,
                onToggleMute = { turnOn ->
                    if (turnOn) muteControl.requestMute() else muteControl.unmute()
                },
                onChooseVibrationPattern = { showVibrationPatternDialog = true },
            )
        }
        if (showVibrationPatternDialog) {
            VibrationPatternDialog(
                currentPattern = conversationVibrationPattern,
                onDismiss = { showVibrationPatternDialog = false },
                onSelect = { pattern ->
                    showVibrationPatternDialog = false
                    appState.setConversationVibrationPattern(
                        groupIdHex = controller.group.groupIdHex,
                        isDm = isDm,
                        conversationTitle = conversationTitle,
                        pattern = pattern,
                    )
                },
            )
        }
        return true
    }

    BackHandler { onBack() }

    if (showEditGroup) {
        detailsRoute {
            GroupEditScreen(appState = appState, controller = controller, onBack = { showEditGroup = false })
        }
        return true
    }

    val folderAccountRef = appState.activeAccountRef
    if (showFolderCreate && folderAccountRef != null) {
        detailsRoute {
            ChatFolderEditScreen(
                appState = appState,
                accountRef = folderAccountRef,
                folderId = null,
                onClose = { showFolderCreate = false },
                initialManualChatIds = setOf(controller.group.groupIdHex.lowercase(Locale.ROOT)),
            )
        }
        return true
    }

    if (inputs.addMember.showAddMemberState.value && inputs.addMember.canAdministerMembers) {
        GroupDetailsAddMembersRoute(inputs, actions)
        return true
    }

    if (showGroupInfo) {
        inputs.GroupInfoRoute()
        return true
    }

    GroupDetailsReviewDialogs(inputs, actions)
    return false
}
