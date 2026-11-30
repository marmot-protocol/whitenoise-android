@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerActionRowHeight
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerShortcutTarget
import kotlin.math.roundToInt

/**
 * The composer's agent button for the chat's agents, or null while no agent has a session to show. The returned slot
 * keeps its identity while agents come and go, so the toolbar's bindings stay equal.
 */
@Composable
internal fun rememberAgentComposerSelector(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    activity: ConversationAgentActivity?,
): (@Composable (Modifier) -> Unit)? {
    val agents = rememberAgentSelectorAgents(appState, controller, activity?.knownAgents.orEmpty())
    val current by rememberUpdatedState(agents)
    val slot: @Composable (Modifier) -> Unit =
        remember(appState, controller, activity) {
            { modifier -> AgentComposerSelector(appState, controller, current, { activity?.show() }, modifier) }
        }
    return slot.takeIf { activity != null && agents.isNotEmpty() }
}

/** Binds each agent to its own request sender and the chat's send gate, then draws the button and its menu. */
@Composable
private fun AgentComposerSelector(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    agents: List<AgentSelectorAgent>,
    onDetails: () -> Unit,
    modifier: Modifier,
) {
    val account = controller.conversationAccountRef
    val viewer = controller.conversationAccountIdHex
    val readOnly = !controller.canSendMessages || controller.group.pendingConfirmation
    val progress = rememberAgentRequestProgress(controller)
    val senders = HashMap<String, AgentRequestSender>()
    val entries =
        agents.map { agent ->
            val overview = agent.overview
            val hex = overview.agentPubkeyHex
            key(hex) {
                val sender = rememberAgentRequestSender(overview.session, controller, appState, progress)
                senders[hex] = sender
                AgentSelectorEntry(
                    pubkeyHex = hex,
                    name = appState.displayNameForAccount(account, hex),
                    pictureUrl = appState.contactAvatarSource(hex, accountRef = account),
                    status = overview.status,
                    lab = agentLabForSettings(overview.body.settings),
                    settings =
                        agentSelectorSettings(overview, viewer, readOnly, sender.status == AgentRequestStatus.Idle),
                )
            }
        }
    AgentComposerSelector(
        entries = entries,
        onSet = { entry, setting, value ->
            senders[entry.pubkeyHex]?.send(AgentRequest.Set(setting.id, value, "${setting.label} · $value"))
        },
        onDetails = onDetails,
        modifier = modifier,
    )
}

/**
 * The agent button and its menu. The button shows the first, most urgent, of [entries]; the menu lists them all. A
 * setting row opens that setting's options in place, and choosing one sends it through [onSet] and closes the menu.
 */
@Composable
internal fun AgentComposerSelector(
    entries: List<AgentSelectorEntry>,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shown = entries.firstOrNull() ?: return
    var expanded by remember { mutableStateOf(false) }
    var anchor by remember { mutableStateOf(IntRect.Zero) }
    Box(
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
    ) {
        AgentSelectorButton(shown, expanded, { expanded = !expanded })
        AgentSelectorPopup(
            entries = entries,
            expanded = expanded,
            anchor = { anchor },
            onDismiss = { expanded = false },
            onSet = onSet,
            onDetails = onDetails,
        )
    }
}

/**
 * The collapsed button: the agent's avatar in a 40 dp circle, ringed by a thin progress indicator while it works and
 * marked with a badge while it waits for the viewer. TalkBack reads the agent, its status and what the button opens.
 */
@Composable
internal fun AgentSelectorButton(
    entry: AgentSelectorEntry,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = stringResource(entry.status.selectorDescription, entry.name)
    Box(
        modifier
            .width(ComposerShortcutTarget)
            .height(ComposerActionRowHeight)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = false, radius = AgentButtonSize / 2),
                role = Role.DropdownList,
                onClick = onClick,
            ).semantics { contentDescription = description }
            .testTag(AGENT_SELECTOR_BUTTON_TAG),
        contentAlignment = Alignment.Center,
    ) {
        val openTint = MaterialTheme.colorScheme.onSurface.copy(alpha = OPEN_STATE_ALPHA)
        Box(
            Modifier
                .size(AgentButtonSize)
                .background(if (expanded) openTint else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (entry.status == AgentStatus.Working) {
                CircularProgressIndicator(
                    modifier = Modifier.size(AgentRingSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    strokeWidth = 2.dp,
                    trackColor = MaterialTheme.colorScheme.outlineVariant,
                )
                AgentLabAvatar(entry, AgentRingedAvatarSize)
            } else {
                AgentLabAvatar(entry, AgentAvatarSize)
            }
            if (entry.status == AgentStatus.WaitingForYou) {
                Badge(Modifier.align(Alignment.TopEnd).offset(x = (-2).dp, y = 2.dp))
            }
        }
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

private val AgentStatus.selectorDescription: Int
    get() =
        when (this) {
            AgentStatus.Working -> R.string.agent_selector_description_working
            AgentStatus.WaitingForYou -> R.string.agent_selector_description_waiting_for_you
            AgentStatus.Waiting -> R.string.agent_selector_description_waiting
            AgentStatus.Idle -> R.string.agent_selector_description_ready
        }

internal const val AGENT_SELECTOR_BUTTON_TAG = "composer.agent"
private const val OPEN_STATE_ALPHA = 0.08f
private val AgentButtonSize = 40.dp
private val AgentRingSize = 34.dp
private val AgentRingedAvatarSize = 26.dp
private val AgentAvatarSize = 28.dp
