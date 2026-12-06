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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.collapseLongMessagesInGroup
import dev.ipf.whitenoise.android.state.folderMemberIds
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.ErrorCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.medialibrary.SharedContentCategories
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.rememberMeasuredContourClick
import dev.ipf.whitenoise.android.ui.settings.settingsCardMorph
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.flow.filter
import java.util.Locale

/** The chat overview page: header, quick actions, members, shared media and the settings groups. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "ComposableNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsOverview(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val muteControl = inputs.sheets.muteControl
    val conversationTitle = inputs.sheets.conversationTitle
    val isDm = inputs.sheets.isDm
    val onBack = inputs.sheets.onBack
    var showEditGroup by inputs.sheets.showEditGroupState
    val activeMutation by inputs.sheets.activeMutationState
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    val rosterReady = inputs.sheets.addMember.rosterReady
    val canAdministerMembers = inputs.sheets.addMember.canAdministerMembers
    val detailsScrollState = inputs.detailsScrollState
    val detailsScrollBehavior = inputs.detailsScrollBehavior
    var nameBottom by inputs.nameBottomState
    var headerBottom by inputs.headerBottomState
    val showHeaderIdentity by inputs.showHeaderIdentityState
    val viewportModifier = inputs.viewportModifier
    val groupAvatar = inputs.groupAvatar
    val encryptedGroupAvatar = groupAvatar.image
    val canEdit = inputs.canEdit
    val canShowEditAction = inputs.canShowEditAction
    val dmPeerAccountIdHex = inputs.dmPeerAccountIdHex
    val dmPeerNpub = inputs.dmPeerNpub
    var showDmAddToGroups by inputs.showDmAddToGroupsState
    val addingDmPeerToGroups by inputs.addingDmPeerToGroupsState
    var mediaLibraryCategory by inputs.mediaLibraryCategoryState
    val openAddMembers = inputs.openAddMembers
    val sharedMediaTiles = inputs.sharedMediaTiles
    val sharedAttachmentHistory = inputs.sharedAttachmentHistory
    val groupTitleCopy = inputs.groupTitleCopy
    val folderAccountRef = inputs.folderAccountRef
    val leaveBlockedNotice = inputs.leaveBlockedNotice
    val memberContent = inputs.members.content
    val onOpenSearch = inputs.onOpenSearch
    val onStartGroupWithPeer = inputs.onStartGroupWithPeer
    val onStartGroupWithPeerMeasured = inputs.onStartGroupWithPeerMeasured
    var showDisappearingPicker by inputs.pickers.showDisappearingPickerState
    WhiteNoiseScaffold(
        scrollBehavior = detailsScrollBehavior,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        topBar = {
            WhiteNoiseTopBar(
                title = conversationTitle,
                onBack = onBack,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier =
                    Modifier.onGloballyPositioned {
                        headerBottom = it.positionInWindow().y + it.size.height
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
                                    seed = controller.avatarAccount ?: controller.group.groupIdHex,
                                    size = 32.dp,
                                    pictureUrl = groupAvatar.pictureUrl.takeIf { encryptedGroupAvatar == null },
                                    picture = encryptedGroupAvatar,
                                    groupAnimation = groupAvatar.groupAnimation,
                                    pictureDomain = groupAvatar.pictureDomain,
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
        },
    ) { padding ->
        // The engine rejects all ordinary outbound group work while a disband
        // converges and forever after it lands; don't advertise actions that
        // can only fail. Local-only actions (archive, local delete) keep the
        // plain in-flight gate.
        val collapseLongMessages = appState.collapseLongMessagesInGroup(controller.group.groupIdHex)
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .then(viewportModifier)
                .fadingVerticalScroll(detailsScrollState)
                .testTag("chat_info.list")
                .padding(bottom = 24.dp),
        ) {
            // The chat header unfolds into this card, like the other details cards.
            Box(Modifier.settingsCardMorph()) {
                GroupDetailsHeader(
                    title = conversationTitle,
                    subtitle =
                        if (isDm) {
                            ""
                        } else if (!rosterReady) {
                            stringResource(R.string.members)
                        } else {
                            groupDetailsSubtitle(controller.presentedMemberCount)
                        },
                    description =
                        if (isDm) {
                            dmPeerNpub
                                ?.let { IdentityFormatter.short(it, prefix = 12, suffix = 8) }
                                .orEmpty()
                        } else {
                            controller.group.description
                        },
                    // Show the DM peer's avatar + initials seed here — the same
                    // peer metadata the top bar and chat-list row resolve (#837).
                    // A group keeps its own avatar (controller.avatarUrl falls back
                    // to the group avatar; avatarAccount is null for groups).
                    seed = controller.avatarAccount ?: controller.group.groupIdHex,
                    pictureUrl = groupAvatar.pictureUrl,
                    picture = encryptedGroupAvatar,
                    groupAnimation = groupAvatar.groupAnimation,
                    archived = controller.presentedArchived,
                    readLocalBytes = groupAvatar.readOriginalBytes,
                    followedAccount = controller.avatarAccount?.takeIf { isDm },
                    // A group's URL picture decodes single-use, a direct chat's peer picture
                    // in the public profiles.
                    pictureDomain = groupAvatar.pictureDomain,
                    onEdit =
                        if (canShowEditAction) {
                            { showEditGroup = true }
                        } else {
                            null
                        },
                    editEnabled = activeMutation == null && !controller.mutationInFlight,
                    onAddDescription =
                        if (!isDm && canEdit && controller.group.description.isBlank()) {
                            { showEditGroup = true }
                        } else {
                            null
                        },
                    descriptionCopyValue = dmPeerNpub.takeIf { isDm },
                    onNameBottom = { nameBottom = it },
                )
            }

            ChatInfoQuickActions(
                onOpenProfile =
                    dmPeerNpub?.takeIf { isDm }?.let { npub ->
                        { origin -> appState.presentProfile(npub, origin = origin) }
                    },
                onAddMembers = openAddMembers.takeIf { !isDm && canEdit },
                addMembersEnabled = canAdministerMembers && !mutationsBlocked,
                muteControl = muteControl,
                disappearingState =
                    disappearingMessagesLabel(controller.group.disappearingMessageSecs),
                disappearingEnabled = disappearingTimerEditable(canEdit, mutationsBlocked),
                onOpenDisappearing = { showDisappearingPicker = true },
                onOpenSearch = onOpenSearch,
            )
            if (isDm && dmPeerAccountIdHex != null && dmPeerNpub != null) {
                SettingsSection(stringResource(R.string.profile_actions))
                SettingsGroup(modifier = Modifier.testTag("chat_info.group_actions")) {
                    row("start_group") { rowContext ->
                        val launch =
                            rememberMeasuredControlClick { origin ->
                                val candidate =
                                    RecipientSearch.Candidate(
                                        dmPeerAccountIdHex,
                                        conversationTitle,
                                        dmPeerNpub,
                                    )
                                onStartGroupWithPeerMeasured?.invoke(candidate, origin)
                                    ?: onStartGroupWithPeer(candidate)
                            }
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.person_start_group),
                            onClick = launch.second,
                            leading = { SettingsLeadingIcon(R.drawable.ic_group_add) },
                            modifier = launch.first.testTag("chat_info.start_group"),
                        )
                    }
                    row("groups_in_common") { rowContext ->
                        val profileLaunch =
                            rememberMeasuredContourClick { origin, contour ->
                                appState.presentProfileWithContour(
                                    dmPeerNpub,
                                    groupsInCommon = true,
                                    origin = origin,
                                    contour = contour,
                                )
                            }
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.person_groups_in_common),
                            onClick = profileLaunch.second,
                            leading = { SettingsLeadingIcon(R.drawable.ic_group) },
                            modifier = profileLaunch.first.testTag("chat_info.groups_in_common"),
                        )
                    }
                    row("add_to_group") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.person_add_to_group),
                            opensRoute = true,
                            routeKey = "add-to-groups",
                            onClick = { showDmAddToGroups = true },
                            enabled = !addingDmPeerToGroups,
                            leading = { SettingsLeadingIcon(R.drawable.ic_group_add) },
                            modifier = Modifier.testTag("chat_info.add_to_group"),
                        )
                    }
                }
            }
            controller.lastMutationError?.let { error ->
                Box(Modifier.padding(horizontal = Dimens.spaceLg)) {
                    GroupMutationErrorBanner(error = error, onDismiss = { controller.clearLastMutationError() })
                }
            }
            leaveBlockedNotice(Modifier.padding(horizontal = Dimens.spaceLg).padding(top = 8.dp))
            ChatHistoryBackupHint(appState, controller)

            memberContent()

            if (!isDm && canEdit) {
                SettingsGroup(
                    modifier =
                        Modifier
                            .padding(
                                top = WhiteNoiseSpacing.Section,
                            ).testTag("chat_info.management"),
                ) {
                    row("edit_group") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.edit_group_info_title),
                            routeKey = "edit",
                            onClick = { showEditGroup = true },
                            enabled = activeMutation == null && !controller.mutationInFlight,
                            leading = { SettingsLeadingIcon(R.drawable.ic_edit) },
                        )
                    }
                    row("add_member") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.add_member),
                            routeKey = "add-members",
                            onClick = openAddMembers,
                            modifier = Modifier.testTag("chat_info.add_people"),
                            enabled = canAdministerMembers && !mutationsBlocked,
                            leading = { SettingsLeadingIcon(R.drawable.ic_group_add) },
                        )
                    }
                }
            }

            SharedContentCategories(
                tiles = sharedMediaTiles,
                history = sharedAttachmentHistory,
                onOpen = { mediaLibraryCategory = it },
                modifier = Modifier.testTag("chat_info.shared_media"),
            )

            // Custom folders containing this chat — manual membership or a
            // live rule match — so the value tracks membership changes made
            // anywhere (chat list, Settings, or a rule flipping).
            val folderStoreState by appState.chatFolderPreferences.state.collectAsState()
            val chatIdLower = controller.group.groupIdHex.lowercase(Locale.ROOT)
            val folderNames =
                remember(
                    folderStoreState,
                    appState.chatListItems,
                    appState.archivedChatListItems,
                    appState.profileRevisionForCompose,
                    folderAccountRef,
                    chatIdLower,
                    groupTitleCopy,
                    appState.chatFolderMembership?.folders,
                ) {
                    val accountRef = folderAccountRef ?: return@remember emptyList()
                    val thisChatRow =
                        (appState.chatListItems + appState.archivedChatListItems).filter {
                            it.id.equals(
                                chatIdLower,
                                ignoreCase = true,
                            )
                        }
                    appState.chatFolderPreferences
                        .foldersFor(accountRef)
                        .mapNotNull { folder ->
                            val manual =
                                chatIdLower in
                                    appState.chatFolderPreferences.membershipFor(accountRef, folder.id)
                            val effective =
                                chatIdLower in
                                    appState.folderMemberIds(accountRef, folder.id) {
                                        chatFolderChatIds(
                                            items = thisChatRow,
                                            manualChatIds =
                                                appState.chatFolderPreferences.membershipFor(
                                                    accountRef,
                                                    folder.id,
                                                ),
                                            rule =
                                                appState.chatFolderPreferences.folderRule(
                                                    accountRef,
                                                    folder.id,
                                                ),
                                            excludedChatIds =
                                                appState.chatFolderPreferences.excludedChats(
                                                    accountRef,
                                                    folder.id,
                                                ),
                                            activeAccountIdHex = appState.activeAccount?.accountIdHex,
                                            isMuted = { groupIdHex ->
                                                thisChatRow.any {
                                                    it.group.groupIdHex == groupIdHex && it.engineMuted()
                                                }
                                            },
                                            displayTitle = {
                                                chatListItemDisplayTitle(it, appState, groupTitleCopy)
                                            },
                                        )
                                    }
                            if (effective) folder to manual else null
                        }
                }

            GroupDetailsOverviewActions(inputs, actions, collapseLongMessages)
            GroupDetailsOverviewLifecycle(inputs, actions, folderNames, chatIdLower)
        }
    }
}

/** Dismissible banner for the latest group mutation failure. */
@Suppress("FunctionNaming")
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
internal fun groupDetailsSubtitle(memberCount: Int): String {
    val subtitle = R.plurals.group_details_subtitle
    return pluralStringResource(subtitle, memberCount, memberCount)
}
