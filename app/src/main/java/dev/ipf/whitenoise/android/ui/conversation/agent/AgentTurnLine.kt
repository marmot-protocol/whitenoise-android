@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.ErrorOutline
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The line at the start of a turn. While the agent works it says so and opens Agent details, where Stop is; afterwards
 * it says how long the work took, that it failed, or that it was stopped. A failed turn with a diagnostic opens like an
 * activity line to the whole text and Copy details.
 */
@Composable
internal fun AgentTurnLine(
    item: AgentItem,
    actions: AgentItemActions,
    modifier: Modifier = Modifier,
    startedByName: String? = null,
) {
    val expandable = agentTurnExpandable(item)
    var expanded by rememberSaveable(item.rowId) { mutableStateOf(false) }
    val details = rememberAgentDisclosure(item.rowId, expanded)
    val meta = agentTurnMeta(item, startedByName)
    val onOpenDetails = LocalOpenAgentDetails.current?.takeIf { item.state.isOpen }
    Column(modifier.fillMaxWidth()) {
        AgentTurnHeader(
            item = item,
            expanded = expanded,
            onToggle = if (expandable) ({ expanded = !expanded }) else null,
            onOpenDetails = onOpenDetails?.let { open -> { open(item.agentPubkeyHex) } },
        ) {
            // An opening failure carries its cut notes in the details, beside the text they describe.
            val status =
                actions.takeIf { item.state.isOpen }?.stopStatusText()
                    ?: turnLineStatus(item, preview = !expanded && details?.isIdle != false)
            AgentTurnSummary(item, status, meta, showCutNotes = !expandable)
        }
        if (expandable) {
            AgentActivityDetailsReveal(expanded, details) { AgentActivityDetails(item, it.then(AgentDetailsPadding)) }
        }
    }
}

/**
 * The turn's progress ring or failure icon and its [summary]. With [onToggle] the whole line opens and closes the
 * failure's text and shows the disclosure chevron; with [onOpenDetails] it opens Agent details. It never carries Stop
 * itself: the line appears on its own, and a control that appears under a finger can end work by accident.
 */
@Composable
private fun AgentTurnHeader(
    item: AgentItem,
    expanded: Boolean,
    onToggle: (() -> Unit)?,
    onOpenDetails: (() -> Unit)?,
    summary: @Composable () -> Unit,
) {
    val tappable = onToggle != null || onOpenDetails != null
    val detailsLabel = stringResource(R.string.agent_selector_details)
    val open =
        onOpenDetails?.let { Modifier.clickable(onClickLabel = detailsLabel, role = Role.Button, onClick = it) }
            ?: Modifier
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = if (tappable) TappableLineMinHeight else LineMinHeight)
                .clip(MaterialTheme.shapes.small)
                .agentDisclosure(onToggle != null, expanded) { onToggle?.invoke() }
                .then(open)
                .padding(start = Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        when {
            item.state.isOpen ->
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            item.state == AgentItemState.Failed ->
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
        }
        Column(Modifier.weight(1f)) { summary() }
        if (onToggle != null) DisclosureChevron(expanded, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (onOpenDetails != null) {
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Shows the turn's [status], starter and usage, plus cut notes when the details don't already show them. */
@Composable
private fun AgentTurnSummary(
    item: AgentItem,
    status: String,
    meta: String?,
    showCutNotes: Boolean,
) {
    val failed = item.state == AgentItemState.Failed
    Text(
        text = status,
        style = MaterialTheme.typography.labelMedium,
        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    meta?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (showCutNotes) AgentCutNoteLines(item)
}

/**
 * Sends an interrupt to the agent, reading Stopping and staying disabled while a request for this turn is pending. The
 * button belongs to that one turn: a press held while the next turn replaces it is dropped. Without [saysStopping] it
 * keeps its word and its width, for a place whose status line reads Stopping instead.
 */
@Composable
internal fun AgentStopButton(
    actions: AgentItemActions,
    saysStopping: Boolean = true,
) = key(actions.rowId) {
    val stopping = actions.status != AgentRequestStatus.Idle
    val stopWords = stringResource(R.string.agent_turn_stop)
    val description = stringResource(R.string.agent_turn_stop_description, actions.agentName)
    val stoppingWords = stringResource(R.string.agent_turn_stopping)
    TextButton(
        onClick = { actions.onSend(AgentRequest.Interrupt(words = stopWords)) },
        enabled = actions.canSend,
        // The description names the agent; while stopping, the visible state is announced with it.
        modifier =
            Modifier.semantics {
                contentDescription = description
                if (stopping) stateDescription = stoppingWords
            },
    ) {
        Text(
            text = if (stopping && saysStopping) stoppingWords else stopWords,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/** "Worked for 9s", or "Didn't finish" with the failure's first line while [preview] is on. */
@Composable
private fun turnLineStatus(
    item: AgentItem,
    preview: Boolean,
): String =
    listOfNotNull(
        turnStatusText(item.state, (item.body as? AgentItemBody.Turn)?.durationMs),
        item.text
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            ?.takeIf { preview && item.state == AgentItemState.Failed },
    ).joinToString(" · ")

/**
 * Working, didn't finish, stopped or worked-for wording for the turn's state, using the duration only when a finished
 * turn reports one.
 */
@Composable
private fun turnStatusText(
    state: AgentItemState,
    durationMs: Long?,
): String =
    when (state) {
        AgentItemState.Running, AgentItemState.Waiting -> stringResource(R.string.agent_turn_working)
        AgentItemState.Failed -> stringResource(R.string.agent_turn_failed)
        AgentItemState.Cancelled, AgentItemState.Declined -> stringResource(R.string.agent_turn_stopped)
        AgentItemState.Done ->
            durationMs?.let { stringResource(R.string.agent_turn_worked_for, agentDurationText(it)) }
                ?: stringResource(R.string.agent_turn_finished)
    }

/** A centred label where the agent starts a session, with the model when the session names one. */
@Composable
internal fun AgentSessionDivider(
    item: AgentItem,
    agentName: String,
    modifier: Modifier = Modifier,
) {
    val session = item.body as? AgentItemBody.Session
    val setting = session?.settings?.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }
    val model = setting?.displayValue
    val started = stringResource(R.string.agent_session_started, agentName)
    val label =
        listOfNotNull(started, model?.let { stringResource(R.string.agent_session_model, it) }, session?.label)
            .joinToString(" · ")
    Box(modifier.fillMaxWidth().padding(vertical = WhiteNoiseSpacing.Related), contentAlignment = Alignment.Center) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier =
                Modifier
                    .widthIn(max = 440.dp)
                    .semantics { heading() }
                    .speakingExactValue(label, setting?.value?.let(setting::exactModelId)),
        )
    }
}

/** "8s", "1m 12s" or "2h 5m". */
@Composable
internal fun agentDurationText(durationMs: Long): String {
    val duration = agentDuration(durationMs)
    return when {
        duration.hours > 0 ->
            stringResource(R.string.agent_duration_hours, duration.hours.toInt(), duration.minutes.toInt())
        duration.minutes > 0 ->
            stringResource(R.string.agent_duration_minutes, duration.minutes.toInt(), duration.seconds.toInt())
        else -> stringResource(R.string.agent_duration_seconds, duration.seconds.toInt())
    }
}

private val LineMinHeight = 32.dp
private val TappableLineMinHeight = 48.dp
