@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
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
    initialAgentPubkeyHex: String? = null,
) {
    val account = controller.conversationAccountRef
    val canRename = !controller.isDm && controller.canEditGroupSettings
    var selectedHex by remember(overviews.map { it.agentPubkeyHex }, initialAgentPubkeyHex) {
        mutableStateOf(
            overviews
                .firstOrNull { initialAgentPubkeyHex != null && it.agentPubkeyHex.equals(initialAgentPubkeyHex, true) }
                ?.agentPubkeyHex ?: overviews.firstOrNull()?.agentPubkeyHex,
        )
    }
    val shown = visibleAgentOverviews(overviews, selectedHex)
    AgentOverviewLayout(onOpenActivity) {
        if (overviews.size > 1) {
            AgentOverviewSwitcher(
                overviews = overviews,
                selectedHex = shown.firstOrNull()?.agentPubkeyHex,
                nameOf = { appState.displayNameForAccount(account, it) },
                pictureOf = { appState.contactAvatarSource(it, accountRef = account) },
                onSelect = { selectedHex = it },
            )
        }
        shown.forEach { overview ->
            key(overview.agentPubkeyHex) {
                val hex = overview.agentPubkeyHex
                val agentName = appState.displayNameForAccount(account, hex)
                val requests = rememberAgentRequestSender(overview.session, controller, appState)
                AgentOverviewSection(
                    overview = overview,
                    people =
                        AgentOverviewPeople(
                            viewerPubkeyHex = controller.conversationAccountIdHex,
                            agentName = agentName,
                            agentPictureUrl = appState.contactAvatarSource(hex, accountRef = account),
                            nameOf = { appState.displayNameForAccount(account, it) },
                        ),
                    actions =
                        AgentItemActions(
                            agentName = agentName,
                            enabled = !readOnly && overview.sessionCanSend,
                            status = requests.status,
                            onSend = requests::send,
                        ),
                    rename =
                        sessionTitleGroupName(overview.body.title, controller.group.name)
                            ?.takeIf { canRename }
                            ?.let { name ->
                                AgentGroupRename(name, enabled = !readOnly && !controller.mutationInFlight) {
                                    appState.launchMutation {
                                        controller.updateGroupProfile(name, controller.group.description)
                                    }
                                }
                            },
                )
            }
        }
    }
}

private fun visibleAgentOverviews(
    overviews: List<AgentOverview>,
    selectedHex: String?,
): List<AgentOverview> =
    if (overviews.size > 1) {
        listOfNotNull(
            overviews.firstOrNull { it.agentPubkeyHex.equals(selectedHex, ignoreCase = true) }
                ?: overviews.firstOrNull(),
        )
    } else {
        overviews
    }

/** Compact horizontal chip switcher shown in Agent details when several agents share the chat. */
@Composable
internal fun AgentOverviewSwitcher(
    overviews: List<AgentOverview>,
    selectedHex: String?,
    nameOf: (String) -> String,
    pictureOf: (String) -> String?,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset)
                .testTag(AGENT_OVERVIEW_SWITCHER_TAG),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        overviews.forEach { overview ->
            val hex = overview.agentPubkeyHex
            val name = nameOf(hex)
            val entry =
                AgentSelectorEntry(
                    pubkeyHex = hex,
                    name = name,
                    pictureUrl = pictureOf(hex),
                    status = overview.status,
                    lab = agentLabFor(overview.session.harness, overview.body.settings),
                    settings = emptyList(),
                )
            FilterChip(
                selected = hex.equals(selectedHex, ignoreCase = true),
                onClick = { onSelect(hex) },
                label = { EmojiLabel(name, style = MaterialTheme.typography.labelLarge, maxLines = 1) },
                leadingIcon = {
                    AgentLabAvatar(entry, AgentSwitcherAvatarSize, Modifier.size(AgentSwitcherAvatarSize))
                },
            )
        }
    }
}

/**
 * One agent: who it is, what it runs, what it is doing and who may act; then its settings, its actions and its
 * commands. Each setting and action is read-only when the agent does not list the viewer for the right it needs.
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
        AgentSettingsGroup(body.settings, rights, viewer, actions)
        AgentActionsGroup(body.actions, rights.allowsPrompt(viewer) && actions.canSend, actions, rename)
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
 * The New session action and the agent's own actions, enabled only when the viewer may prompt, then naming the group
 * after the session's title when [rename] offers it.
 */
@Composable
private fun AgentActionsGroup(
    ownActions: List<AgentSessionAction>,
    canPrompt: Boolean,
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
                enabled = canPrompt,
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
                    enabled = canPrompt,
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
                pictureUrl = people.agentPictureUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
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

internal const val AGENT_OVERVIEW_SWITCHER_TAG = "agent.overview.switcher"
private val AgentOverviewAvatarSize = 48.dp
private val AgentSwitcherAvatarSize = 18.dp

private const val LEFT_TO_RIGHT_ISOLATE = "\u2066"
private const val POP_DIRECTIONAL_ISOLATE = "\u2069"

/** Matches a one-line settings value row's vertical padding. */
private val AgentCommandPadding = WhiteNoiseSpacing.Related + 4.dp
