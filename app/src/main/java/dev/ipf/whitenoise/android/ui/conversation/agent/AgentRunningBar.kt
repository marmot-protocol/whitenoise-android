@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.SubagentBarState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isUsableAgentItem
import dev.ipf.whitenoise.android.ui.common.rememberEqualInstance
import dev.ipf.whitenoise.android.ui.conversation.rememberTimelineDerived
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Approvals and questions still waiting for an answer, oldest first, from items in timeline order. */
internal fun agentWaitingItems(items: List<AgentItem>): List<AgentItem> =
    items.filter { item ->
        item.state == AgentItemState.Waiting &&
            (item.body is AgentItemBody.Approval || item.body is AgentItemBody.Question)
    }

/**
 * The waiting approvals and questions the viewer may answer, from the rows MDK has loaded into the timeline (a
 * bounded window, thread rows included), not the whole chat. Rights come from each agent's newest session across
 * the loaded rows and MDK's read. Nothing shows before the initial read ends or for an agent without a session.
 */
@Composable
internal fun rememberAgentWaitingItems(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): List<AgentItem> {
    val blocks = appState.runtimeMirrors.blocks
    val rawWaiting = rememberTimelineDerived(controller) { it.waitingAgentItems() }
    val account = controller.conversationAccountRef
    val waiting = rawWaiting.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val group = controller.group.groupIdHex
    val agents = remember(waiting) { waiting.map { it.agentPubkeyHex }.distinctBy { it.lowercase() } }
    // A new session version can change rights while the waiting rows stay the same; its loaded row changes then.
    val loadedSessions = rememberTimelineDerived(controller, agents) { it.loadedSessionItems(agents) }
    // A failed read keeps the sessions last read and is retried; another chat starts without them. A first read that
    // fails still lets the loaded sessions count.
    val sessions by key(controller) {
        produceState<List<AgentItem>?>(null, waiting, loadedSessions, account, group) {
            value =
                if (waiting.isEmpty() || account == null) {
                    emptyList()
                } else {
                    readUntilSuccess(onFailure = { if (value == null) value = emptyList() }) {
                        appState.readAgentSessions(account, group, agents)
                    }.sessions
                }
        }
    }
    val viewer = controller.conversationAccountIdHex
    // A member change can make a secret question answerable here or not, so the roster is a key too.
    val members = controller.members
    val membersVerified = controller.membersVerified
    // Loaded rows can already contain a session that the last native read missed.
    val items =
        remember(waiting, sessions, loadedSessions, members, membersVerified) {
            sessions
                ?.let { read ->
                    agentWaitingForViewer(waiting, loadedSessions + read, viewer) { agent ->
                        secretAnswersAllowed(membersVerified, members, agent)
                    }
                }.orEmpty()
        }
    // A session read or roster change re-derives the rows; equal items keep their instance so the bar skips.
    return rememberEqualInstance(items)
}

/**
 * The waiting [items] the viewer can answer from their cards: the agent's latest session in [sessions] lets
 * [viewerPubkeyHex] approve or answer, and a question takes an answer here, so neither one answered by chat message nor
 * a secret one where [secretAnswers] refuses its agent, matching [AgentQuestionCard]. MDK timeline order selects the
 * newest session, and its highest version supplies the rights. An agent without a session here has not stated rights,
 * so its items stay out.
 */
internal fun agentWaitingForViewer(
    items: List<AgentItem>,
    sessions: List<AgentItem>,
    viewerPubkeyHex: String?,
    secretAnswers: (agentPubkeyHex: String) -> Boolean,
): List<AgentItem> =
    agentWaitingItems(items).filter { item ->
        val agentSessions = sessions.filter { it.agentPubkeyHex.equals(item.agentPubkeyHex, ignoreCase = true) }
        val latestSessionId = agentSessions.maxWithOrNull(sessionTimelineOrder)?.itemId
        val session = agentSessions.filter { it.itemId == latestSessionId }.maxByOrNull { it.version }
        val rights = (session?.body as? AgentItemBody.Session ?: return@filter false).rights
        when (val body = item.body) {
            is AgentItemBody.Question ->
                rights.allowsPrompt(viewerPubkeyHex) &&
                    !body.answerViaMessage &&
                    (body.questions.none { it.secret } || secretAnswers(item.agentPubkeyHex))
            else -> rights.allowsApprove(viewerPubkeyHex)
        }
    }

private val sessionTimelineOrder =
    compareBy<AgentItem> { it.timelineAt }.thenBy { it.rowId }

/** The usable session items of [agents] among these timeline rows, which change when a session gets a new version. */
private fun List<TimelineMessage>.loadedSessionItems(agents: List<String>): List<AgentItem> =
    mapNotNull { row ->
        val projected = row.projected
        val usable =
            projected?.isUsableAgentItem("session") == true &&
                agents.any { it.equals(row.record.sender, ignoreCase = true) }
        if (usable) AgentItemReader.read(row.record, projected) else null
    }

/** The usable approval and question rows among these timeline rows, read as items and kept if still waiting. */
private fun List<TimelineMessage>.waitingAgentItems(): List<AgentItem> =
    mapNotNull { row ->
        val projected = row.projected
        val usable =
            projected?.isUsableAgentItem("approval") == true || projected?.isUsableAgentItem("question") == true
        if (usable) AgentItemReader.read(row.record, projected) else null
    }.let(::agentWaitingItems)

/** Most rows the bar stacks above the composer; the rest stay reachable from the activity sheet. */
private const val RUNNING_BAR_MAX_TURNS = 3

/** What the Review row says: how many requests wait and, for one, who asked and what. */
@Immutable
internal data class AgentNeedsYou(
    val count: Int,
    val agentName: String,
    val subtitle: String?,
    val onReview: () -> Unit,
)

/** One working agent's turn with its name and the Stop for it. */
@Immutable
internal data class AgentWorkingTurn(
    val turn: AgentItem,
    val name: String,
    val actions: AgentItemActions,
)

/**
 * Sits above the composer and keeps what needs the viewer in reach: a Review row that jumps to the oldest waiting
 * approval or question the viewer may answer among the loaded rows, and, while several agents work, one named row
 * each with its own Stop. A single working agent keeps the composer's Stop.
 */
@Composable
internal fun AgentRunningBar(
    waiting: List<AgentItem>,
    working: List<AgentItem>,
    controller: ConversationController,
    agentActivity: ConversationAgentActivity?,
    onReview: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val appState = controller.appState
    val account = controller.conversationAccountRef
    val blocks = appState.runtimeMirrors.blocks
    val allowedWaiting = waiting.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val allowedWorking = working.filterNot { blocks.isBlockedOrUnresolved(account, it.agentPubkeyHex) }
    val subagents = rememberSubagentBar(controller, allowedWaiting)
    val named = allowedWorking.size > 1
    // Same gate as the composer's Stop and selector: no answers to review while sending is unavailable.
    val canSend = controller.canSendMessages && !controller.group.pendingConfirmation
    // Requests inside a subagent thread are answered from the subagent row, which opens that thread.
    val ownWaiting = allowedWaiting.filterNot { it.rowId in subagents.waitingRowIds }
    val subagentState = subagents.state
    val idle = (ownWaiting.isEmpty() || !canSend) && !named
    if (idle && subagentState == null) return
    val needsYou =
        ownWaiting.firstOrNull()?.takeIf { canSend }?.let { first ->
            AgentNeedsYou(
                count = ownWaiting.size,
                agentName = appState.displayNameForAccount(account, first.agentPubkeyHex),
                subtitle = first.title.takeIf { ownWaiting.size == 1 && it.isNotBlank() },
                onReview = { onReview(first.rowId) },
            )
        }
    val turns =
        if (named) {
            allowedWorking.take(RUNNING_BAR_MAX_TURNS).map { turn ->
                key(turn.rowId) {
                    val requests =
                        rememberAgentRequestSender(turn, controller, appState, rememberAgentRequestProgress(controller))
                    val name = appState.displayNameForAccount(account, turn.agentPubkeyHex)
                    AgentWorkingTurn(
                        turn = turn,
                        name = name,
                        actions =
                            AgentItemActions(
                                agentName = name,
                                enabled = canSend,
                                status = requests.status,
                                noResponse = requests.noResponse,
                                onSend = requests::send,
                            ),
                    )
                }
            }
        } else {
            emptyList()
        }
    AgentRunningBarContent(
        needsYou = needsYou,
        working = turns,
        modifier = modifier,
        subagents = subagentState,
        onOpenSubagent = { subagentState?.let { agentActivity?.showThread(it.openTaskId) } },
    )
}

/** The bar's rows, drawn from resolved names and actions. */
@Composable
internal fun AgentRunningBarContent(
    needsYou: AgentNeedsYou?,
    working: List<AgentWorkingTurn>,
    modifier: Modifier = Modifier,
    subagents: SubagentBarState? = null,
    onOpenSubagent: () -> Unit = {},
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = Dimens.spaceSm, vertical = Dimens.spaceXs),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        needsYou?.let { waiting ->
            AgentNeedsYouRow(
                title =
                    if (waiting.count == 1) {
                        stringResource(R.string.agent_needs_you, waiting.agentName)
                    } else {
                        pluralStringResource(R.plurals.agent_needs_you_many, waiting.count, waiting.count)
                    },
                subtitle = waiting.subtitle,
                description = stringResource(R.string.agent_needs_you_review_description, waiting.agentName),
                onReview = waiting.onReview,
            )
        }
        subagents?.let { AgentSubagentRow(it, onOpenSubagent) }
        working.forEach { AgentWorkingRow(it) }
    }
}

/** "2 subagents running · 1 needs you", opening the thread that holds a waiting request. */
@Composable
private fun AgentSubagentRow(
    state: SubagentBarState,
    onOpen: () -> Unit,
) {
    AgentNeedsYouRow(
        title = subagentBarTitle(state),
        subtitle = state.singleDescription,
        description = stringResource(R.string.agent_subagents_review_description).takeIf { state.needsYou > 0 },
        onReview = onOpen,
        reviewLabel =
            stringResource(if (state.needsYou > 0) R.string.agent_needs_you_review else R.string.agent_thread_open),
        tag = AGENT_SUBAGENTS_TAG,
    )
}

/** The stronger-outlined row of the waiting cards, with Review at its end. */
@Composable
private fun AgentNeedsYouRow(
    title: String,
    subtitle: String?,
    description: String?,
    onReview: () -> Unit,
    reviewLabel: String = stringResource(R.string.agent_needs_you_review),
    tag: String = AGENT_NEEDS_YOU_TAG,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurfaceVariant),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = Dimens.spaceXs, top = Dimens.spaceXxs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                subtitle?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AgentChoiceButton(
                label = reviewLabel,
                primary = true,
                enabled = true,
                modifier = description?.let { Modifier.semantics { contentDescription = it } } ?: Modifier,
                onClick = onReview,
            )
        }
    }
}

/** One working agent: its name above the turn line, which carries the Stop for that agent. */
@Composable
private fun AgentWorkingRow(row: AgentWorkingTurn) {
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(AGENT_WORKING_TAG),
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column(Modifier.padding(start = 12.dp, end = Dimens.spaceXs, top = Dimens.spaceXs)) {
            Text(
                text = row.name,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AgentTurnLine(row.turn, row.actions, showMeta = false)
        }
    }
}

internal const val AGENT_NEEDS_YOU_TAG = "agent.needs_you"
internal const val AGENT_SUBAGENTS_TAG = "agent.subagents"
internal const val AGENT_WORKING_TAG = "agent.working"
