package dev.ipf.whitenoise.android.ui.group

import android.content.ActivityNotFoundException
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.GroupPushDebugInfoFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.LeaveAction
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cancelBlockedLeave
import dev.ipf.whitenoise.android.state.conversationNotifyMode
import dev.ipf.whitenoise.android.state.conversationVibrationPattern
import dev.ipf.whitenoise.android.state.exportConversationTranscriptFile
import dev.ipf.whitenoise.android.state.inviteProfileToGroups
import dev.ipf.whitenoise.android.state.offersLocalAbandonment
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.profileAddableGroupsState
import dev.ipf.whitenoise.android.ui.chats.newchat.DangerActionRow
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupActingAccountIdentity
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMemberReviewPair
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.PreparedGroupAvatarContent
import dev.ipf.whitenoise.android.ui.common.conversationGroupAvatarAsset
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.common.rememberConversationGroupAvatar
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationMotionEnabled
import dev.ipf.whitenoise.android.ui.medialibrary.MediaLibraryRoute
import dev.ipf.whitenoise.android.ui.medialibrary.SharedContentCategory
import dev.ipf.whitenoise.android.ui.medialibrary.rememberSharedAttachmentCategories
import dev.ipf.whitenoise.android.ui.medialibrary.rememberSharedMediaTiles
import dev.ipf.whitenoise.android.ui.profile.ProfileAddToGroupsScreen
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAccountWideGroups
import dev.ipf.whitenoise.android.ui.profile.rememberProfileGroupPickerState
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
internal fun GroupDetailsLocalDeleteControl(
    isDm: Boolean,
    readOnlyInvite: Boolean,
    isSelfMember: Boolean,
    membersVerified: Boolean,
    enabled: Boolean,
    inProgress: Boolean,
    onDeleteConfirmed: () -> Unit,
    identity: (@Composable () -> Unit)? = null,
    ownerKey: Any? = Unit,
) {
    if (readOnlyInvite || isSelfMember || !membersVerified) return
    var confirmOpen by remember(ownerKey) { mutableStateOf(false) }
    val currentDeleteAllowed by rememberUpdatedState(enabled && !inProgress)
    val deleteLabel = if (isDm) R.string.chat_row_action_delete_chat else R.string.chat_row_action_delete_group
    val dialogTitle = if (isDm) R.string.delete_chat_dialog_title else R.string.delete_group_dialog_title
    val dialogMessage = if (isDm) R.string.delete_chat_dialog_message else R.string.delete_group_dialog_message
    DangerActionRow(
        icon = ImageVector.vectorResource(R.drawable.ic_delete),
        title = stringResource(deleteLabel),
        enabled = enabled,
        inProgress = inProgress,
        onClick = { confirmOpen = true },
    )
    if (confirmOpen) {
        val request = remember(ownerKey) { Any() }
        ConfirmDialog(
            ownerKey = ownerKey to request,
            title = stringResource(dialogTitle),
            message = stringResource(dialogMessage),
            confirmLabel = stringResource(R.string.delete_group_confirm),
            onConfirm = {
                if (confirmOpen) {
                    confirmOpen = false
                    if (currentDeleteAllowed) onDeleteConfirmed()
                }
            },
            onDismiss = { confirmOpen = false },
            destructive = true,
            identity = identity.takeUnless { isDm },
            confirmEnabled = enabled,
        )
    }
}

/** Save just the stable picker fields needed to restore an in-progress Add Members selection. */
internal val AddMemberSelectionSaver =
    listSaver<SnapshotStateList<RecipientSearch.Candidate>, String>(
        save = { selected ->
            selected.flatMap { candidate ->
                listOf(candidate.accountIdHex, candidate.displayName, candidate.npub)
            }
        },
        restore = { saved ->
            saved
                .chunked(3)
                .mapNotNull { fields ->
                    fields.takeIf { it.size == 3 }?.let {
                        RecipientSearch.Candidate(
                            accountIdHex = it[0],
                            displayName = it[1],
                            npub = it[2],
                        )
                    }
                }.toMutableStateList()
        },
    )

private val InitialAdminSelectionSaver =
    listSaver<SnapshotStateList<String>, String>(save = { it.toList() }, restore = { it.toMutableStateList() })

/** Chat overview that keeps native membership, moderation and notification owners behind its presentation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupDetailsScreen(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    onBack: () -> Unit,
    onLeft: () -> Unit,
    // Jump back to a message in the conversation (Shared Media tile tap). The
    // caller closes details and reuses the existing focus-scroll mechanism.
    onJumpToMessage: (String) -> Unit = {},
    // When true (empty-group CTA), open the shared add-member sheet after the
    // details screen is mounted so the initial invite path reuses later-add UI.
    autoOpenAddMember: Boolean = false,
    onAutoOpenAddMemberConsumed: () -> Unit = {},
    // When true (header Members shortcut), open the members page directly; Back from it leaves details.
    autoOpenMembers: Boolean = false,
    onAutoOpenMembersConsumed: () -> Unit = {},
    // Close details and raise the conversation's message search.
    onOpenSearch: (() -> Unit)? = null,
    onOpenActivity: (() -> Unit)? = null,
    activityTitle: String? = null,
    onStartGroupWithPeer: (RecipientSearch.Candidate) -> Unit = {},
    onStartGroupWithPeerMeasured: ((RecipientSearch.Candidate, androidx.compose.ui.geometry.Rect?) -> Unit)? = null,
) {
    PreparedGroupAvatarContent(
        appState,
        listOfNotNull(conversationGroupAvatarAsset(appState, controller)),
        controller.boundAccountRef,
        surfaceIdentity = controller,
    ) {
        val reviewRuntime = remember(controller) { appState.runtimeGeneration }
        val detailsScrollState = key(controller) { rememberScrollState() }
        // The overview header shares the retained viewport's lifetime, including child destinations.
        val detailsScrollBehavior =
            key(controller) {
                TopAppBarDefaults.pinnedScrollBehavior(
                    state = rememberTopAppBarState(initialContentOffset = -detailsScrollState.value.toFloat()),
                )
            }
        LaunchedEffect(detailsScrollState, detailsScrollBehavior) {
            snapshotFlow { detailsScrollState.value }.collect {
                detailsScrollBehavior.state.contentOffset = -it.toFloat()
            }
        }
        // Child destinations replace the scaffold; retain its geometry with the retained scroll owner.
        val nameBottomState = remember(controller) { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
        val nameBottom by nameBottomState
        val headerBottomState = remember(controller) { mutableFloatStateOf(0f) }
        val headerBottom by headerBottomState
        val showHeaderIdentityState =
            remember(detailsScrollState, controller) {
                derivedStateOf { detailsScrollState.value > 0 && headerBottom > 0f && nameBottom <= headerBottom }
            }
        val showHeaderIdentity by showHeaderIdentityState
        val membersListState = key(controller) { rememberLazyListState() }
        // Saved together so a recreated shortcut-opened Members page reopens with its Back-to-chat origin.
        val membersExpandedState =
            rememberSaveable(controller.group.groupIdHex) { mutableStateOf(autoOpenMembers && !controller.isDm) }
        var membersExpanded by membersExpandedState
        val membersAutoOpenedState =
            rememberSaveable(controller.group.groupIdHex) { mutableStateOf(autoOpenMembers) }
        var membersAutoOpened by membersAutoOpenedState
        val memberSearchOpenState = remember(controller) { mutableStateOf(false) }
        val memberQueryState = remember(controller, appState.activeAccountRef) { mutableStateOf("") }
        val memberQuery by memberQueryState
        val memberSearchRetryState = remember(controller) { mutableIntStateOf(0) }
        val memberSearchRetry by memberSearchRetryState
        val memberResolution =
            rememberGroupMemberSearchResolution(memberQuery, appState, controller, memberSearchRetry)
        // Reuse the established account/runtime admission owner for protected route drawing.
        if (appState.appLock.screenVisible || !controller.isCurrentGroupMutationOwner(appState, reviewRuntime)) {
            BackHandler { onBack() }
            return@PreparedGroupAvatarContent
        }
        val subScreens = rememberChatDetailsSubScreens(controller) // On the shell's route stack inside the shell.
        val showEditGroupState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var showEditGroup by showEditGroupState
        val showGroupInfo = subScreens.current == ChatDetailsDestination.GroupInfo
        val showNotificationSettings = subScreens.current == ChatDetailsDestination.NotificationSettings
        val showVibrationPatternDialogState = remember { mutableStateOf(false) }
        val showDmAddToGroupsState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var showDmAddToGroups by showDmAddToGroupsState
        val mediaLibraryCategoryState = remember(controller) { mutableStateOf<SharedContentCategory?>(null) }
        var mediaLibraryCategory by mediaLibraryCategoryState
        val showBubbleColors = subScreens.current == ChatDetailsDestination.BubbleColors
        val showFolderCreateState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var showFolderCreate by showFolderCreateState
        val addingDmPeerToGroupsState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var addingDmPeerToGroups by addingDmPeerToGroupsState
        // A requested picker stays closed until the roster is authoritative. This
        // avoids excluding candidates against a stale or empty member snapshot.
        val showAddMemberState =
            rememberSaveable(controller.group.groupIdHex, appState.activeAccountRef) {
                mutableStateOf(false)
            }
        var showAddMember by showAddMemberState
        // Saved with the staged selection so an open invite review survives recreation alongside it.
        val addReviewOpen =
            rememberSaveable(controller.group.groupIdHex, appState.activeAccountRef) { mutableStateOf(false) }
        val addSelection =
            rememberSaveable(
                controller.group.groupIdHex,
                appState.activeAccountRef,
                saver = AddMemberSelectionSaver,
            ) {
                mutableStateListOf<RecipientSearch.Candidate>()
            }
        val addAdminSelection =
            rememberSaveable(
                controller.group.groupIdHex,
                appState.activeAccountRef,
                saver = InitialAdminSelectionSaver,
            ) {
                mutableStateListOf<String>()
            }
        LaunchedEffect(addSelection.map { it.accountIdHex }) {
            addAdminSelection.removeAll { admin ->
                addSelection.none { it.accountIdHex.equals(admin, ignoreCase = true) }
            }
        }
        val addMemberAutoOpenedState =
            rememberSaveable(controller.group.groupIdHex) { mutableStateOf(autoOpenAddMember) }
        var addMemberAutoOpened by addMemberAutoOpenedState
        // Sole-admin "Transfer admin first" picker. Surfaced from the blocked
        // leave path and the Admins prompt so a trapped sole admin can hand the
        // role to another member (issue #417).
        val showTransferAdminState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var showTransferAdmin by showTransferAdminState
        val disbandConfirmOpenState =
            remember(controller, appState.activeAccountRef, appState.runtimeGeneration) { mutableStateOf(false) }
        val accountDevicesConfirmOpenState = rememberGroupAccountDevicesConfirmation(controller)
        var accountDevicesConfirmOpen by accountDevicesConfirmOpenState
        val accountDevicesReadiness =
            observeGroupAccountDevicesReadiness(controller) { accountDevicesConfirmOpen = false }
        // #1131: when set, the transfer-admin picker is being used as the first step
        // of a sole-admin Leave (3+ members) — picking transfers admin then leaves,
        // rather than the standalone transfer-only action. Holds the group name for
        // the leave call/toast.
        val transferThenLeaveNameState = remember(controller.group.groupIdHex) { mutableStateOf<String?>(null) }
        var transferThenLeaveName by transferThenLeaveNameState
        // Follow remote admin changes while the details screen stays open.
        GroupManagementSnapshotRefreshEffect(controller)
        val mlsStateState = remember(controller.group.groupIdHex) { mutableStateOf<AppGroupMlsStateFfi?>(null) }
        var mlsState by mlsStateState
        val mlsLoadingState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var mlsLoading by mlsLoadingState
        val pushDebugInfoState = remember(controller.group.groupIdHex) { mutableStateOf<GroupPushDebugInfoFfi?>(null) }
        var pushDebugInfo by pushDebugInfoState
        val pushDebugLoadingState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var pushDebugLoading by pushDebugLoadingState
        // Scoped to the visible group; the controller mutation continues on appState
        // if the user switches conversations, but this sheet stops tracking it.
        val activeMutationState =
            remember(controller, appState.activeAccountRef) {
                mutableStateOf<ActiveGroupMutation?>(null)
            }
        var activeMutation by activeMutationState
        // Tap-time archive direction, recorded before the mutation coroutine is
        // dispatched so the menu's progress label can never read the pre-intent
        // presented state and show the opposite direction.
        val pendingReview =
            remember(controller, appState.activeAccountRef, appState.runtimeGeneration) {
                DetailsReviewSlot()
            }
        var pendingConfirm by pendingReview
        // #3310: the reviewed local-abandonment target and a Leave that did not finish, scoped to this account.
        val abandonment = remember(controller, appState.activeAccountRef) { GroupAbandonmentReview() }
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val transcriptSave = rememberConversationTranscriptSave(appState, controller)
        val transcriptExportInFlightState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        var transcriptExportInFlight by transcriptExportInFlightState
        val pendingTranscriptShareFileState =
            remember(controller.group.groupIdHex) { mutableStateOf<java.io.File?>(null) }
        var pendingTranscriptShareFile by pendingTranscriptShareFileState
        val transcriptShareLauncher =
            rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                pendingTranscriptShareFile?.delete()
                pendingTranscriptShareFile = null
            }
        val clipboard = rememberClipboardCopier()
        val readOnlyInvite = controller.group.pendingConfirmation
        val isDm = controller.isDm
        val groupTerminal = controller.group.disbanding || controller.group.disbanded
        val rosterReady = controller.memberRosterState == GroupRosterLoadState.READY
        val canEdit = controller.canEditGroupSettings
        // Presentation-only: a warm member seed plus the admin list on the group
        // record enables administration on the first frame; the invite commit
        // still requires the authoritative roster inside the controller.
        val canAdministerMembers =
            !isDm &&
                canEdit &&
                memberAdministrationPresentable(controller.memberRosterState, controller.seededSelfMember)
        val mutationOwnerCurrent = controller.isCurrentGroupMutationOwner(appState, reviewRuntime)
        val mutationsBlocked = activeMutation != null || controller.mutationInFlight || !mutationOwnerCurrent
        val openAddMembers = {
            addMemberAutoOpened = false
            showAddMember = true
        }
        val detailsOpenedAtMs = remember(controller.group.groupIdHex) { SystemClock.elapsedRealtime() }
        var administrationLatencyReported by remember(controller.group.groupIdHex) { mutableStateOf(false) }
        LaunchedEffect(canAdministerMembers) {
            if (canAdministerMembers && !administrationLatencyReported) {
                administrationLatencyReported = true
                reportMemberAdministrationEnabledLatency(
                    elapsedMs = SystemClock.elapsedRealtime() - detailsOpenedAtMs,
                    rosterState = controller.memberRosterState,
                )
            }
        }
        LaunchedEffect(autoOpenMembers) {
            if (autoOpenMembers && !isDm) {
                membersAutoOpened = true
                membersExpanded = true
                onAutoOpenMembersConsumed()
            }
        }
        LaunchedEffect(autoOpenAddMember, canAdministerMembers) {
            if (autoOpenAddMember && canAdministerMembers) {
                addMemberAutoOpened = true
                showAddMember = true
                onAutoOpenAddMemberConsumed()
            }
        }
        LaunchedEffect(canAdministerMembers) {
            if (!canAdministerMembers) {
                showAddMember = false
                addReviewOpen.value = false
                addSelection.clear()
                addAdminSelection.clear()
            }
        }
        val noShareTargetText = stringResource(R.string.no_share_target_available)
        val groupTitleCopy = rememberGroupTitleCopy()
        appState.profileRevisionForCompose
        val conversationTitle = controller.title(groupTitleCopy)
        val actingMemberHex = controller.boundAccountIdHex?.takeIf(String::isNotBlank)
        val reviewIdentity: @Composable (String) -> Unit = { memberHex ->
            val avatar = rememberConversationGroupAvatar(appState, controller)
            GroupActingAccountIdentity(appState, controller.boundAccountRef)
            GroupMemberReviewPair(
                appState = appState,
                group =
                    MemberReviewGroup(
                        controller.group.groupIdHex,
                        conversationTitle,
                        avatar.pictureUrl,
                        avatar.image,
                        groupAnimation = avatar.groupAnimation,
                    ),
                member = RecipientSearch.Candidate(memberHex, "", appState.npubForDisplay(memberHex)),
            )
        }
        val ownIdentity: (@Composable () -> Unit)? =
            if (actingMemberHex == null) null else ({ reviewIdentity(actingMemberHex) })
        val activeAccountIdHex = appState.activeAccount?.accountIdHex
        val dmPeerAccountIdHex =
            if (isDm) {
                controller.avatarAccount
                    ?: controller.members
                        .firstOrNull { !GroupProjector.isActiveAccountMember(it, activeAccountIdHex) }
                        ?.memberIdHex
            } else {
                null
            }
        val dmPeerNpub = dmPeerAccountIdHex?.let(appState::npub)
        // Chats beyond the retained chat-list window, read only while the picker is open (#2983).
        val dmAccountWideGroups =
            rememberProfileAccountWideGroups(appState, enabled = showDmAddToGroups && dmPeerAccountIdHex != null)
        val dmAccountWide = dmAccountWideGroups.current()
        val dmAddableGroupsState =
            rememberProfileGroupPickerState(
                appState,
                dmPeerAccountIdHex,
                dmAccountWide,
                WhiteNoiseAppState::profileAddableGroupsState,
            )
        LaunchedEffect(showDmAddToGroups, dmAddableGroupsState.pendingGroupIds) {
            if (showDmAddToGroups && dmAddableGroupsState.pendingGroupIds.isNotEmpty()) {
                dmAccountWideGroups.requestMembers(dmAddableGroupsState.pendingGroupIds)
            }
        }
        val detailsDestination =
            when {
                showDmAddToGroups && dmPeerAccountIdHex != null -> "add-to-groups"
                mediaLibraryCategory != null -> "media-$mediaLibraryCategory"
                showBubbleColors -> "bubble-colors"
                showNotificationSettings -> "notifications"
                showEditGroup -> "edit"
                showFolderCreate -> "create-folder"
                showAddMember && canAdministerMembers -> "add-members"
                showGroupInfo -> "group-info"
                membersExpanded && !isDm -> "members"
                subScreens.current == ChatDetailsDestination.Relays -> "relays"
                else -> "details"
            }
        val detailsOwner = controller to appState.runtimeGeneration
        val parentMorph = LocalSettingsCardMorph.current
        val detailsMorph =
            remember(detailsOwner, parentMorph) {
                dev.ipf.whitenoise.android.ui.settings
                    .SettingsCardMorph(fullScreen = true, parent = parentMorph)
            }
        DisposableEffect(detailsMorph, detailsDestination, detailsScrollState, detailsScrollBehavior) {
            val release =
                if (detailsDestination == "details") {
                    detailsMorph.observeCaptureInputs {
                        Triple(
                            detailsScrollState.value,
                            detailsScrollBehavior.state.contentOffset to detailsScrollBehavior.state.heightOffset,
                            showHeaderIdentity,
                        )
                    }
                } else {
                    null
                }
            onDispose { release?.invoke() }
        }
        val detailsForward = detailsDestination != "details"
        val (_, detailsMotion) =
            dev.ipf.whitenoise.android.ui.settings.rememberSettingsCardMorphHost(
                morph = detailsMorph,
                target = detailsDestination,
                ownerKey = detailsOwner,
                motion =
                    rememberConversationMotionEnabled() &&
                        !(
                            (addMemberAutoOpened && detailsDestination == "add-members") ||
                                (membersAutoOpened && detailsDestination == "members")
                        ),
                forward = detailsForward,
            )

        val detailsViewport =
            dev.ipf.whitenoise.android.ui.settings
                .rememberViewport(detailsMorph.page)

        /** All child routes share one measured container transform and dispose their old controls immediately. */
        @Composable
        fun detailsRoute(content: @Composable () -> Unit) {
            GroupDetailsRoute(detailsMorph, detailsViewport.first, detailsMotion, appState, content)
        }
        if (showDmAddToGroups && dmPeerAccountIdHex != null) {
            detailsRoute {
                ProfileAddToGroupsScreen(
                    appState = appState,
                    target =
                        RecipientSearch.Candidate(dmPeerAccountIdHex, conversationTitle, dmPeerNpub.orEmpty()),
                    state = dmAddableGroupsState,
                    busy = addingDmPeerToGroups,
                    onClose = { if (!addingDmPeerToGroups) showDmAddToGroups = false },
                    onRetry = {
                        dmAccountWideGroups.requestMembers(dmAddableGroupsState.pendingGroupIds, retry = true)
                    },
                    onAdd = { groups ->
                        if (!addingDmPeerToGroups) {
                            addingDmPeerToGroups = true
                            appState.launchMutation {
                                try {
                                    val added =
                                        appState.inviteProfileToGroups(
                                            targetRef = dmPeerAccountIdHex,
                                            targetGroupIds = groups.map { it.group.groupIdHex },
                                        )
                                    if (added) showDmAddToGroups = false
                                } finally {
                                    addingDmPeerToGroups = false
                                }
                            }
                        }
                    },
                )
            }
            return@PreparedGroupAvatarContent
        }
        val canShowEditAction = !isDm && canEdit
        LaunchedEffect(canShowEditAction) {
            if (!canShowEditAction) showEditGroup = false
        }
        val chatNotificationState by appState.chatMutePreferences.state.collectAsState()
        val vibrationSelections by appState.conversationVibrationPreferences.state.collectAsState()
        val notificationModes = chatNotificationState.notificationModes
        val conversationNotifyMode =
            remember(appState.activeAccountRef, controller.group.groupIdHex, notificationModes) {
                appState.conversationNotifyMode(controller.group.groupIdHex)
            }
        val conversationVibrationPattern =
            remember(appState.activeAccountRef, controller.group.groupIdHex, vibrationSelections) {
                appState.conversationVibrationPattern(controller.group.groupIdHex)
            }
        // Shared with the optional header shortcut so both run the same mute/unmute commands.
        val muteControl = rememberConversationMuteControl(appState, controller)

        suspend fun refreshMlsDetails() {
            if (!appState.developerMode) return
            mlsLoading = true
            try {
                mlsState = controller.groupMlsState()
            } finally {
                mlsLoading = false
            }
        }

        suspend fun refreshPushDebugInfo() {
            if (!appState.developerMode) return
            pushDebugLoading = true
            try {
                pushDebugInfo = controller.groupPushDebugInfo()
            } finally {
                pushDebugLoading = false
            }
        }

        /** Runs a group mutation under the shared lock, recording the action and target for the row status. */
        fun runGroupMutation(
            action: GroupMutationAction,
            mutation: suspend () -> Boolean,
            target: String? = null,
            onSuccess: () -> Unit = {},
            onAccepted: () -> Unit = {},
        ) {
            // Launched on a process-lifetime scope so the MLS commit + Nostr
            // publish complete even if the user dismisses this sheet mid-flight.
            // The refreshMembers() + appState.present(toast) inside each
            // ConversationController.* method then always run, regardless of
            // whether this composable is still on screen.
            val canRun =
                activeMutation == null &&
                    !controller.mutationInFlight &&
                    controller.isCurrentGroupMutationOwner(appState, reviewRuntime)
            if (!canRun) return
            activeMutation = ActiveGroupMutation(action, target)
            controller.clearLastMutationError()
            onAccepted()
            appState.launchMutation {
                try {
                    val succeeded = mutation()
                    abandonment.recordMutation(leave = action == GroupMutationAction.Leave, succeeded = succeeded)
                    if (succeeded) onSuccess()
                } finally {
                    // onSuccess() may have already dismissed this sheet; clearing
                    // detached Compose state is harmless in that case.
                    activeMutation = null
                }
            }
        }

        // Route the Leave action (#416) to the right confirm dialog based on the
        // user's role in the group. Shared by the overflow item and the bottom
        // destructive button so both surfaces stay in lockstep. The display name
        // is resolved here (not in the dialog) so the variants read the same title.
        fun requestGroupLeave(displayName: String) {
            controller.clearLastMutationError()
            appState.launchMutation {
                when (controller.leaveAction()) {
                    LeaveAction.SoleMemberDeletesGroup -> pendingConfirm = DetailsConfirm.LeaveSoleMember(displayName)
                    // #1131: instead of the old Cancel-only dead-end, offer transfer
                    // then leave. One candidate → a single confirm; 3+ → the picker in
                    // leave mode. The (unexpected) no-candidate case keeps the old gate.
                    LeaveAction.SoleAdminMustTransfer -> {
                        val candidates = controller.transferAdminCandidates()
                        when {
                            candidates.size == 1 ->
                                pendingConfirm = DetailsConfirm.LeaveSoleAdminTransfer(displayName, candidates.first())
                            candidates.size >= 2 -> {
                                transferThenLeaveName = displayName
                                showTransferAdmin = true
                            }
                            else -> pendingConfirm = DetailsConfirm.LeaveSoleAdmin(displayName)
                        }
                    }
                    LeaveAction.Standard -> pendingConfirm = DetailsConfirm.Leave(displayName)
                }
            }
        }

        /**
         * Opens the abandonment review for this exact conversation under the current account (#3310, #3282), and
         * only once the conversation's account is the active one, so the review names the account that will forget.
         */
        fun requestAbandonment() {
            val account = abandonmentAccount(controller.boundAccountRef, appState.activeAccountRef) ?: return
            abandonment.open(
                GroupAbandonmentTarget(
                    accountRef = account,
                    groupIdHex = controller.group.groupIdHex,
                    conversationTitle = conversationTitle,
                    isDm = isDm,
                ),
            )
        }

        fun exportGroupTranscript() {
            if (transcriptExportInFlight || transcriptSave.busy) return
            transcriptExportInFlight = true
            appState.launchMutation {
                var shareSheetLaunched = false
                try {
                    val file = controller.exportConversationTranscriptFile(context.cacheDir) ?: return@launchMutation
                    pendingTranscriptShareFile = file
                    try {
                        if (!controller.ownsRetainedForegroundPresentation) {
                            throw CancellationException("transcript owner changed")
                        }
                        transcriptShareLauncher.launch(conversationTranscriptShareIntent(context, file))
                        shareSheetLaunched = true
                    } catch (_: ActivityNotFoundException) {
                        pendingTranscriptShareFile = null
                        file.delete()
                        appState.present(
                            R.string.toast_couldnt_export_transcript,
                            AppText.Plain(noShareTargetText),
                            copyable = true,
                        )
                    }
                } catch (error: Throwable) {
                    if (error is CancellationException) {
                        if (!shareSheetLaunched) {
                            pendingTranscriptShareFile?.delete()
                            pendingTranscriptShareFile = null
                        }
                        throw error
                    }
                    pendingTranscriptShareFile?.delete()
                    pendingTranscriptShareFile = null
                    appState.presentFailure(
                        R.string.toast_couldnt_export_transcript,
                        "CONVERSATION_TRANSCRIPT_SHARE",
                        error,
                    )
                } finally {
                    transcriptExportInFlight = false
                }
            }
        }

        LaunchedEffect(
            appState.developerMode,
            controller.group.groupIdHex,
            controller.group.admins,
            controller.members.map { it.memberIdHex },
        ) {
            refreshMlsDetails()
            refreshPushDebugInfo()
        }

        // Observe the native result from the current composition, including after rotation.
        // Optimistic pending rows do not establish that the invitation succeeded.
        val inviteSelectionApplied =
            rosterReady &&
                addSelection.isNotEmpty() &&
                addSelection.all { selected ->
                    controller.members.any { it.memberIdHex.equals(selected.accountIdHex, ignoreCase = true) }
                } &&
                addAdminSelection.all { admin ->
                    controller.group.admins.any { it.equals(admin, ignoreCase = true) }
                }
        LaunchedEffect(showAddMember, inviteSelectionApplied, controller.mutationInFlight) {
            if (showAddMember && inviteSelectionApplied && !controller.mutationInFlight) {
                addReviewOpen.value = false
                addSelection.clear()
                addAdminSelection.clear()
                if (addMemberAutoOpened) onBack() else showAddMember = false
            }
        }

        val sharedMediaTiles = rememberSharedMediaTiles(controller, appState)
        val sharedAttachmentHistory = rememberSharedAttachmentCategories(controller, appState)
        val ttsAutoReadPrefs by appState.ttsAutoReadPreferences.state.collectAsState()
        val autoReadOverride =
            remember(ttsAutoReadPrefs, appState.activeAccountRef, controller.group.groupIdHex) {
                appState.activeAccountRef?.let { accountRef ->
                    appState.ttsAutoReadPreferences.overrideFor(accountRef, controller.group.groupIdHex)
                }
            }
        val autoReadSettingLabel =
            stringResource(
                ttsAutoReadSettingLabelRes(
                    override = autoReadOverride,
                    globalDefaultEnabled = ttsAutoReadPrefs.globalDefaultEnabled,
                ),
            )
        val autoReadPopupOwner = remember(controller, appState.activeAccountRef, appState.runtimeGeneration) { Any() }
        val autoReadPopupSourceState =
            remember(autoReadPopupOwner) {
                mutableStateOf<dev.ipf.whitenoise.android.ui.common.PopupSourceActivation?>(null)
            }
        val showAutoReadPickerState = remember(autoReadPopupOwner) { mutableStateOf(false) }
        val showTranslationPickerState = remember(controller) { mutableStateOf(false) }
        val showDisappearingPickerState = remember(controller.group.groupIdHex) { mutableStateOf(false) }
        val showFolderPickerState = remember(controller.group.groupIdHex) { mutableStateOf(false) }

        mediaLibraryCategory?.let { category ->
            BackHandler { mediaLibraryCategory = null }
            detailsRoute {
                MediaLibraryRoute(
                    tiles = sharedMediaTiles,
                    history = sharedAttachmentHistory,
                    controller = controller,
                    appState = appState,
                    category = category,
                    onBack = { mediaLibraryCategory = null },
                    onJumpToMessage = onJumpToMessage,
                )
            }
            return@PreparedGroupAvatarContent
        }

        val sheetInputs =
            GroupDetailsSheetInputs(
                appState = appState,
                controller = controller,
                subScreens = subScreens,
                muteControl = muteControl,
                conversationTitle = conversationTitle,
                isDm = isDm,
                conversationVibrationPattern = conversationVibrationPattern,
                showBubbleColors = showBubbleColors,
                showNotificationSettings = showNotificationSettings,
                showGroupInfo = showGroupInfo,
                showVibrationPatternDialogState = showVibrationPatternDialogState,
                showEditGroupState = showEditGroupState,
                showFolderCreateState = showFolderCreateState,
                activeMutationState = activeMutationState,
                onBack = onBack,
                onLeft = onLeft,
                detailsMorph = detailsMorph,
                detailsViewport = detailsViewport.first,
                detailsMotion = detailsMotion,
                addMember =
                    GroupDetailsAddMemberInputs(
                        canAdministerMembers = canAdministerMembers,
                        rosterReady = rosterReady,
                        activeAccountIdHex = activeAccountIdHex,
                        showAddMemberState = showAddMemberState,
                        addMemberAutoOpenedState = addMemberAutoOpenedState,
                        addReviewOpen = addReviewOpen,
                        addSelection = addSelection,
                        addAdminSelection = addAdminSelection,
                    ),
                review =
                    GroupDetailsReviewInputs(
                        showTransferAdminState = showTransferAdminState,
                        transferThenLeaveNameState = transferThenLeaveNameState,
                        pendingReview = pendingReview,
                        reviewRuntime = reviewRuntime,
                        actingMemberHex = actingMemberHex,
                        reviewIdentity = reviewIdentity,
                        mutationsBlocked = mutationsBlocked,
                        mutationOwnerCurrent = mutationOwnerCurrent,
                        abandonment = abandonment,
                    ),
            )
        val sheetActions =
            rememberLatestGroupDetailsActions(
                controller,
                object : GroupDetailsActions {
                    override fun runMutation(
                        action: GroupMutationAction,
                        mutation: suspend () -> Boolean,
                        target: String?,
                        onSuccess: () -> Unit,
                        onAccepted: () -> Unit,
                    ) = runGroupMutation(action, mutation, target, onSuccess, onAccepted)

                    override fun reviewAbandonment() = requestAbandonment()

                    override fun requestLeave(displayName: String) = requestGroupLeave(displayName)

                    override fun exportTranscript() = exportGroupTranscript()
                },
            )
        if (GroupDetailsSheets(sheetInputs, sheetActions)) return@PreparedGroupAvatarContent
        val folderAccountRef = appState.activeAccountRef
        // #3310: the escape path after a Leave that did not finish, under the error banner wherever it shows.
        val leaveBlockedNotice: @Composable (Modifier) -> Unit = { modifier ->
            if (controller.showsBlockedLeave) {
                Box(modifier) {
                    BlockedLeaveCancelNotice(
                        enabled = controller.canCancelBlockedLeave && !mutationsBlocked,
                        refreshingMembership = controller.blockedLeaveNeedsReadback,
                        onCancel = {
                            runGroupMutation(GroupMutationAction.CancelLeave, controller::cancelBlockedLeave)
                        },
                    )
                }
            } else if (abandonment.leaveBlocked && controller.group.offersLocalAbandonment()) {
                Box(modifier) {
                    GroupLeaveBlockedNotice(isDm = isDm, enabled = !mutationsBlocked, onAbandon = ::requestAbandonment)
                }
            }
        }
        val groupFeedback: @Composable () -> Unit = {
            controller.lastMutationError?.let { error ->
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    GroupMutationErrorBanner(error = error, onDismiss = { controller.clearLastMutationError() })
                }
            }
            leaveBlockedNotice(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
        val rosterLoadStatus: @Composable () -> Unit = {
            GroupRosterLoadStatus(
                state = controller.memberRosterState,
                onRetry = {
                    scope.launch { controller.retryMembers() }
                },
            )
        }
        val memberInputs =
            GroupDetailsMembersInputs(
                sheets = sheetInputs,
                listState = membersListState,
                expandedState = membersExpandedState,
                autoOpenedState = membersAutoOpenedState,
                searchOpenState = memberSearchOpenState,
                queryState = memberQueryState,
                searchRetryState = memberSearchRetryState,
                resolution = memberResolution,
                accountDevicesReadiness = accountDevicesReadiness,
                clipboard = clipboard,
                groupFeedback = groupFeedback,
                rosterLoadStatus = rosterLoadStatus,
            )
        val memberSections = groupDetailsMemberSections(memberInputs)
        if (membersExpanded && !isDm) {
            GroupDetailsMembersPage(memberInputs, memberSections)
            return@PreparedGroupAvatarContent
        }
        if (subScreens.current == ChatDetailsDestination.Relays) {
            GroupDetailsRelaysPage(sheetInputs, groupFeedback)
            return@PreparedGroupAvatarContent
        }

        val groupAvatar = rememberConversationGroupAvatar(appState, controller)
        val overviewInputs =
            GroupDetailsOverviewInputs(
                sheets = sheetInputs,
                members = memberSections,
                detailsScrollState = detailsScrollState,
                detailsScrollBehavior = detailsScrollBehavior,
                nameBottomState = nameBottomState,
                headerBottomState = headerBottomState,
                showHeaderIdentityState = showHeaderIdentityState,
                viewportModifier = detailsViewport.second,
                groupAvatar = groupAvatar,
                canEdit = canEdit,
                canShowEditAction = canShowEditAction,
                readOnlyInvite = readOnlyInvite,
                groupTerminal = groupTerminal,
                dmPeerAccountIdHex = dmPeerAccountIdHex,
                dmPeerNpub = dmPeerNpub,
                showDmAddToGroupsState = showDmAddToGroupsState,
                addingDmPeerToGroupsState = addingDmPeerToGroupsState,
                mediaLibraryCategoryState = mediaLibraryCategoryState,
                openAddMembers = openAddMembers,
                sharedMediaTiles = sharedMediaTiles,
                sharedAttachmentHistory = sharedAttachmentHistory,
                groupTitleCopy = groupTitleCopy,
                folderAccountRef = folderAccountRef,
                conversationNotifyMode = conversationNotifyMode,
                ownIdentity = ownIdentity,
                clipboard = clipboard,
                leaveBlockedNotice = leaveBlockedNotice,
                disbandConfirmOpenState = disbandConfirmOpenState,
                accountDevicesConfirmOpenState = accountDevicesConfirmOpenState,
                accountDevicesReadiness = accountDevicesReadiness,
                onOpenSearch = onOpenSearch,
                onOpenActivity = onOpenActivity,
                activityTitle = activityTitle,
                onStartGroupWithPeer = onStartGroupWithPeer,
                onStartGroupWithPeerMeasured = onStartGroupWithPeerMeasured,
                pickers =
                    GroupDetailsPickerInputs(
                        ttsAutoReadPrefs = ttsAutoReadPrefs,
                        autoReadOverride = autoReadOverride,
                        autoReadSettingLabel = autoReadSettingLabel,
                        autoReadPopupOwner = autoReadPopupOwner,
                        autoReadPopupSourceState = autoReadPopupSourceState,
                        showAutoReadPickerState = showAutoReadPickerState,
                        showTranslationPickerState = showTranslationPickerState,
                        showDisappearingPickerState = showDisappearingPickerState,
                        showFolderPickerState = showFolderPickerState,
                    ),
                developer =
                    GroupDetailsDeveloperInputs(
                        transcriptSave = transcriptSave,
                        transcriptExportInFlightState = transcriptExportInFlightState,
                        pendingTranscriptShareFileState = pendingTranscriptShareFileState,
                        mlsStateState = mlsStateState,
                        mlsLoadingState = mlsLoadingState,
                        pushDebugInfoState = pushDebugInfoState,
                        pushDebugLoadingState = pushDebugLoadingState,
                    ),
            )
        detailsRoute { GroupDetailsOverview(overviewInputs, sheetActions) }
    }
}

internal sealed class DetailsConfirm {
    data class RemoveMember(
        val member: AppGroupMemberRecordFfi,
    ) : DetailsConfirm()

    data class TransferAdmin(
        val member: AppGroupMemberRecordFfi,
    ) : DetailsConfirm()

    data class StepDownAdmin(
        val member: AppGroupMemberRecordFfi,
    ) : DetailsConfirm()

    data object StepDownSoleAdmin : DetailsConfirm()

    /**
     * Standard leave: the active account is an ordinary member (or an admin
     * with at least one other admin left behind). Confirm → leave.
     */
    data class Leave(
        val groupName: String,
    ) : DetailsConfirm()

    /**
     * Sole-admin gate: the active account is the only admin of a group that
     * still has other members. Leaving would strand the group with no admin,
     * so this is an informational dialog (Cancel only, no Leave button) that
     * asks the user to promote another member to admin first.
     */
    data class LeaveSoleAdmin(
        val groupName: String,
    ) : DetailsConfirm()

    /**
     * Sole-admin Leave with exactly one transfer candidate (#1131): a single
     * confirm makes [newAdmin] admin and leaves the group in one step.
     */
    data class LeaveSoleAdminTransfer(
        val groupName: String,
        val newAdmin: AppGroupMemberRecordFfi,
    ) : DetailsConfirm()

    /**
     * Sole-member leave: the active account is the only member left, so
     * leaving dissolves the group entirely. Confirm → local cleanup; no MLS
     * commit is attempted because there is no other member to coordinate with.
     */
    data class LeaveSoleMember(
        val groupName: String,
    ) : DetailsConfirm()
}

/** Each opening, including equal singleton actions, gets a fresh one-use presentation identity. */
internal class DetailsReviewSlot {
    private var value by mutableStateOf<DetailsConfirm?>(null)
    var ticket: Any by mutableStateOf(Any())
        private set

    operator fun getValue(
        thisRef: Any?,
        property: kotlin.reflect.KProperty<*>,
    ): DetailsConfirm? = value

    operator fun setValue(
        thisRef: Any?,
        property: kotlin.reflect.KProperty<*>,
        next: DetailsConfirm?,
    ) {
        ticket = Any()
        value = next
    }
}
