@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.accountSelectionName
import dev.ipf.whitenoise.android.state.defaultPseudonymOrNull
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.state.setArchived
import dev.ipf.whitenoise.android.state.settingForChat
import dev.ipf.whitenoise.android.state.updateMessageRetention
import dev.ipf.whitenoise.android.translation.ScopedTranslationSettingsLink
import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET
import dev.ipf.whitenoise.android.ui.chats.ChatFolderPickerSheet
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.chatControlSpecs
import dev.ipf.whitenoise.android.ui.settings.chatReadingSpecs
import dev.ipf.whitenoise.android.ui.settings.rememberMeasuredContourClick
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import java.util.Locale

internal const val CHAT_SETTINGS_SCREEN_TAG = "chat_settings.screen"
internal const val DM_GROUPS_SCREEN_TAG = "dm_groups.screen"

/**
 * Renders the active Layer 2 / Layer 3 details screen (or falls back to Layer 1 overview).
 * Keeps route branching out of oversized `GroupDetailsScreen.kt`.
 */
@Composable
internal fun GroupDetailsContentRoute(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    groupFeedback: @Composable () -> Unit,
) {
    val subScreens = inputs.sheets.subScreens
    val isDm = inputs.sheets.isDm
    val current = subScreens.current
    when {
        current == ChatDetailsDestination.GroupInfo -> inputs.sheets.GroupInfoRoute(inputs.developer, actions)
        current == ChatDetailsDestination.ChatSettings -> {
            BackHandler { subScreens.close() }
            inputs.sheets.detailsRoute {
                ChatSettingsScreen(
                    inputs = inputs,
                    actions = actions,
                    onOpenChild = { child -> subScreens.openChild(ChatDetailsDestination.ChatSettings, child) },
                    onBack = subScreens::close,
                    feedback = groupFeedback,
                )
            }
        }
        current == ChatDetailsDestination.DmGroups && isDm -> {
            BackHandler { subScreens.close() }
            inputs.sheets.detailsRoute { DmGroupsRoute(inputs, subScreens::close) }
        }
        current == ChatDetailsDestination.GroupManagement && !isDm -> {
            BackHandler { subScreens.close() }
            inputs.sheets.detailsRoute {
                GroupManagementScreen(
                    inputs = inputs,
                    actions = actions,
                    onOpenRelays = {
                        subScreens.openChild(ChatDetailsDestination.GroupManagement, ChatDetailsDestination.Relays)
                    },
                    onOpenMediaServers = {
                        subScreens.openChild(
                            ChatDetailsDestination.GroupManagement,
                            ChatDetailsDestination.MediaServers,
                        )
                    },
                    onBack = subScreens::close,
                    feedback = groupFeedback,
                )
            }
        }
        current == ChatDetailsDestination.MediaServers && !isDm -> {
            BackHandler { subScreens.close() }
            inputs.sheets.detailsRoute { GroupMediaServersRoute(inputs, actions, groupFeedback) }
        }
        else -> inputs.sheets.detailsRoute { GroupDetailsOverview(inputs, actions) }
    }
}

/**
 * Layer 2 Chat settings with chat links, reading preferences, chat controls and the existing chat actions.
 */
@Suppress("LongMethod") // The screen's cards and the pickers they open read best as one list.
@Composable
@NonRestartableComposable
internal fun ChatSettingsScreen(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    onOpenChild: (ChatDetailsDestination) -> Unit,
    onBack: () -> Unit,
    feedback: @Composable () -> Unit = {},
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    LaunchedEffect(appState) { appState.refreshTtsAvailability(ifNeeded = true) }
    val chatIdLower = controller.group.groupIdHex.lowercase(Locale.ROOT)
    val folderNames = rememberChatDetailsFolders(inputs, chatIdLower)
    var showFolderCreate by inputs.sheets.showFolderCreateState
    var showFolderPicker by inputs.pickers.showFolderPickerState
    var openScopedSetting by rememberSaveable(controller.group.groupIdHex, controller.boundAccountRef) {
        mutableStateOf<String?>(null)
    }
    val folderSummary =
        if (folderNames.isEmpty()) {
            null
        } else {
            pluralStringResource(R.plurals.chat_settings_folder_count, folderNames.size, folderNames.size)
        }
    SettingsScaffold(
        title = stringResource(R.string.chat_settings_section),
        onBack = onBack,
        modifier = Modifier.testTag(CHAT_SETTINGS_SCREEN_TAG),
    ) {
        SettingsList {
            item(key = "feedback") { feedback() }
            item(key = "preferences") {
                ChatSettingsPreferencesGroup(
                    inputs = inputs,
                    folderSummary = folderSummary,
                    onOpenChild = onOpenChild,
                    onOpenScopedSetting = { openScopedSetting = it },
                    onOpenFolders = { showFolderPicker = true },
                )
            }
            item(key = "chat_actions") { ChatSettingsActionsGroup(inputs = inputs, actions = actions) }
        }
    }
    openScopedSetting?.let { settingId ->
        ChatScopedSettingPicker(appState, controller, settingId, inputs.sheets.isDm) { openScopedSetting = null }
    }
    if (showFolderPicker) {
        ChatFolderPickerSheet(
            appState = appState,
            targetChatIds = listOf(chatIdLower),
            ruleMatchedFolderIds =
                folderNames
                    .filterNot { (_, manual) -> manual }
                    .mapTo(HashSet()) { (folder, _) -> folder.id },
            onCreateFolder = {
                showFolderPicker = false
                showFolderCreate = true
            },
            onDismiss = { showFolderPicker = false },
        )
    }
}

/** Groups chat links, reading preferences and shortcuts with a shared leading edge for their labels. */
@Composable
private fun ChatSettingsPreferencesGroup(
    inputs: GroupDetailsOverviewInputs,
    folderSummary: String?,
    onOpenChild: (ChatDetailsDestination) -> Unit,
    onOpenScopedSetting: (String) -> Unit,
    onOpenFolders: () -> Unit,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val rows = chatScopedRowStates(appState, controller, inputs.sheets.isDm).associateBy { it.spec }
    Column(
        modifier = Modifier.testTag("chat_info.actions"),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        SettingsGroup(destination = "chat-settings", surface = "chat-preferences") {
            notificationsRow(inputs) { onOpenChild(ChatDetailsDestination.NotificationSettings) }
            row("folders") { rowContext ->
                SettingsLink(
                    context = rowContext,
                    title = stringResource(R.string.chat_folders_title),
                    value = folderSummary,
                    onClick = onOpenFolders,
                    modifier = Modifier.testTag("chat_info.folders"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_folder) },
                )
            }
        }
        SettingsSection(stringResource(R.string.chat_settings_reading_appearance))
        SettingsGroup(destination = "chat-settings", surface = "chat-reading") {
            row(TRANSLATION_ENABLED.key.id) { rowContext ->
                val group = controller.group.groupIdHex
                val account = controller.boundAccountRef
                ScopedTranslationSettingsLink(
                    rowContext,
                    appState.settingForChat(TRANSLATION_ENABLED.key, group, account),
                    appState.settingForChat(TRANSLATION_TARGET.key, group, account),
                    chatSettingRowTag(TRANSLATION_ENABLED),
                ) { onOpenScopedSetting(TRANSLATION_ENABLED.key.id) }
            }
            chatScopedSettingRows(chatReadingSpecs.mapNotNull(rows::get), onOpenScopedSetting)
        }
        SettingsSection(stringResource(R.string.chat_settings_controls))
        SettingsGroup(destination = "chat-settings", surface = "chat-controls") {
            chatScopedSettingRows(chatControlSpecs.mapNotNull(rows::get), onOpenScopedSetting)
        }
    }
}

/** Secondary chat actions card on Layer 2 Chat settings: copy link, pin shortcut, and archive. */
@Composable
private fun ChatSettingsActionsGroup(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    LaunchedEffect(appState) { appState.refreshTtsAvailability(ifNeeded = true) }
    val activeMutation by inputs.sheets.activeMutationState
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    SettingsGroup(
        modifier = Modifier.testTag("chat_info.chat_actions"),
        destination = "chat-settings",
        surface = "chat-actions",
    ) {
        if (!inputs.sheets.isDm && !inputs.readOnlyInvite) {
            row("copy_chat_link") { rowContext ->
                SettingsAction(
                    context = rowContext,
                    title = stringResource(R.string.copy_chat_link),
                    explanation = stringResource(R.string.explanation_chat_info_copy_chat_link),
                    onClick = { inputs.clipboard.copy(ChatLink.uri(controller.group.groupIdHex)) },
                    leading = { SettingsLeadingIcon(R.drawable.ic_link) },
                )
            }
        }
        row("pin_shortcut") { rowContext ->
            PinConversationAction(rowContext, appState, controller, inputs.sheets.conversationTitle)
        }
        if (!inputs.readOnlyInvite) {
            archiveChatRow(
                archived = controller.presentedArchived,
                enabled = !mutationsBlocked,
                inProgress = activeMutation?.action == GroupMutationAction.Archive,
                onClick = {
                    actions.runMutation(
                        action = GroupMutationAction.Archive,
                        mutation = { controller.setArchived(!controller.presentedArchived) },
                    )
                },
            )
        }
    }
}

/** Stateful adapter wiring [GroupDetailsOverviewInputs] into the stateless [DmGroupsScreen]. */
@Composable
private fun DmGroupsRoute(
    inputs: GroupDetailsOverviewInputs,
    onBack: () -> Unit,
) {
    val peerHex = inputs.dmPeerAccountIdHex
    val peerNpub = inputs.dmPeerNpub
    var showDmAddToGroups by inputs.showDmAddToGroupsState
    val addingDmPeerToGroups by inputs.addingDmPeerToGroupsState
    DmGroupsScreen(
        hasPeer = peerHex != null && peerNpub != null,
        addingDmPeerToGroups = addingDmPeerToGroups,
        onGroupsInCommon = { origin, contour ->
            peerNpub?.let { npub ->
                inputs.sheets.controller.openingProfile {
                    inputs.sheets.appState.presentProfileWithContour(
                        npub,
                        groupsInCommon = true,
                        origin = origin,
                        contour = contour,
                    )
                }
            }
        },
        onAddToGroup = { showDmAddToGroups = true },
        onStartGroup = { origin ->
            if (peerHex != null && peerNpub != null) {
                val state = inputs.sheets.appState
                val nickname = state.contactNicknameFor(inputs.sheets.controller.boundAccountRef, peerHex)
                val name = state.profiles.accountSelectionName(peerHex, cachedOnly = true)
                val candidate =
                    RecipientSearch.Candidate(
                        peerHex,
                        nickname ?: name.text ?: state.defaultPseudonymOrNull(peerHex) ?: state.shortNpub(peerHex),
                        peerNpub,
                        displayNameIsRealName = nickname != null || name.text != null,
                        hasNickname = nickname != null,
                        displayNameIsNotificationHint = nickname == null && name.fromNotification,
                    )
                inputs.onStartGroupWithPeerMeasured?.invoke(candidate, origin)
                    ?: inputs.onStartGroupWithPeer(candidate)
            }
        },
        onBack = onBack,
    )
}

/** Layer 2 Groups screen for a DM peer: Groups in common, Add to a group, and Start group. */
@Composable
@Suppress("LongParameterList")
internal fun DmGroupsScreen(
    hasPeer: Boolean,
    addingDmPeerToGroups: Boolean,
    onGroupsInCommon: (Rect?, SettingsContour?) -> Unit,
    onAddToGroup: () -> Unit,
    onStartGroup: (Rect?) -> Unit,
    onBack: () -> Unit,
) {
    SettingsScaffold(
        title = stringResource(R.string.profile_groups_section),
        onBack = onBack,
        modifier = Modifier.testTag(DM_GROUPS_SCREEN_TAG),
    ) {
        SettingsList {
            if (hasPeer) {
                item(key = "dm_groups") {
                    SettingsGroup(
                        modifier = Modifier.testTag("chat_info.group_actions"),
                        destination = "dm-groups",
                        surface = "dm-groups",
                    ) {
                        row("groups_in_common") { rowContext ->
                            val launch = rememberMeasuredContourClick(onGroupsInCommon)
                            SettingsLink(
                                context = rowContext,
                                title = stringResource(R.string.person_groups_in_common),
                                onClick = launch.second,
                                leading = { SettingsLeadingIcon(R.drawable.ic_group) },
                                modifier = launch.first.testTag("chat_info.groups_in_common"),
                            )
                        }
                        row("add_to_group") { rowContext ->
                            SettingsLink(
                                context = rowContext,
                                title = stringResource(R.string.person_add_to_group),
                                routeKey = "add-to-groups",
                                onClick = onAddToGroup,
                                enabled = !addingDmPeerToGroups,
                                leading = { SettingsLeadingIcon(R.drawable.ic_playlist_add) },
                                modifier = Modifier.testTag("chat_info.add_to_group"),
                            )
                        }
                        row("start_group") { rowContext ->
                            val launch = rememberMeasuredControlClick(onStartGroup)
                            SettingsAction(
                                context = rowContext,
                                title = stringResource(R.string.person_start_group),
                                onClick = launch.second,
                                leading = { SettingsLeadingIcon(R.drawable.ic_group_add) },
                                modifier = launch.first.testTag("chat_info.start_group"),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Disappearing timer sheet host used by the Layer 1 quick-action pill on Group/DM overview. */
@Composable
internal fun GroupDetailsDisappearingDialog(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    LaunchedEffect(appState) { appState.refreshTtsAvailability(ifNeeded = true) }
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    var showDisappearingPicker by inputs.pickers.showDisappearingPickerState
    DisappearingTimerEditor(
        open = showDisappearingPicker,
        currentSecs = controller.group.disappearingMessageSecs,
        editable = disappearingTimerEditable(inputs.canEdit, mutationsBlocked),
        identity = inputs.ownIdentity,
        resetKeys = arrayOf(controller, appState.activeAccountRef, appState.runtimeGeneration),
        onDismiss = { showDisappearingPicker = false },
        onApply = { secs ->
            actions.runMutation(
                action = GroupMutationAction.DisappearingMessages,
                mutation = { controller.updateMessageRetention(secs.toULong()) },
            )
        },
    )
}

/** Renders the Notifications navigation row with the conversation's active alert summary. */
private fun SettingsGroupScope.notificationsRow(
    inputs: GroupDetailsOverviewInputs,
    onOpen: () -> Unit,
) {
    row("notifications") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.notifications),
            routeKey = "notifications",
            onClick = onOpen,
            modifier = Modifier.performanceTestTag(PerformanceTestTags.GROUP_NOTIFICATION_SETTINGS),
            value =
                conversationNotificationSummary(
                    inputs.sheets.appState,
                    inputs.sheets.controller.group.groupIdHex,
                    inputs.conversationNotifyMode,
                ),
            leading = { SettingsLeadingIcon(R.drawable.ic_settings_notifications) },
        )
    }
}

/** Renders the Archive / Unarchive action row with mutation progress feedback. */
private fun SettingsGroupScope.archiveChatRow(
    archived: Boolean,
    enabled: Boolean,
    inProgress: Boolean,
    onClick: () -> Unit,
) {
    row("archive") { rowContext ->
        SettingsAction(
            context = rowContext,
            title = stringResource(if (archived) R.string.unarchive_chat else R.string.archive_chat),
            onClick = onClick,
            enabled = enabled,
            leading = {
                DangerLeading(
                    icon = if (archived) R.drawable.ic_unarchive else R.drawable.ic_archive,
                    inProgress = inProgress,
                )
            },
        )
    }
}
