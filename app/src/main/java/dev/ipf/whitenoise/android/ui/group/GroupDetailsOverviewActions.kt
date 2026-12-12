@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.setArchived
import dev.ipf.whitenoise.android.state.updateMessageRetention
import dev.ipf.whitenoise.android.state.updateWideGroupMessagesOverrideInGroup
import dev.ipf.whitenoise.android.state.wideGroupMessagesGlobalDefault
import dev.ipf.whitenoise.android.state.wideGroupMessagesOverrideInGroup
import dev.ipf.whitenoise.android.ui.chats.ChatFolderPickerSheet
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.rememberMeasuredContourClick
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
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
        current == ChatDetailsDestination.ReadingAndLanguage -> {
            BackHandler { subScreens.close() }
            inputs.sheets.detailsRoute { ChatReadingLanguageScreen(inputs, subScreens::close) }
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
                    onBack = subScreens::close,
                    feedback = groupFeedback,
                )
            }
        }
        else -> inputs.sheets.detailsRoute { GroupDetailsOverview(inputs, actions) }
    }
}

/**
 * Layer 2 Chat settings screen (mirrors Settings → Chats): unheaded preferences card and
 * unheaded chat-actions card, with folder picker support.
 */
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
    var showWideGroupMessagesPicker by rememberSaveable(controller.group.groupIdHex) { mutableStateOf(false) }
    val folderSummary =
        folderNames
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { (folder, _) -> folder.name }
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
                    onOpenWideGroupMessages = { showWideGroupMessagesPicker = true },
                    onOpenFolders = { showFolderPicker = true },
                )
            }
            item(key = "chat_actions") { ChatSettingsActionsGroup(inputs = inputs, actions = actions) }
        }
    }
    if (showWideGroupMessagesPicker && !inputs.sheets.isDm) {
        val labels = wideGroupMessagesChoiceLabels(appState.wideGroupMessagesGlobalDefault)
        val currentOverride =
            appState.wideGroupMessagesOverrideInGroup(
                controller.group.groupIdHex,
                accountRef = controller.boundAccountRef,
            )
        ChoiceDialog(
            title = stringResource(R.string.wide_group_messages),
            values = WideGroupMessagesChoice.entries,
            selected = wideGroupMessagesChoiceFor(currentOverride),
            label = labels::getValue,
            supportingText = stringResource(R.string.wide_group_messages_subtitle),
            onDismiss = { showWideGroupMessagesPicker = false },
            onSelect = { choice ->
                showWideGroupMessagesPicker = false
                appState.updateWideGroupMessagesOverrideInGroup(
                    controller.group.groupIdHex,
                    choice.override,
                    accountRef = controller.boundAccountRef,
                )
            },
        )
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

/** Preferences card on Layer 2 Chat settings: notifications, bubble colors, reading & language, and folders. */
@Composable
private fun ChatSettingsPreferencesGroup(
    inputs: GroupDetailsOverviewInputs,
    folderSummary: String?,
    onOpenChild: (ChatDetailsDestination) -> Unit,
    onOpenWideGroupMessages: () -> Unit,
    onOpenFolders: () -> Unit,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val defaultReadingLabel = stringResource(R.string.chat_reading_default)
    val readingLanguageValue =
        chatReadingLanguageSummary(
            appState = appState,
            accountRef = controller.boundAccountRef,
            groupIdHex = controller.group.groupIdHex,
            pickers = inputs.pickers,
        ).takeUnless { it == defaultReadingLabel }
    val wideGroupMessagesValue =
        if (inputs.sheets.isDm) {
            null
        } else {
            stringResource(
                wideGroupMessagesLabelRes(
                    override =
                        appState.wideGroupMessagesOverrideInGroup(
                            controller.group.groupIdHex,
                            accountRef = controller.boundAccountRef,
                        ),
                    globalDefaultEnabled = appState.wideGroupMessagesGlobalDefault,
                ),
            )
        }
    SettingsGroup(
        modifier = Modifier.testTag("chat_info.actions"),
        destination = "chat-settings",
        surface = "chat-preferences",
    ) {
        notificationsRow(inputs) { onOpenChild(ChatDetailsDestination.NotificationSettings) }
        row("bubble_colors") { rowContext ->
            SettingsLink(
                context = rowContext,
                title = stringResource(R.string.chat_bubble_colors),
                explanation = stringResource(R.string.explanation_appearance_chat_bubble_colors),
                routeKey = "bubble-colors",
                onClick = { onOpenChild(ChatDetailsDestination.BubbleColors) },
                leading = { SettingsLeadingIcon(R.drawable.ic_palette) },
            )
        }
        if (wideGroupMessagesValue != null) {
            wideGroupMessagesRow(value = wideGroupMessagesValue, onOpen = onOpenWideGroupMessages)
        }
        readingAndLanguageRow(readingLanguageValue) {
            onOpenChild(ChatDetailsDestination.ReadingAndLanguage)
        }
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
                    subtitle = stringResource(R.string.copy_chat_link_subtitle),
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
                inputs.sheets.appState.presentProfileWithContour(
                    npub,
                    groupsInCommon = true,
                    origin = origin,
                    contour = contour,
                )
            }
        },
        onAddToGroup = { showDmAddToGroups = true },
        onStartGroup = { origin ->
            if (peerHex != null && peerNpub != null) {
                val candidate = RecipientSearch.Candidate(peerHex, inputs.sheets.conversationTitle, peerNpub)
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

/** Renders the Reading & language navigation row with any active local reading overrides. */
private fun SettingsGroupScope.readingAndLanguageRow(
    summary: String?,
    onOpen: () -> Unit,
) {
    row("reading_language") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.chat_reading_and_language),
            value = summary,
            explanation = stringResource(R.string.explanation_chat_info_reading_language),
            routeKey = "reading-language",
            onClick = onOpen,
            modifier = Modifier.testTag("chat_info.reading_language"),
            leading = { SettingsLeadingIcon(R.drawable.ic_translate) },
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
