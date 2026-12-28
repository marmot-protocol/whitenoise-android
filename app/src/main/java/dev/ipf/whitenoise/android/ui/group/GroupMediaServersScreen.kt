@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.defaultGroupMediaServers
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.replaceGroupMediaServers
import dev.ipf.whitenoise.android.ui.settings.SettingsCallout
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import dev.ipf.whitenoise.android.ui.settings.SettingsRowDefaults
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

/** Entry row inside Group management → group policy, directly below Relays. */
internal fun SettingsGroupScope.groupMediaServersRow(
    controller: ConversationController,
    onOpen: () -> Unit,
) {
    row("media_servers") { rowContext ->
        val rosterReady = controller.memberRosterState == GroupRosterLoadState.READY
        val encryptedMedia = controller.group.encryptedMedia
        val value =
            when {
                !rosterReady -> null
                !encryptedMedia.required -> stringResource(R.string.group_media_servers_none)
                else -> {
                    val count = encryptedMedia.defaultBlobEndpoints.count { it.baseUrl.isNotBlank() }
                    pluralStringResource(R.plurals.group_media_server_count, count, count)
                }
            }
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.group_media_servers),
            value = value,
            explanation = stringResource(R.string.explanation_chat_info_media_servers),
            routeKey = "media-servers",
            onClick = onOpen,
            modifier = Modifier.testTag("chat_info.media_servers"),
            leading = { SettingsLeadingIcon(R.drawable.ic_settings_hard_drive) },
        )
    }
}

/** Stateful adapter wiring [GroupDetailsOverviewInputs] into [GroupMediaServersScreen]. */
@Composable
internal fun GroupMediaServersRoute(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    groupFeedback: @Composable () -> Unit,
) {
    val controller = inputs.sheets.controller
    val appState = inputs.sheets.appState
    val reviewRuntime = inputs.sheets.review.reviewRuntime
    val activeMutation by inputs.sheets.activeMutationState
    val scope = rememberCoroutineScope()
    val defaultServers by produceState(initialValue = emptyList<String>()) {
        value = defaultGroupMediaServers()
    }
    val encryptedMedia = controller.group.encryptedMedia
    val hasEditRights = controller.canEditGroupSettings && encryptedMedia.required
    val saving = activeMutation?.action == GroupMutationAction.GroupMediaServers
    GroupMediaServersScreen(
        accountRef = controller.boundAccountRef,
        groupIdHex = controller.group.groupIdHex,
        endpoints = encryptedMedia.defaultBlobEndpoints,
        mediaEnabled = encryptedMedia.required,
        rosterState = controller.memberRosterState,
        hasEditRights = hasEditRights,
        mutationsBlocked = inputs.sheets.review.mutationsBlocked,
        saving = saving,
        defaultServers = defaultServers,
        onRetryRoster = { scope.launch { controller.retryMembers() } },
        onSave = { submitted, onSuccess ->
            val targetGroupIdHex = controller.group.groupIdHex
            actions.runMutation(
                action = GroupMutationAction.GroupMediaServers,
                mutation = { controller.replaceGroupMediaServers(submitted) },
                onSuccess = {
                    if (controller.isCurrentGroupMutationOwner(appState, reviewRuntime) &&
                        controller.group.groupIdHex == targetGroupIdHex
                    ) {
                        onSuccess()
                    }
                },
            )
        },
        onBack = inputs.sheets.subScreens::close,
        feedback = groupFeedback,
    )
}

/**
 * Layer 3 screen for a group's encrypted-media Blossom servers.
 * Members view the configured servers read-only; admins edit, validate, confirm, and commit changes.
 */
@Composable
@Suppress("LongParameterList")
internal fun GroupMediaServersScreen(
    accountRef: String?,
    groupIdHex: String,
    endpoints: List<AppBlobEndpointFfi>,
    mediaEnabled: Boolean,
    rosterState: GroupRosterLoadState,
    hasEditRights: Boolean,
    mutationsBlocked: Boolean,
    saving: Boolean,
    defaultServers: List<String>,
    onSave: (List<AppBlobEndpointFfi>, onSuccess: () -> Unit) -> Unit,
    onBack: () -> Unit,
    onRetryRoster: () -> Unit = {},
    feedback: @Composable () -> Unit = {},
    editorState: GroupMediaServerEditorState =
        rememberGroupMediaServerEditorState(accountRef, groupIdHex, endpoints),
) {
    val rosterReady = rosterState == GroupRosterLoadState.READY
    // Drop the draft only once roster hydration settles and the user actually lacks rights.
    // Temporary blocks (unhydrated reload, failed roster retry, mutationsBlocked, mutation errors) keep the draft.
    LaunchedEffect(rosterReady, hasEditRights, editorState) {
        if (rosterReady && !hasEditRights && editorState.isEditing) editorState.cancelEdit(endpoints)
    }
    BackHandler(enabled = editorState.isEditing) {
        editorState.handleEditBack(endpoints, saving)
    }
    val controlsEnabled = hasEditRights && rosterReady && !mutationsBlocked && !saving
    val canSave = editorState.isEditing && editorState.draft.canSave(endpoints)
    SettingsScaffold(
        title = stringResource(R.string.group_media_servers),
        onBack = {
            if (editorState.isEditing) editorState.handleEditBack(endpoints, saving) else onBack()
        },
        bottomBar = {
            GroupMediaServersBottomBar(
                isEditing = editorState.isEditing,
                canShowEditAction = hasEditRights && rosterReady,
                controlsEnabled = controlsEnabled,
                canSave = canSave,
                saving = saving,
                onEditClick = { editorState.beginEdit(endpoints) },
                onCancelClick = { editorState.cancelEdit(endpoints) },
                onSaveClick = { editorState.openConfirm() },
            )
        },
    ) {
        GroupMediaServersBody(
            editorState = editorState,
            endpoints = endpoints,
            mediaEnabled = mediaEnabled,
            rosterState = rosterState,
            hasEditRights = hasEditRights,
            controlsEnabled = controlsEnabled,
            defaultServers = defaultServers,
            onRetryRoster = onRetryRoster,
            feedback = feedback,
        )
    }
    if (editorState.confirmOpen && editorState.isEditing) {
        val diff = editorState.draft.diffAgainst(endpoints)
        GroupMediaServersConfirmDialog(
            diff = diff,
            confirmEnabled = controlsEnabled && diff.hasChanges,
            onConfirm = {
                editorState.dismissConfirm()
                val submitted = editorState.draft.toEndpoints()
                onSave(submitted) { editorState.cancelEdit(submitted) }
            },
            onDismiss = editorState::dismissConfirm,
        )
    }
}

private val GroupRosterLoadState.isFailure: Boolean
    get() = this == GroupRosterLoadState.FAILED || this == GroupRosterLoadState.INCONSISTENT

/** Scrollable body of [GroupMediaServersScreen]: intro, server list, editor form, and member callout. */
@Composable
private fun GroupMediaServersBody(
    editorState: GroupMediaServerEditorState,
    endpoints: List<AppBlobEndpointFfi>,
    mediaEnabled: Boolean,
    rosterState: GroupRosterLoadState,
    hasEditRights: Boolean,
    controlsEnabled: Boolean,
    defaultServers: List<String>,
    onRetryRoster: () -> Unit,
    feedback: @Composable () -> Unit,
) {
    val rosterReady = rosterState == GroupRosterLoadState.READY
    val editing = editorState.isEditing
    val displayed = if (editing) editorState.draft.entries else GroupMediaServerDraft.fromEndpoints(endpoints).entries
    Column(Modifier.fillMaxSize().testTag(GROUP_MEDIA_SERVERS_SCREEN_TAG)) {
        if (editing) GroupMediaServerAnnouncementRegion(editorState.announcement)
        feedback()
        if (editing && rosterState.isFailure) {
            Box(Modifier.padding(top = WhiteNoiseSpacing.Related).testTag(GROUP_MEDIA_SERVERS_ROSTER_ERROR_TAG)) {
                GroupRosterLoadStatus(state = rosterState, onRetry = onRetryRoster)
            }
        }
        SettingsList(modifier = Modifier.weight(1f)) {
            if (mediaEnabled && (rosterReady || editing)) {
                item(key = "intro") {
                    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                        SettingsExplainer(stringResource(R.string.group_media_servers_intro))
                        SettingsExplainer(stringResource(R.string.group_media_servers_tap_to_load))
                    }
                }
            }
            item(key = "section") { SettingsSection(stringResource(R.string.group_media_servers_section)) }
            item(key = "servers") {
                GroupMediaServersSectionContent(
                    rosterState = rosterState,
                    mediaEnabled = mediaEnabled,
                    entries = displayed,
                    isEditing = editing,
                    canRemove = editorState.draft::canRemove,
                    controlsEnabled = controlsEnabled,
                    onRemove = editorState::removeServer,
                    onRetryRoster = onRetryRoster,
                )
            }
            groupMediaServersFooter(
                editorState = editorState,
                endpoints = endpoints,
                defaultServers = defaultServers,
                controlsEnabled = controlsEnabled,
                showMemberCallout = !hasEditRights && mediaEnabled && rosterReady,
            )
        }
    }
}

/** Appends the last-server note, edit form, or read-only admin callout below the media-server list. */
private fun LazyListScope.groupMediaServersFooter(
    editorState: GroupMediaServerEditorState,
    endpoints: List<AppBlobEndpointFfi>,
    defaultServers: List<String>,
    controlsEnabled: Boolean,
    showMemberCallout: Boolean,
) {
    if (editorState.isEditing) {
        if (editorState.draft.entries.size <= 1) {
            item(key = "last_server_note") {
                SettingsExplainer(
                    stringResource(R.string.group_media_servers_last),
                    Modifier.testTag(GROUP_MEDIA_SERVERS_LAST_NOTE_TAG),
                )
            }
        }
        item(key = "add_form") {
            GroupMediaServerAddForm(editorState, endpoints, defaultServers, controlsEnabled)
        }
    } else if (showMemberCallout) {
        item(key = "member_callout") {
            SettingsCallout(
                text = stringResource(R.string.group_media_servers_member_detail),
                modifier = Modifier.testTag(GROUP_MEDIA_SERVERS_MEMBER_TAG),
                title = stringResource(R.string.group_media_servers_admin_title),
                icon = R.drawable.ic_admin_panel_settings,
            )
        }
    }
}

/** Segmented settings group rendering the loading, roster-error, text-only, or configured media-server rows. */
@Composable
private fun GroupMediaServersSectionContent(
    rosterState: GroupRosterLoadState,
    mediaEnabled: Boolean,
    entries: List<GroupMediaServerEntry>,
    isEditing: Boolean,
    canRemove: (Int) -> Boolean,
    controlsEnabled: Boolean,
    onRemove: (Int) -> Unit,
    onRetryRoster: () -> Unit,
) {
    SettingsGroup(
        modifier = Modifier.testTag(GROUP_MEDIA_SERVERS_LIST_TAG),
        destination = "media-servers",
        surface = "group-media-servers",
    ) {
        when {
            !isEditing && rosterState.isFailure ->
                row("roster_error") { context ->
                    GroupMediaServerRosterErrorRow(context, rosterState, onRetryRoster)
                }
            !isEditing && rosterState == GroupRosterLoadState.LOADING ->
                row("loading") { context -> GroupMediaServerLoadingRow(context) }
            !mediaEnabled && !isEditing -> row("text_only") { context -> GroupMediaServerTextOnlyRow(context) }
            entries.isEmpty() -> row("empty") { context -> GroupMediaServerEmptyRow(context) }
            else -> {
                entries.forEachIndexed { index, entry ->
                    row("${entry.locatorKind}:${entry.baseUrl}:$index") { context ->
                        GroupMediaServerRow(
                            context = context,
                            number = index + 1,
                            entry = entry,
                            showRemove = isEditing && entry.isEditable,
                            removeEnabled = controlsEnabled && canRemove(index),
                            onRemove = { onRemove(index) },
                        )
                    }
                }
            }
        }
    }
}

/** One media-server row with merged ordinal/URL semantics and an optional remove action in edit mode. */
@Composable
private fun GroupMediaServerRow(
    context: SettingsRowContext,
    number: Int,
    entry: GroupMediaServerEntry,
    showRemove: Boolean,
    removeEnabled: Boolean,
    onRemove: () -> Unit,
) {
    SettingsGroupPanel(context, Modifier.testTag("$GROUP_MEDIA_SERVERS_ROW_TAG_PREFIX${entry.baseUrl}")) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(
                        start = WhiteNoiseSpacing.FormField,
                        end = if (showRemove) 4.dp else WhiteNoiseSpacing.FormField,
                    ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {},
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsLeadingIcon(
                    R.drawable.ic_settings_hard_drive,
                    Modifier.padding(end = SettingsRowDefaults.LeadingContentGap),
                )
                Column(
                    modifier = Modifier.weight(1f).padding(vertical = WhiteNoiseSpacing.Related + 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.group_media_server_number, number),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        text = formatLtrUrl(entry.baseUrl),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            if (showRemove) {
                IconButton(
                    onClick = onRemove,
                    enabled = removeEnabled,
                    modifier = Modifier.testTag("$GROUP_MEDIA_SERVERS_REMOVE_TAG_PREFIX${entry.baseUrl}"),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.group_media_servers_remove, number),
                        tint =
                            if (removeEnabled) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                            },
                    )
                }
            }
        }
    }
}

/** Read-only notice row for groups created without encrypted-media servers. */
@Composable
private fun GroupMediaServerTextOnlyRow(context: SettingsRowContext) {
    SettingsGroupPanel(context, Modifier.testTag(GROUP_MEDIA_SERVERS_TEXT_ONLY_TAG)) {
        Text(
            text = stringResource(R.string.group_media_servers_text_only),
            modifier =
                Modifier.padding(
                    horizontal = WhiteNoiseSpacing.FormField,
                    vertical = WhiteNoiseSpacing.Related + 4.dp,
                ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** Notice row shown if a media-enabled group currently carries no configured server entries. */
@Composable
private fun GroupMediaServerEmptyRow(context: SettingsRowContext) {
    SettingsGroupPanel(context, Modifier.testTag(GROUP_MEDIA_SERVERS_EMPTY_TAG)) {
        Text(
            text = stringResource(R.string.group_media_servers_empty),
            modifier =
                Modifier.padding(
                    horizontal = WhiteNoiseSpacing.FormField,
                    vertical = WhiteNoiseSpacing.Related + 4.dp,
                ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** Loading row shown until authoritative group details and roster finish hydrating. */
@Composable
private fun GroupMediaServerLoadingRow(context: SettingsRowContext) {
    SettingsGroupPanel(context, Modifier.testTag(GROUP_MEDIA_SERVERS_LOADING_TAG)) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = WhiteNoiseSpacing.FormField,
                        vertical = WhiteNoiseSpacing.FormField,
                    ),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
                strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
            )
        }
    }
}

/** Recovery row shown when authoritative group details or roster fail or diverge. */
@Composable
private fun GroupMediaServerRosterErrorRow(
    context: SettingsRowContext,
    rosterState: GroupRosterLoadState,
    onRetry: () -> Unit,
) {
    SettingsGroupPanel(context, Modifier.testTag(GROUP_MEDIA_SERVERS_ROSTER_ERROR_TAG)) {
        Box(Modifier.padding(top = WhiteNoiseSpacing.Related + 4.dp, bottom = 4.dp)) {
            GroupRosterLoadStatus(state = rosterState, onRetry = onRetry)
        }
    }
}

internal const val GROUP_MEDIA_SERVERS_SCREEN_TAG = "group_media_servers.screen"
internal const val GROUP_MEDIA_SERVERS_LIST_TAG = "group_media_servers.list"
internal const val GROUP_MEDIA_SERVERS_ROW_TAG_PREFIX = "group_media_servers.row."
internal const val GROUP_MEDIA_SERVERS_REMOVE_TAG_PREFIX = "group_media_servers.remove."
internal const val GROUP_MEDIA_SERVERS_TEXT_ONLY_TAG = "group_media_servers.text_only"
internal const val GROUP_MEDIA_SERVERS_EMPTY_TAG = "group_media_servers.empty"
internal const val GROUP_MEDIA_SERVERS_LOADING_TAG = "group_media_servers.loading"
internal const val GROUP_MEDIA_SERVERS_ROSTER_ERROR_TAG = "group_media_servers.roster_error"
internal const val GROUP_MEDIA_SERVERS_MEMBER_TAG = "group_media_servers.member_note"
internal const val GROUP_MEDIA_SERVERS_LAST_NOTE_TAG = "group_media_servers.last_note"
internal const val GROUP_MEDIA_SERVERS_INPUT_TAG = "group_media_servers.input"
internal const val GROUP_MEDIA_SERVERS_ADD_TAG = "group_media_servers.add"
internal const val GROUP_MEDIA_SERVERS_USE_DEFAULTS_TAG = "group_media_servers.use_defaults"
internal const val GROUP_MEDIA_SERVERS_EDIT_TAG = "group_media_servers.edit"
internal const val GROUP_MEDIA_SERVERS_CANCEL_TAG = "group_media_servers.cancel"
internal const val GROUP_MEDIA_SERVERS_SAVE_TAG = "group_media_servers.save"
internal const val GROUP_MEDIA_SERVERS_CONFIRM_SAVE_TAG = "group_media_servers.confirm.save"
internal const val GROUP_MEDIA_SERVERS_CONFIRM_CANCEL_TAG = "group_media_servers.confirm.cancel"
internal const val GROUP_MEDIA_SERVERS_ANNOUNCEMENT_TAG = "group_media_servers.announcement"
internal const val GROUP_MEDIA_SERVERS_ANNOUNCEMENT_ITEM_TAG = "group_media_servers.announcement.item"
