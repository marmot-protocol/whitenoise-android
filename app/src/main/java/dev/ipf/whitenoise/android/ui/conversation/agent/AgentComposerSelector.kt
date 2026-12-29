@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentShortcutPinned
import dev.ipf.whitenoise.android.state.canSendAgentControl
import dev.ipf.whitenoise.android.state.eligibleControllerTargetHex
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerActionRowHeight
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerShortcutTarget
import dev.ipf.whitenoise.android.ui.conversation.messages.conversationSenderAvatarUrl
import kotlin.math.roundToInt

/** Keeps the toolbar slot's identity while its live agents change. */
@Composable
internal fun rememberAgentComposerSelector(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    activity: ConversationAgentActivity?,
    agents: List<AgentSelectorSlot>,
): ComposerAgentSlot? {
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
    val target = messageTarget?.takeIf { !controller.isDirectConversation && controller.editingMessageId == null }
    val (entries, senders) = rememberAgentSelectorEntries(appState, controller, agents)
    val account = controller.conversationAccountRef
    val group = controller.group.groupIdHex
    val pinned = appState.agentShortcutPinned(account, group)
    val currentTarget = eligibleControllerTargetHex(controller, pinned, target?.pubkeyHex)
    AgentComposerSelector(
        entries = entries.map { it.copy(targeted = currentTarget.equals(it.pubkeyHex, ignoreCase = true)) },
        onSet = { entry, setting, value ->
            senders[entry.pubkeyHex]?.send(AgentRequest.Set(setting.id, value, setting.requestSummary(value)))
        },
        onDetails = { onDetails(null) },
        onAgentDetails = onDetails,
        onTarget =
            target?.let { picked ->
                { entry ->
                    if (appState.activeAccountRef == account &&
                        appState.agentShortcutPinned(account, group) &&
                        eligibleControllerTargetHex(controller, pinned = true, storedHex = entry.pubkeyHex) != null
                    ) {
                        picked.toggle(entry.pubkeyHex)
                    }
                }
            },
        enabled = enabled,
        canActivate = canActivate,
        modifier = modifier,
    )
}

/**
 * The selector entries for this chat's agents and each loaded agent's request sender. Holds each agent's last mark,
 * model and session for the life of the chat, so a refresh of the same session that names no model keeps both. Before
 * an agent's first read lands, they come from its session row in the loaded window when there is one.
 */
@Composable
internal fun rememberAgentSelectorEntries(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    agents: List<AgentSelectorSlot>,
): Pair<List<AgentSelectorEntry>, Map<String, AgentRequestSender>> {
    val account = controller.conversationAccountRef
    val viewer = controller.conversationAccountIdHex
    val readOnly = !controller.canSendAgentControl || controller.group.pendingConfirmation
    val progress = rememberAgentRequestProgress(controller)
    val senders = HashMap<String, AgentRequestSender>()
    // What agentMarkFor keeps for a refresh that names no model. Written only once a composition is applied, so a
    // discarded pass cannot leave a mark that never showed.
    val seenMarks = remember(controller) { HashMap<String, SeenAgentMark>() }
    // Until an agent has shown a mark, its latest session row in the loaded window gives one before its read lands.
    val windowMarks = rememberWindowAgentMarks(controller, agents, seenMarks)
    val nameOf = { hex: String -> appState.displayNameForAccount(account, hex) }
    val entries =
        agents.map { slot ->
            val hex = slot.pubkeyHex
            val picture = rememberAgentAvatarPicture(hex, controller, appState, AgentHeaderAvatarSize)
            val allowRemoteAvatar = !controller.remotePictureBlockedFor(hex)
            val overview = slot.agent?.overview
            val seen = seenMarks[hex] ?: windowMarks[hex]
            if (overview == null) {
                val shown = seen.takeIf { slot.loading }
                AgentSelectorEntry(
                    hex,
                    nameOf(hex),
                    conversationSenderAvatarUrl(hex, controller, appState),
                    null,
                    shown?.lab,
                    emptyList(),
                    slot.loading,
                    allowRemoteAvatarFetch = allowRemoteAvatar,
                    picture = picture,
                    knownModel = shown?.modelLabel,
                    knownModelId = shown?.modelId,
                )
            } else {
                key(hex) {
                    val sender = rememberAgentRequestSender(overview.session, controller, appState, progress)
                    senders[hex] = sender
                    val idle = sender.status == AgentRequestStatus.Idle
                    val session = overview.session.session
                    val readPending = controller.agentTimeline.sessionReads.mayHideRunningSession(overview.session)
                    val mark = agentMarkFor(session, overview.session.harness, overview.body.settings, seen)
                    // An item that names no session cannot replace the mark a named session will come back to.
                    if (session != null) SideEffect { seenMarks[hex] = mark }
                    AgentSelectorEntry(
                        pubkeyHex = hex,
                        name = nameOf(hex),
                        pictureUrl = conversationSenderAvatarUrl(hex, controller, appState),
                        status = overview.status,
                        session = session,
                        label = overview.body.label,
                        promptHolders = overview.body.rights.promptHolderNames(viewer, nameOf),
                        lab = mark.lab,
                        settings = agentSelectorSettings(overview, viewer, readOnly, idle && !readPending),
                        allowRemoteAvatarFetch = allowRemoteAvatar,
                        picture = picture,
                        knownModel = mark.modelLabel,
                        knownModelId = mark.modelId,
                    )
                }
            }
        }
    return entries.withStops(controller, appState) to senders
}

/**
 * The composer shows the mention target before any working agent. The menu shows one agent's quick controls or
 * a list with a mention toggle and settings entry for each agent.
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
    if (entries.isEmpty()) return
    val face = rememberAgentButtonFace(entries, LocalComposerAgentMention.current)
    val waitingEntry =
        entries.firstOrNull { it.status == AgentStatus.WaitingForYou }
            ?: entries.firstOrNull { it.status == AgentStatus.Waiting }
    var expanded by remember { mutableStateOf(false) }
    var order by remember { mutableStateOf(emptyList<String>()) }
    var anchor by remember { mutableStateOf(IntRect.Zero) }
    val listed = entries.inMenuOrder(order)
    // An agent that left would let the other rows slide under the finger, so the menu closes instead.
    val open = expanded && enabled && listed.size == order.size
    SideEffect { if (!open) expanded = false }
    Box {
        AgentSelectorButton(
            face = face,
            expanded = expanded,
            enabled = enabled,
            agentCount = entries.size,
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
            entries = listed,
            expanded = open,
            anchor = { anchor },
            onDismiss = { expanded = false },
            onSet = onSet,
            onDetails = onAgentDetails,
            onTarget = onTarget,
        )
    }
}

/**
 * The @ badge marks the agents the next message addresses. Several idle, unaddressed agents share the neutral
 * Agents mark.
 */
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorButton(
    face: AgentButtonFace,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    agentCount: Int = 1,
    waitingEntry: AgentSelectorEntry? =
        face.shown?.takeIf { it.status == AgentStatus.WaitingForYou || it.status == AgentStatus.Waiting },
) {
    val description = agentSelectorDescription(face, agentCount, waitingEntry)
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
            contentAlignment = Alignment.Center,
        ) {
            // Only the highlight is clipped round, so the @ badge in the face's corner stays whole.
            Box(
                Modifier
                    .matchParentSize()
                    .shapedPressFeedback(press, CircleShape)
                    .background(if (expanded) openTint else Color.Transparent),
            )
            if (face.shown == null) MultiAgentDisc(AgentAvatarSize) else AgentFaceMarks(face)
        }
    }
}

/**
 * Builds the collapsed button's TalkBack label: the shown agent and its status, any other working agents by name, an
 * agent waiting on someone, and the agents the next message addresses. Several idle unaddressed agents are counted.
 */
@Composable
private fun agentSelectorDescription(
    face: AgentButtonFace,
    agentCount: Int,
    waitingEntry: AgentSelectorEntry?,
): String {
    val shown = face.shown ?: return severalAgentsDescription(agentCount, waitingEntry)
    var description = stringResource(shown.status.selectorDescription, shown.name)
    if (face.alsoWorking.isNotEmpty()) {
        val others = listNames(face.alsoWorking.map { it.name })
        description = stringResource(R.string.agent_selector_description_also_working, description, others)
    }
    if (waitingEntry != null && waitingEntry.pubkeyHex != shown.pubkeyHex) {
        val waiting =
            if (waitingEntry.status == AgentStatus.WaitingForYou) {
                R.string.agent_selector_description_other_waiting_for_you
            } else {
                R.string.agent_selector_description_other_waiting
            }
        description = stringResource(waiting, description, waitingEntry.name)
    }
    return if (face.targets.isEmpty()) {
        description
    } else {
        val addressed = listNames(face.targets.map { it.name })
        stringResource(R.string.agent_selector_description_with_target, description, addressed)
    }
}

/** The neutral button's label, naming an agent that waits on someone. */
@Composable
private fun severalAgentsDescription(
    agentCount: Int,
    waitingEntry: AgentSelectorEntry?,
): String =
    when (waitingEntry?.status) {
        AgentStatus.WaitingForYou ->
            stringResource(R.string.agent_selector_description_several_waiting_for_you, agentCount, waitingEntry.name)
        AgentStatus.Waiting ->
            stringResource(R.string.agent_selector_description_several_waiting, agentCount, waitingEntry.name)
        else -> stringResource(R.string.agent_selector_description_several, agentCount)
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

internal const val AGENT_SELECTOR_BUTTON_TAG = "composer.agent"

private const val OPEN_STATE_ALPHA = 0.08f
private val AgentButtonSize = 40.dp
private val AgentAvatarSize = 28.dp

private val MultiAgentIconSize = 16.dp
