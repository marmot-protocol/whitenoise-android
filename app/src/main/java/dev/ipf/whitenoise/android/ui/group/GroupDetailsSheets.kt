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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.inviteMembers
import dev.ipf.whitenoise.android.state.setConversationVibrationPattern
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactPickerScreen
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.common.rememberConversationGroupAvatar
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
) {
    val controller = inputs.controller
    val isDm = inputs.isDm
    val subScreens = inputs.subScreens
    BackHandler { subScreens.close() }
    inputs.detailsRoute {
        GroupRelaySettingsScreen(
            relays = controller.group.relays,
            isDm = isDm,
            isAdmin = controller.isSelfAdmin,
            onBack = subScreens::close,
            feedback = groupFeedback,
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
    val activeMutation by inputs.activeMutationState
    val onBack = inputs.onBack
    val canAdministerMembers = inputs.addMember.canAdministerMembers
    val rosterReady = inputs.addMember.rosterReady
    val activeAccountIdHex = inputs.addMember.activeAccountIdHex
    var showAddMember by inputs.addMember.showAddMemberState
    val addMemberAutoOpened by inputs.addMember.addMemberAutoOpenedState
    val addReviewOpen = inputs.addMember.addReviewOpen
    val addSelection = inputs.addMember.addSelection
    val addAdminSelection = inputs.addMember.addAdminSelection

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

    if (showAddMember && canAdministerMembers) {
        val adding = activeMutation?.action == GroupMutationAction.InviteMember
        val inviteProjection =
            largeGroupInviteProjection(
                rosterReady = rosterReady,
                authoritativeMemberIds = controller.members.map { it.memberIdHex },
                activeAccountIdHex = activeAccountIdHex,
                pendingInviteMemberIds = controller.pendingInviteMemberRefs,
                stagedRecipientIds = addSelection.map { it.accountIdHex },
            )

        /** Submits the currently staged, normalized recipients and closes the picker only after native success. */
        fun submitSelectedInvites(
            selected: List<RecipientSearch.Candidate> = addSelection.toList(),
            selectedAdmins: Set<String> = addAdminSelection.toSet(),
        ) {
            if (!canAdministerMembers || !rosterReady) return
            val refs = selected.map { it.accountIdHex }
            val admins = refs.filter { id -> selectedAdmins.any { it.equals(id, ignoreCase = true) } }
            actions.runMutation(
                action = GroupMutationAction.InviteMember,
                mutation = { controller.inviteMembers(refs, initialAdminRefs = admins) },
            )
        }

        val reviewAvatar = rememberConversationGroupAvatar(appState, controller)
        detailsRoute {
            ContactPickerScreen(
                reviewGroup =
                    MemberReviewGroup(
                        controller.group.groupIdHex,
                        conversationTitle,
                        reviewAvatar.pictureUrl,
                        reviewAvatar.image,
                        groupAnimation = reviewAvatar.groupAnimation,
                    ),
                appState = appState,
                title = stringResource(R.string.add_member),
                selected = addSelection,
                reviewOpen = addReviewOpen,
                onBack = {
                    // When auto-opened from the empty-group CTA, Back returns to the
                    // conversation (via the details onBack) rather than exposing the
                    // details body the user never intended to see.
                    if (!adding) {
                        addReviewOpen.value = false
                        addSelection.clear()
                        addAdminSelection.clear()
                        if (addMemberAutoOpened) onBack() else showAddMember = false
                    }
                },
                onConfirm = { submitSelectedInvites() },
                reviewDescription =
                    if (inviteProjection?.shouldWarn == true) {
                        stringResource(R.string.large_group_invite_confirm_message)
                    } else {
                        null
                    },
                confirmIcon = ImageVector.vectorResource(R.drawable.ic_check),
                initialAdminIds = addAdminSelection.toSet(),
                onInitialAdminChange = { member, admin ->
                    if (!adding && canAdministerMembers) {
                        addAdminSelection.removeAll { it.equals(member.accountIdHex, ignoreCase = true) }
                        val selected =
                            addSelection.any {
                                it.accountIdHex.equals(member.accountIdHex, ignoreCase = true)
                            }
                        if (admin && selected) {
                            addAdminSelection.add(member.accountIdHex)
                        }
                    }
                },
                confirmLabel = stringResource(R.string.add_member),
                // The picker opens optimistically from the seed, but the commit
                // needs the authoritative roster: hold the confirm busy until it
                // lands instead of letting a tap hit the controller's gate silently.
                busy = adding || controller.mutationInFlight || !rosterReady,
                autoSelectResolvedIdentifier = true,
                excludeAccountIdHexes =
                    (
                        controller.presentedMembers.map { it.memberIdHex } + controller.pendingInviteMemberRefs
                    ).toSet(),
                footer = {
                    if (inviteProjection?.shouldWarn == true) {
                        LargeGroupInviteWarningBanner()
                    }
                },
            )
        }
        return true
    }

    if (showGroupInfo) {
        BackHandler { subScreens.close() }
        detailsRoute {
            GroupInfoScreen(
                groupIdHex = controller.group.groupIdHex,
                nostrGroupIdHex = controller.group.nostrGroupIdHex,
                onBack = subScreens::close,
            )
        }
        return true
    }

    GroupDetailsReviewDialogs(inputs, actions)
    return false
}
