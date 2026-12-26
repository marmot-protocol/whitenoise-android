@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionAction
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.conversation.messages.conversationSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.conversation.messages.senderAvatarPictureUrl
import dev.ipf.whitenoise.android.ui.group.canEditGroupSettings
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsValue
import dev.ipf.whitenoise.android.ui.settings.agentHarnessName
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The sheet's first view: one section per agent, then the Activity row that opens the log. The column scrolls on its
 * own within the same share of the window the log uses.
 */
@Composable
internal fun AgentOverviewLayout(
    onOpenActivity: () -> Unit,
    sections: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = LocalWindowInfo.current.containerDpSize.height * SHEET_LIST_HEIGHT_SHARE)
            .fadingVerticalScroll()
            .padding(bottom = WhiteNoiseSpacing.Section),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section),
    ) {
        sections()
        SettingsGroup {
            row("activity") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.agent_overview_activity),
                    onClick = onOpenActivity,
                    leading = { SettingsLeadingIcon(R.drawable.ic_history) },
                )
            }
        }
    }
}

/** Every agent's section in the chat's account; several agents share a top chip switcher instead of stacking. */
@Composable
@Suppress("LongParameterList")
internal fun AgentOverviews(
    overviews: List<AgentOverview>,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
    onOpenActivity: () -> Unit,
    selectedAgentHex: String? = null,
    onSelectAgent: (String) -> Unit = {},
    displayedAgentHex: String? = null,
    onDisplayedAgent: (String?) -> Unit = {},
    pinned: Boolean = false,
    onRetry: () -> Unit = {},
) {
    val account = controller.conversationAccountRef
    val canRename = !controller.isDm && controller.canEditGroupSettings
    val selection = resolveAgentOverviewSelection(overviews, selectedAgentHex, displayedAgentHex, pinned)
    val unavailableHex = (selection as? AgentOverviewSelection.Unavailable)?.agentPubkeyHex
    if (selection is AgentOverviewSelection.Overview) {
        val displayedHex = selection.agentPubkeyHex
        if (!displayedHex.equals(selectedAgentHex, ignoreCase = true)) SideEffect { onSelectAgent(displayedHex) }
        if (!displayedHex.equals(displayedAgentHex, ignoreCase = true)) SideEffect { onDisplayedAgent(displayedHex) }
    } else if (displayedAgentHex != null) {
        SideEffect { onDisplayedAgent(null) }
    }
    AgentOverviewLayout(onOpenActivity) {
        val nameOf: (String) -> String = { appState.displayNameForAccount(account, it) }
        val pictureOf: (String) -> String? = { conversationSenderAvatarUrl(it, controller, appState) }
        val allowFetchOf: (String) -> Boolean = { !controller.automaticMediaBlockedFor(it) }
        val storedPictures =
            rememberAgentAvatarPictures(overviews, unavailableHex, controller, appState, AgentOverviewAvatarSize)
        if (overviews.size > 1 || (unavailableHex != null && overviews.isNotEmpty())) {
            val hex = selection?.agentPubkeyHex
            AgentOverviewSwitcher(overviews, hex, nameOf, pictureOf, onSelectAgent, unavailableHex, allowFetchOf) {
                storedPictures[it]
            }
        }
        val selectedAvatar = selection?.agentPubkeyHex?.let(storedPictures::get)
        when (selection) {
            is AgentOverviewSelection.Overview -> {
                val overview = selection.overview
                key(overview.agentPubkeyHex) {
                    val hex = overview.agentPubkeyHex
                    val agentName = nameOf(hex)
                    val requests = rememberAgentRequestSender(overview.session, controller, appState)
                    val viewer = controller.conversationAccountIdHex
                    val picture = pictureOf(hex)
                    val allowFetch = allowFetchOf(hex)
                    val people = AgentOverviewPeople(viewer, agentName, picture, allowFetch, selectedAvatar, nameOf)
                    val actions =
                        AgentItemActions(
                            agentName = agentName,
                            enabled =
                                !readOnly &&
                                    !controller.agentTimeline.sessionReads.mayHideRunningSession(overview.session),
                            status = requests.status,
                            onSend = requests::send,
                            noResponse = requests.noResponse,
                        )
                    val rename = groupRenameFor(overview, controller, appState, canRename, readOnly)
                    AgentOverviewSection(overview, people, actions, rename)
                }
            }
            is AgentOverviewSelection.Unavailable -> {
                val hex = selection.agentPubkeyHex
                val picture = pictureOf(hex)
                val allowFetch = allowFetchOf(hex)
                AgentOverviewUnavailableSection(hex, nameOf(hex), picture, allowFetch, selectedAvatar, onRetry)
            }
            null -> Unit
        }
    }
}

private fun groupRenameFor(
    overview: AgentOverview,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    canRename: Boolean,
    readOnly: Boolean,
): AgentGroupRename? =
    sessionTitleGroupName(overview.body.title, controller.group.name)
        ?.takeIf { canRename }
        ?.let { name ->
            AgentGroupRename(name, enabled = !readOnly && !controller.mutationInFlight) {
                appState.launchMutation {
                    controller.updateGroupProfile(name, controller.group.description)
                }
            }
        }

/**
 * Shown when an agent's More settings opened the overview for an agent that has no active session item, or that left.
 * [onRetry] reads the chat's agents again; the switcher above and the sheet's Close are the other ways out.
 */
@Composable
internal fun AgentOverviewUnavailableSection(
    agentPubkeyHex: String,
    agentName: String,
    agentPictureUrl: String?,
    allowRemoteAvatarFetch: Boolean = true,
    agentPicture: ImageBitmap? = null,
    onRetry: (() -> Unit)? = null,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            Avatar(
                title = agentName,
                seed = agentPubkeyHex,
                size = AgentOverviewAvatarSize,
                pictureUrl = senderAvatarPictureUrl(agentPictureUrl, agentPicture),
                picture = agentPicture,
                pictureDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteFetch = allowRemoteAvatarFetch,
            )
            Column(Modifier.weight(1f)) {
                EmojiLabel(text = agentName, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.agent_overview_no_session_status),
                    style = MaterialTheme.typography.labelLarge,
                    color = muted,
                )
            }
        }
        Text(
            stringResource(R.string.agent_overview_no_session_message),
            style = MaterialTheme.typography.bodyMedium,
            color = muted,
        )
        onRetry?.let { retry ->
            WhiteNoiseOutlinedButton(onClick = retry, modifier = Modifier.testTag(AGENT_OVERVIEW_RETRY_TAG)) {
                Text(stringResource(R.string.retry))
            }
        }
    }
}

internal const val AGENT_OVERVIEW_RETRY_TAG = "agent.overview.retry"

/**
 * One agent: who it is, what it runs, what it is doing and who may act; then its settings, its actions and its
 * commands. Each setting and action is read-only when the agent does not list the viewer for the right it needs; own
 * actions also need an open named session, while settings and New session act on the current session item whatever its
 * state (D-175, D-190).
 */
@Composable
internal fun AgentOverviewSection(
    overview: AgentOverview,
    people: AgentOverviewPeople,
    actions: AgentItemActions,
    rename: AgentGroupRename? = null,
) {
    val body = overview.body
    val rights = body.rights
    val viewer = people.viewerPubkeyHex
    Column(Modifier.fillMaxWidth()) {
        AgentOverviewHeader(overview, people)
        Column(
            Modifier.padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            AgentRequestStatusLabel(actions)
            overview.refusal?.let { AgentActivityLine(it) }
        }
        val sessionActions = actions.copy(enabled = actions.enabled && overview.sessionCanSend)
        AgentSettingsGroup(body.settings, rights, viewer, actions)
        AgentActionsGroup(
            ownActions = body.actions,
            canStartSession = rights.allowsPrompt(viewer) && actions.canSend,
            canRunOwnActions = rights.allowsPrompt(viewer) && sessionActions.canSend,
            actions = actions,
            rename = rename,
        )
        if (body.commands.isNotEmpty()) {
            SettingsSection(stringResource(R.string.agent_overview_commands))
            SettingsGroup {
                body.commands.forEach { command ->
                    row("command:${command.name}") { context -> AgentCommandRow(context, command) }
                }
            }
        }
    }
}

/** The session's settings, each read-only when the agent does not list the viewer for the right it needs. */
@Composable
private fun AgentSettingsGroup(
    settings: List<AgentSessionSetting>,
    rights: AgentSessionRights?,
    viewer: String?,
    actions: AgentItemActions,
) {
    if (settings.isEmpty()) return
    SettingsSection(stringResource(R.string.settings))
    SettingsGroup {
        settings.forEach { setting ->
            row("setting:${setting.id}") { context ->
                SettingsGroupPanel(context) {
                    Column(Modifier.padding(horizontal = WhiteNoiseSpacing.Related)) {
                        val allowed = actions.enabled && rights.allowsChange(setting, viewer)
                        AgentSessionSettingControl(setting, actions.copy(enabled = allowed))
                    }
                }
            }
        }
    }
}

/**
 * The New session action, enabled with [canStartSession], and the agent's own actions, enabled with
 * [canRunOwnActions], then naming the group after the session's title when [rename] offers it.
 */
@Composable
private fun AgentActionsGroup(
    ownActions: List<AgentSessionAction>,
    canStartSession: Boolean,
    canRunOwnActions: Boolean,
    actions: AgentItemActions,
    rename: AgentGroupRename?,
) {
    SettingsSection(stringResource(R.string.actions))
    SettingsGroup {
        row("new_session") { context ->
            val newSession = stringResource(R.string.agent_session_new)
            SettingsAction(
                context = context,
                title = newSession,
                enabled = canStartSession,
                onClick = { actions.onSend(AgentRequest.NewSession(newSession)) },
                leading = null,
            )
        }
        ownActions.forEach { action ->
            row("action:${action.id}") { context ->
                SettingsAction(
                    context = context,
                    title = action.label,
                    subtitle = action.description,
                    enabled = canRunOwnActions,
                    onClick = { actions.onSend(AgentRequest.Own(action.id, action.label)) },
                    leading = null,
                )
            }
        }
        if (rename != null) {
            row("group_name") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.agent_session_title_as_group_name),
                    subtitle = rename.name,
                    enabled = rename.enabled,
                    onClick = rename.onRename,
                    leading = null,
                )
            }
        }
    }
}

/** The agent's avatar and name, then its harness and version, its status, the session's title and its rights. */
@Composable
private fun AgentOverviewHeader(
    overview: AgentOverview,
    people: AgentOverviewPeople,
) {
    val body = overview.body
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val rightsStyle = MaterialTheme.typography.bodySmall
    Column(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            Avatar(
                title = people.agentName,
                seed = overview.agentPubkeyHex,
                size = AgentOverviewAvatarSize,
                pictureUrl = senderAvatarPictureUrl(people.agentPictureUrl, people.agentPicture),
                picture = people.agentPicture,
                pictureDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteFetch = people.allowRemoteAvatarFetch,
            )
            Column(Modifier.weight(1f)) {
                EmojiLabel(text = people.agentName, style = MaterialTheme.typography.titleMedium)
                harnessLabel(overview.session.harness, body.harnessVersion, body.label)?.let { harness ->
                    Text(harness, style = MaterialTheme.typography.bodyMedium, color = muted)
                }
                Text(stringResource(overview.status.label), style = MaterialTheme.typography.labelLarge)
            }
        }
        body.title?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
        body.rights?.let { rights ->
            Column {
                val prompt = rightHolders(rights.prompt, people)
                val approve = rightHolders(rights.approve, people)
                Text(stringResource(R.string.agent_rights_prompt, prompt), style = rightsStyle, color = muted)
                Text(stringResource(R.string.agent_rights_approve, approve), style = rightsStyle, color = muted)
            }
        }
    }
}

@Composable
private fun rightHolders(
    holders: AgentRightHolders,
    people: AgentOverviewPeople,
): String =
    rightHoldersLabel(
        holders = holders,
        viewerPubkeyHex = people.viewerPubkeyHex,
        everyone = stringResource(R.string.agent_rights_everyone),
        you = stringResource(R.string.you),
        nobody = stringResource(R.string.agent_rights_nobody),
        nameOf = people.nameOf,
    )

/** The harness's display name when the app knows it, or the agent's own id, followed by the version it reports. */
private fun harnessLabel(
    harness: String,
    version: String?,
    label: String? = null,
): String? {
    val name = agentHarnessName(harness) ?: harness.takeIf { it.isNotBlank() }
    val harness = listOfNotNull(name, version).joinToString(" ")
    return listOfNotNull(harness.takeIf { it.isNotEmpty() }, label).joinToString(" · ").takeIf { it.isNotEmpty() }
}

/** A slash command by name and hint, with its description beneath when the agent gives one. */
@Composable
private fun AgentCommandRow(
    context: SettingsRowContext,
    command: AgentSessionCommand,
) {
    // Commands are typed left to right, so they keep that order in a right-to-left layout, as in the composer.
    val title =
        listOf("/${command.name}", command.hint)
            .filter { it.isNotBlank() }
            .joinToString(" ", prefix = LEFT_TO_RIGHT_ISOLATE, postfix = POP_DIRECTIONAL_ISOLATE)
    val description = command.description
    if (description != null) {
        SettingsValue(context, title = title, value = description, leading = null)
    } else {
        SettingsGroupPanel(context) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.FormField, vertical = AgentCommandPadding),
            )
        }
    }
}

private val AgentStatus.label: Int
    get() =
        when (this) {
            AgentStatus.Working -> R.string.agent_turn_working
            AgentStatus.WaitingForYou -> R.string.agent_status_waiting_for_you
            AgentStatus.Waiting -> R.string.agent_status_waiting
            AgentStatus.Idle -> R.string.agent_status_idle
        }

private val AgentOverviewAvatarSize = 48.dp

private const val LEFT_TO_RIGHT_ISOLATE = "\u2066"
private const val POP_DIRECTIONAL_ISOLATE = "\u2069"

/** Matches a one-line settings value row's vertical padding. */
private val AgentCommandPadding = WhiteNoiseSpacing.Related + 4.dp
