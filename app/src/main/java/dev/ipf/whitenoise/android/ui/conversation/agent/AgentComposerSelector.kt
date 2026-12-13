@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerActionRowHeight
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerShortcutTarget
import kotlin.math.roundToInt

/**
 * The composer's agent button for the chat's agents, or null while the chat has no known agent or the viewer has not
 * pinned the Agent shortcut. Known agents keep the slot while their sessions are read, so the toolbar does not shift.
 * The returned slot keeps its identity while agents come and go, so the toolbar's bindings stay equal.
 */
@Composable
internal fun rememberAgentComposerSelector(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    activity: ConversationAgentActivity?,
): ComposerAgentSlot? {
    // Nothing is read while the viewer has removed the Agent shortcut from the toolbar.
    val pinned = ComposerShortcut.Agent in appState.composerToolbarPreference.value.displayedShortcuts
    val known = if (pinned) activity?.knownAgents.orEmpty() else emptyList()
    // Without the button the viewer can neither see nor clear the picked agent, so the pick ends with it.
    if (!pinned && activity?.messageTarget?.agent != null) SideEffect { activity.messageTarget.clear() }
    val agents = rememberAgentSelectorAgents(appState, controller, known)
    val current by rememberUpdatedState(agents)
    val slot: ComposerAgentSlot =
        remember(appState, controller, activity) {
            { modifier, enabled, canActivate ->
                val onDetails: (String?) -> Unit = { pubkey -> activity?.show(pubkey) }
                val target = activity?.messageTarget
                AgentComposerSelector(appState, controller, current, target, onDetails, enabled, canActivate, modifier)
            }
        }
    return slot.takeIf { activity != null && agents.isNotEmpty() }
}

/** Binds each read agent to its own request sender and the chat's send gate, then draws the button and its menu. */
@Composable
@Suppress("LongParameterList") // The chat, its agents and the toolbar slot's own inputs.
private fun AgentComposerSelector(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    agents: List<AgentSelectorSlot>,
    messageTarget: AgentMessageTarget?,
    onDetails: (String?) -> Unit,
    enabled: Boolean,
    canActivate: () -> Boolean,
    modifier: Modifier,
) {
    // Agents in a direct chat hear every message, so only a group chat offers a target.
    val target = messageTarget?.takeIf { !controller.isDirectConversation }
    val (entries, senders) = rememberAgentSelectorEntries(appState, controller, agents)
    AgentComposerSelector(
        entries = entries.map { it.copy(targeted = target?.targets(it.pubkeyHex) == true) },
        onSet = { entry, setting, value ->
            senders[entry.pubkeyHex]?.send(AgentRequest.Set(setting.id, value, "${setting.label} · $value"))
        },
        onDetails = { onDetails(null) },
        onAgentDetails = onDetails,
        onTarget = target?.let { picked -> { picked.toggle(it.pubkeyHex, appState.npubForDisplay(it.pubkeyHex)) } },
        enabled = enabled,
        canActivate = canActivate,
        modifier = modifier,
    )
}

/**
 * The selector entries for this chat's agents and each loaded agent's request sender. Holds each agent's last mark and
 * session for the life of the chat, so a refresh of the same session that names no model keeps the mark.
 */
@Composable
private fun rememberAgentSelectorEntries(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    agents: List<AgentSelectorSlot>,
): Pair<List<AgentSelectorEntry>, Map<String, AgentRequestSender>> {
    val account = controller.conversationAccountRef
    val viewer = controller.conversationAccountIdHex
    val readOnly = !controller.canSendMessages || controller.group.pendingConfirmation
    val progress = rememberAgentRequestProgress(controller)
    val senders = HashMap<String, AgentRequestSender>()
    // A refresh of the same session that names no model keeps the mark it already had, so the button never swaps marks;
    // a different session starts from its own data. Written only once a composition is applied, so a discarded pass
    // cannot leave a mark that never showed.
    val seenMarks = remember(controller) { HashMap<String, SeenAgentMark>() }
    val entries =
        agents.map { slot ->
            val hex = slot.pubkeyHex
            val name = appState.displayNameForAccount(account, hex)
            val nameOf = { key: String -> appState.displayNameForAccount(account, key) }
            val picture = appState.contactAvatarSource(hex, accountRef = account)
            val allowRemoteAvatar = !controller.automaticMediaBlockedFor(hex)
            val overview = slot.agent?.overview
            if (overview == null) {
                AgentSelectorEntry(
                    hex,
                    name,
                    picture,
                    null,
                    if (slot.loading) seenMarks[hex]?.lab else null,
                    emptyList(),
                    slot.loading,
                    allowRemoteAvatarFetch = allowRemoteAvatar,
                )
            } else {
                key(hex) {
                    val sender = rememberAgentRequestSender(overview.session, controller, appState, progress)
                    senders[hex] = sender
                    val idle = sender.status == AgentRequestStatus.Idle
                    val session = overview.session.session
                    val seen = seenMarks[hex]
                    val lab =
                        agentLabAfterRefresh(
                            overview.session.harness,
                            overview.body.settings,
                            previous = seen?.lab,
                            hadPrevious = seen != null && seen.session == session,
                        )
                    // An item that names no session cannot replace the mark a named session will come back to.
                    if (session != null) SideEffect { seenMarks[hex] = SeenAgentMark(session, lab) }
                    AgentSelectorEntry(
                        pubkeyHex = hex,
                        name = name,
                        pictureUrl = picture,
                        status = overview.status,
                        session = overview.session.session,
                        label = overview.body.label,
                        promptHolders = overview.body.rights.promptHolderNames(viewer, nameOf),
                        lab = lab,
                        settings = agentSelectorSettings(overview, viewer, readOnly, idle),
                        allowRemoteAvatarFetch = allowRemoteAvatar,
                    )
                }
            }
        }
    return entries to senders
}

/**
 * The agent button and its menu. With one agent or a targeted agent, the button shows that agent; with several
 * untargeted agents, it shows the shared Agents mark with a count badge so the icon stays steady. A single agent opens
 * directly on its quick controls; several agents open on a compact agent list that slides into any agent's controls.
 */
@Composable
@Suppress("LongParameterList") // The menu's content, its actions and the toolbar slot's inputs.
internal fun AgentComposerSelector(
    entries: List<AgentSelectorEntry>,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    canActivate: () -> Boolean = { true },
    onTarget: ((AgentSelectorEntry) -> Unit)? = null,
    onAgentDetails: (String?) -> Unit = { onDetails() },
) {
    val shown = entries.firstOrNull { it.targeted } ?: entries.firstOrNull() ?: return
    val anyWorking = entries.any { it.status == AgentStatus.Working }
    val waitingEntry =
        entries.firstOrNull { it.status == AgentStatus.WaitingForYou }
            ?: entries.firstOrNull { it.status == AgentStatus.Waiting }
    var expanded by remember { mutableStateOf(false) }
    var order by remember { mutableStateOf(emptyList<String>()) }
    var anchor by remember { mutableStateOf(IntRect.Zero) }
    SideEffect { if (!enabled) expanded = false }
    Box {
        AgentSelectorButton(
            entry = shown,
            expanded = expanded,
            enabled = enabled,
            agentCount = entries.size,
            anyWorking = anyWorking,
            waitingEntry = waitingEntry,
            onClick = {
                if (expanded) {
                    expanded = false
                } else if (canActivate()) {
                    order = entries.map { it.pubkeyHex }
                    expanded = true
                }
            },
            modifier =
                modifier.onGloballyPositioned { coordinates ->
                    val position = coordinates.positionInWindow()
                    anchor =
                        IntRect(
                            position.x.roundToInt(),
                            position.y.roundToInt(),
                            position.x.roundToInt() + coordinates.size.width,
                            position.y.roundToInt() + coordinates.size.height,
                        )
                },
        )
        AgentSelectorPopup(
            entries = entries.inMenuOrder(order),
            expanded = expanded,
            anchor = { anchor },
            onDismiss = { expanded = false },
            onSet = onSet,
            onDetails = onAgentDetails,
            onTarget = onTarget,
        )
    }
}

/**
 * The collapsed button: a single agent (or targeted group agent) shows its lab/contact avatar, breathing calmly while
 * working and carrying at most one corner badge (@ when targeted). Several untargeted agents show the neutral Agents
 * icon with a subtle count badge so the button never morphs between agents.
 */
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorButton(
    entry: AgentSelectorEntry,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    agentCount: Int = 1,
    anyWorking: Boolean = entry.status == AgentStatus.Working,
    waitingEntry: AgentSelectorEntry? =
        entry.takeIf { it.status == AgentStatus.WaitingForYou || it.status == AgentStatus.Waiting },
) {
    val multiUntargeted = agentCount > 1 && !entry.targeted
    val description = agentSelectorDescription(entry, agentCount, multiUntargeted, waitingEntry)
    val press = remember { MutableInteractionSource() }
    Box(
        modifier
            .defaultMinSize(minWidth = ComposerShortcutTarget, minHeight = ComposerActionRowHeight)
            .shapedTouchTarget(press, onClick, enabled = enabled, role = Role.DropdownList)
            .semantics { contentDescription = description }
            .testTag(AGENT_SELECTOR_BUTTON_TAG),
        contentAlignment = Alignment.Center,
    ) {
        val openTint = MaterialTheme.colorScheme.onSurface.copy(alpha = OPEN_STATE_ALPHA)
        Box(
            Modifier.layout { measurable, constraints ->
                val side =
                    minOf(AgentButtonSize.roundToPx(), constraints.maxWidth, constraints.maxHeight)
                        .coerceAtLeast(0)
                val placeable = measurable.measure(Constraints.fixed(side, side))
                layout(side, side) { placeable.placeRelative(0, 0) }
            },
        ) {
            Box(
                Modifier
                    .matchParentSize()
                    .shapedPressFeedback(press, CircleShape)
                    .background(if (expanded) openTint else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                val breathing = if (multiUntargeted) anyWorking else entry.status == AgentStatus.Working
                // Each shown agent breathes from its own state; a newly targeted idle agent inherits no breath.
                val pulse =
                    key(if (multiUntargeted) MULTI_AGENT_BREATH_KEY else entry.pubkeyHex) {
                        rememberAgentBreath(breathing)
                    }
                val alphaModifier = Modifier.graphicsLayer { alpha = pulse.value }
                if (multiUntargeted) {
                    MultiAgentDisc(AgentAvatarSize, alphaModifier)
                } else {
                    AgentLabAvatar(entry, AgentAvatarSize, alphaModifier)
                }
            }
            when {
                entry.targeted -> AgentTargetBadge(Modifier.align(Alignment.BottomEnd))
                multiUntargeted -> AgentCountBadge(agentCount, Modifier.align(Alignment.BottomEnd))
            }
        }
    }
}

/** Builds the collapsed button's TalkBack label, preserving waiting-agent cues across untargeted multi-agent slots. */
@Composable
private fun agentSelectorDescription(
    entry: AgentSelectorEntry,
    agentCount: Int,
    multiUntargeted: Boolean,
    waitingEntry: AgentSelectorEntry?,
): String =
    if (multiUntargeted) {
        when (waitingEntry?.status) {
            AgentStatus.WaitingForYou ->
                stringResource(
                    R.string.agent_selector_description_several_waiting_for_you,
                    agentCount,
                    waitingEntry.name,
                )
            AgentStatus.Waiting ->
                stringResource(
                    R.string.agent_selector_description_several_waiting,
                    agentCount,
                    waitingEntry.name,
                )
            else -> stringResource(R.string.agent_selector_description_several, agentCount)
        }
    } else {
        val status = stringResource(entry.status.selectorDescription, entry.name)
        if (entry.targeted) {
            stringResource(R.string.agent_selector_description_with_target, status, entry.name)
        } else {
            status
        }
    }

/** Neutral Agents glyph on the shared 28 dp circle when several untargeted agents share the chat. */
@Composable
private fun MultiAgentDisc(
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.size(size).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(R.drawable.ic_ai_agents),
            contentDescription = null,
            modifier = Modifier.size(MultiAgentIconSize),
            tint = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Compact count pill on the button's corner when several untargeted agents share the chat. */
@Composable
private fun AgentCountBadge(
    count: Int,
    modifier: Modifier,
) {
    val label = if (count > MAX_AGENT_COUNT_BADGE) "$MAX_AGENT_COUNT_BADGE+" else count.toString()
    Badge(
        modifier
            .border(1.dp, MaterialTheme.colorScheme.surfaceContainerLow, CircleShape)
            .testTag(AGENT_SELECTOR_COUNT_BADGE_TAG),
        containerColor = MaterialTheme.colorScheme.onSurfaceVariant,
        contentColor = MaterialTheme.colorScheme.surface,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

/** The header's status line in the menu. */
internal val AgentStatus.selectorLabel: Int
    get() =
        when (this) {
            AgentStatus.Working -> R.string.agent_turn_working
            AgentStatus.WaitingForYou -> R.string.agent_status_waiting_for_you
            AgentStatus.Waiting -> R.string.agent_status_waiting
            AgentStatus.Idle -> R.string.agent_selector_ready
        }

/** The button's TalkBack label; an agent whose status is not known yet is named without one. */
private val AgentStatus?.selectorDescription: Int
    get() =
        when (this) {
            AgentStatus.Working -> R.string.agent_selector_description_working
            AgentStatus.WaitingForYou -> R.string.agent_selector_description_waiting_for_you
            AgentStatus.Waiting -> R.string.agent_selector_description_waiting
            AgentStatus.Idle -> R.string.agent_selector_description_ready
            null -> R.string.agent_selector_description_unknown
        }

/** The mark an agent's button last showed and the session it showed it for. */
private data class SeenAgentMark(
    val session: String,
    val lab: AgentLab?,
)

internal const val AGENT_SELECTOR_BUTTON_TAG = "composer.agent"

private const val MULTI_AGENT_BREATH_KEY = "multi"
private const val OPEN_STATE_ALPHA = 0.08f
private val AgentButtonSize = 40.dp
private val AgentAvatarSize = 28.dp

/** The small @ on the button's corner while the viewer's messages go to the shown agent. */
@Composable
private fun AgentTargetBadge(modifier: Modifier) {
    Badge(
        modifier.size(AgentTargetBadgeSize).testTag(AGENT_SELECTOR_TARGET_BADGE_TAG),
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Icon(painterResource(R.drawable.ic_alternate_email), null, Modifier.size(AgentTargetIconSize))
    }
}

internal const val AGENT_SELECTOR_TARGET_BADGE_TAG = "composer.agent.target"
internal const val AGENT_SELECTOR_COUNT_BADGE_TAG = "composer.agent.count"
private val AgentTargetBadgeSize = 16.dp
private val AgentTargetIconSize = 12.dp
private val MultiAgentIconSize = 16.dp
private const val MAX_AGENT_COUNT_BADGE = 9
