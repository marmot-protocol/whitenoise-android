@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.avatarColorSeed
import dev.ipf.whitenoise.android.state.folderMemberIds
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.state.otherGroupMutationInFlight
import dev.ipf.whitenoise.android.state.pendingSiblingRepairOffer
import dev.ipf.whitenoise.android.state.presentedDescription
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AdaptiveContent
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.ErrorCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSurfaceContainerLowBackdrop
import dev.ipf.whitenoise.android.ui.conversation.agent.agentActivityDetailsRow
import dev.ipf.whitenoise.android.ui.medialibrary.rememberSharedContentHub
import dev.ipf.whitenoise.android.ui.medialibrary.sharedContentHubRow
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.settingsCardMorph
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Layer 1 chat details overview aligned with Regular Settings: hero identity, quick actions, and
 * cards for content, settings and destructive actions, with confirmed encryption status below them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@NonRestartableComposable
internal fun GroupDetailsOverview(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val isDm = inputs.sheets.isDm
    val encryption = rememberChatEncryptionStatus(inputs.sheets.appState, inputs.sheets.controller)
    val encryptionStatus = encryption.status
    var headerBottom by inputs.headerBottomState
    val showHeaderIdentity by inputs.showHeaderIdentityState
    WhiteNoiseScaffold(
        scrollBehavior = inputs.detailsScrollBehavior,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        topBar = {
            GroupDetailsTopBar(
                inputs = inputs,
                showHeaderIdentity = showHeaderIdentity,
                onHeaderBottom = { headerBottom = it },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            AdaptiveContent {
                Column(
                    Modifier
                        .fillMaxSize()
                        .then(inputs.viewportModifier)
                        .fadingVerticalScroll(
                            inputs.detailsScrollState,
                            backdrop = rememberSurfaceContainerLowBackdrop(),
                        ).testTag("chat_info.list")
                        .padding(bottom = 24.dp),
                ) {
                    GroupDetailsHeroSection(inputs)
                    if (encryptionStatus != ChatEncryptionStatus.QUANTUM_SAFE) {
                        ChatEncryptionStatusSection(encryptionStatus)
                    }
                    GroupDetailsNoticesSection(inputs, actions)
                    if (isDm) {
                        DmContentAndGroupsHub(inputs)
                    } else {
                        GroupPeopleAndContentGroup(inputs)
                    }
                    GroupDetailsOverviewLifecycle(inputs, actions)
                    ChatEncryptionFooterSlot(
                        encryptionStatus,
                        inputs.sheets.controller,
                        loading = encryption.loading,
                        scrollState = inputs.detailsScrollState,
                    )
                }
            }
        }
    }
    GroupDetailsDisappearingDialog(inputs, actions)
}

/** Announces new repair offers even when their action is scrolled out of view. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GroupDetailsTopBar(
    inputs: GroupDetailsOverviewInputs,
    showHeaderIdentity: Boolean,
    onHeaderBottom: (Float) -> Unit,
) {
    val controller = inputs.sheets.controller
    val isDm = inputs.sheets.isDm
    val conversationTitle = rememberGroupDetailsConversationTitle(inputs)
    val groupAvatar = inputs.groupAvatar
    val encryptedGroupAvatar = groupAvatar.image
    val pendingRepair =
        !controller.groupRecoveryReadFailed && controller.groupRecoveryStatus.pendingSiblingRepairOffer != null
    val repairAnnouncement = stringResource(R.string.chat_repair_review).takeIf { pendingRepair }
    WhiteNoiseTopBar(
        title = conversationTitle,
        onBack = inputs.sheets.onBack,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier =
            Modifier
                .onGloballyPositioned { onHeaderBottom(it.positionInWindow().y + it.size.height) }
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    if (repairAnnouncement != null) stateDescription = repairAnnouncement
                },
        titleContent = {
            if (showHeaderIdentity) {
                Row(
                    modifier = Modifier.testTag("chat_info.header_identity"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(32.dp).testTag("chat_info.header_avatar")) {
                        Avatar(
                            title = conversationTitle,
                            seed = controller.avatarColorSeed,
                            size = 32.dp,
                            pictureUrl = groupAvatar.pictureUrl.takeIf { encryptedGroupAvatar == null },
                            picture = encryptedGroupAvatar,
                            groupAnimation = groupAvatar.groupAnimation,
                            pictureDomain = groupAvatar.pictureDomain,
                            publicUrl = groupAvatar.legacyPublicUrl,
                            profileOwner = groupAvatar.profileOwner,
                            followedAccount = controller.avatarAccount?.takeIf { isDm },
                        )
                    }
                    EmojiLabel(
                        conversationTitle,
                        modifier = Modifier.weight(1f).testTag("chat_info.header_name"),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
            }
        },
    )
}

@Composable
private fun groupHeroSubtitle(inputs: GroupDetailsOverviewInputs): String =
    when {
        inputs.sheets.isDm -> ""
        inputs.sheets.controller.presentedMemberCount > 0 ->
            groupDetailsSubtitle(inputs.sheets.controller.presentedMemberCount)
        else -> ""
    }

/** The line under the name: a direct chat's short npub, or the group's description. */
private fun groupHeroDescription(inputs: GroupDetailsOverviewInputs): String =
    if (inputs.sheets.isDm) {
        inputs.dmPeerNpub?.let { IdentityFormatter.short(it, prefix = 12, suffix = 8) }.orEmpty()
    } else {
        inputs.sheets.controller.presentedDescription
    }

/** Shows identity and actions for the current conversation, including capability only for an active group. */
@Composable
private fun GroupDetailsHeroSection(inputs: GroupDetailsOverviewInputs) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val isDm = inputs.sheets.isDm
    val activeMutation by inputs.sheets.activeMutationState
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    var showEditGroup by inputs.sheets.showEditGroupState
    var nameBottom by inputs.nameBottomState
    var showDisappearingPicker by inputs.pickers.showDisappearingPickerState
    val groupAvatar = inputs.groupAvatar
    val conversationTitle = rememberGroupDetailsConversationTitle(inputs)
    Box(Modifier.settingsCardMorph()) {
        GroupDetailsHeader(
            appState = appState,
            title = conversationTitle,
            subtitle = groupHeroSubtitle(inputs),
            description = groupHeroDescription(inputs),
            seed = controller.avatarColorSeed,
            pictureUrl = groupAvatar.pictureUrl,
            picture = groupAvatar.image,
            loadHeldPicture = groupAvatar.loadHeldPicture,
            groupAnimation = groupAvatar.groupAnimation,
            archived = controller.presentedArchived,
            readLocalBytes = groupAvatar.readOriginalBytes,
            followedAccount = controller.avatarAccount?.takeIf { isDm },
            pictureDomain = groupAvatar.pictureDomain,
            legacyPublicUrl = groupAvatar.legacyPublicUrl,
            profileOwner = groupAvatar.profileOwner,
            onEdit = if (inputs.canShowEditAction) ({ showEditGroup = true }) else null,
            editEnabled = activeMutation == null && !controller.mutationInFlight,
            onAddDescription =
                if (!isDm && inputs.canEdit && controller.presentedDescription.isBlank()) {
                    { showEditGroup = true }
                } else {
                    null
                },
            descriptionCopyValue = inputs.dmPeerNpub.takeIf { isDm },
            onNameBottom = { nameBottom = it },
            accountDevicesActivation = inputs.accountDevicesActivation,
        )
    }
    ChatInfoQuickActions(
        onOpenProfile =
            inputs.dmPeerNpub?.takeIf { isDm }?.let { npub ->
                { origin -> controller.openingProfile { appState.presentProfile(npub, origin = origin) } }
            },
        onAddMembers = inputs.openAddMembers.takeIf { !isDm && inputs.canEdit },
        addMembersEnabled =
            inputs.sheets.addMember.canAdministerMembers &&
                inputs.sheets.review.mutationOwnerCurrent &&
                activeMutation == null &&
                !controller.otherGroupMutationInFlight,
        muteControl = inputs.sheets.muteControl,
        // The shortcut cannot say that a new timer is still being saved, so it keeps the one that applies.
        disappearingState = disappearingMessagesLabel(controller.group.disappearingMessageSecs),
        disappearingEnabled = disappearingTimerEditable(inputs.canEdit, mutationsBlocked),
        onOpenDisappearing = { showDisappearingPicker = true },
        onOpenSearch = inputs.onOpenSearch,
    )
}

/** Account-device activation shown in the hero header, omitted for direct chats and terminal groups. */
private val GroupDetailsOverviewInputs.accountDevicesActivation
    get() =
        sheets.controller.accountDevices.lastAnswer
            ?.readiness
            ?.activation
            .takeUnless { sheets.isDm || groupTerminal }

@Composable
private fun GroupDetailsNoticesSection(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val controller = inputs.sheets.controller
    controller.lastMutationError?.let { error ->
        Box(Modifier.padding(horizontal = Dimens.spaceLg)) {
            GroupMutationErrorBanner(error = error, onDismiss = { controller.clearLastMutationError() })
        }
    }
    if (!inputs.sheets.isDm) {
        GroupPendingCommitNoticeHost(controller, Modifier.padding(horizontal = Dimens.spaceLg).padding(top = 8.dp))
    }
    inputs.leaveBlockedNotice(Modifier.padding(horizontal = Dimens.spaceLg).padding(top = 8.dp))
    inputs.members.rosterLoadError()
    GroupExpiredInvitesNotice(inputs.members.expiredInvites().count, onOpen = inputs.members.openMembers)
    if (!inputs.sheets.isDm && controller.isSelfMember) {
        GroupDisbandOverviewStatus(controller, inputs.sheets.appState, actions)
    }
}

@Composable
private fun GroupPeopleAndContentGroup(inputs: GroupDetailsOverviewInputs) {
    val controller = inputs.sheets.controller
    val hub = rememberSharedContentHub(controller, inputs.sharedMediaTiles, inputs.sharedAttachmentHistory)
    val invites = inputs.members.invites
    val pendingCount =
        remember(
            controller.members,
            controller.pendingInviteMemberRefs,
            invites,
            invites.deliveries?.deliveries,
            invites.deliveries?.rosterAtRead,
            invites.plans?.presentation?.activeInviteeIds,
        ) {
            groupPendingInviteCount(controller, invites)
        }
    var mediaLibraryCategory by inputs.mediaLibraryCategoryState
    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField).testTag("chat_info.members"),
    ) {
        groupMembersHubRow(
            rosterState = controller.memberRosterState,
            memberCount = controller.presentedMemberCount,
            pendingCount = pendingCount,
            onOpen = inputs.members.openMembers,
        )
        sharedContentHubRow(hub) { mediaLibraryCategory = it }
        inputs.onOpenActivity?.let { onOpenActivity ->
            agentActivityDetailsRow(inputs.activityTitle, onOpenActivity)
        }
    }
}

@Composable
private fun DmContentAndGroupsHub(inputs: GroupDetailsOverviewInputs) {
    val hasPeerActions = inputs.dmPeerAccountIdHex != null && inputs.dmPeerNpub != null
    val hub =
        rememberSharedContentHub(
            owner = inputs.sheets.controller,
            tiles = inputs.sharedMediaTiles,
            history = inputs.sharedAttachmentHistory,
        )
    val hasActivity = inputs.onOpenActivity != null
    if (hub == null && !hasPeerActions && !hasActivity) return
    var mediaLibraryCategory by inputs.mediaLibraryCategoryState
    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField).testTag("chat_info.dm_content"),
    ) {
        sharedContentHubRow(hub) { mediaLibraryCategory = it }
        if (hasPeerActions) {
            linkRow(
                "dm_groups",
                R.string.profile_groups_section,
                { inputs.sheets.subScreens.open(ChatDetailsDestination.DmGroups) },
                iconRes = R.drawable.ic_group,
                modifier = Modifier.testTag("chat_info.groups"),
                routeKey = "dm-groups",
            )
        }
        inputs.onOpenActivity?.let { onOpenActivity ->
            agentActivityDetailsRow(inputs.activityTitle, onOpenActivity)
        }
    }
}

/** Memoizes the folders that currently include [chatIdLower], pairing each with its manual-member flag. */
@Composable
internal fun rememberChatDetailsFolders(
    inputs: GroupDetailsOverviewInputs,
    chatIdLower: String,
): List<Pair<ChatFolder, Boolean>> {
    val appState = inputs.sheets.appState
    val folderStoreState by appState.chatFolderPreferences.state.collectAsState()
    val folderAccountRef = inputs.folderAccountRef
    val groupTitleCopy = inputs.groupTitleCopy
    val smartFolderFacts = appState.smartFolderAccountFacts(folderAccountRef)
    return remember(
        folderStoreState,
        appState.chatListItems,
        appState.archivedChatListItems,
        appState.profileRevisionForCompose,
        folderAccountRef,
        chatIdLower,
        groupTitleCopy,
        appState.chatFolderMembership?.folders,
        smartFolderFacts,
    ) {
        val accountRef = folderAccountRef ?: return@remember emptyList()
        val thisChatRow =
            (appState.chatListItems + appState.archivedChatListItems).filter {
                it.id.equals(chatIdLower, ignoreCase = true)
            }
        appState.chatFolderPreferences.foldersFor(accountRef).mapNotNull { folder ->
            val manual = chatIdLower in appState.chatFolderPreferences.membershipFor(accountRef, folder.id)
            val effective =
                chatIdLower in
                    appState.folderMemberIds(accountRef, folder.id) {
                        chatFolderChatIds(
                            items = thisChatRow,
                            manualChatIds = appState.chatFolderPreferences.membershipFor(accountRef, folder.id),
                            rule = appState.chatFolderPreferences.folderRule(accountRef, folder.id),
                            excludedChatIds = appState.chatFolderPreferences.excludedChats(accountRef, folder.id),
                            activeAccountIdHex = appState.activeAccount?.accountIdHex,
                            isMuted = { groupIdHex ->
                                thisChatRow.any { it.group.groupIdHex == groupIdHex && it.engineMuted() }
                            },
                            displayTitle = { chatListItemDisplayTitle(it, appState, groupTitleCopy) },
                            accountFacts = smartFolderFacts,
                        )
                    }
            if (effective) folder to manual else null
        }
    }
}

/** Dismissible banner for the latest group mutation failure. */
@Composable
internal fun GroupMutationErrorBanner(
    error: ErrorPresentation,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    ErrorCallout(
        message = stringResource(R.string.latest_group_error, error.message.resolve(context)),
        report = error.report,
        onDismiss = onDismiss,
    )
}

/** The group header's member count, which includes the viewer, so a group the viewer is alone in reads singular. */
@Composable
internal fun groupDetailsSubtitle(memberCount: Int): String =
    pluralStringResource(
        R.plurals.group_details_subtitle,
        memberCount,
        memberCount,
    )
