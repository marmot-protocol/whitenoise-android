@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentApprovalChoice
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * An open approval: what the agent wants to do, and the choices the agent itself offers.
 *
 * The first choice that allows the action is the primary button; the others are text buttons.
 * Choices come from the harness, so a standing choice such as "Allow for this session" appears
 * only when the agent offers it.
 */
@Composable
internal fun AgentApprovalCard(
    item: AgentItem,
    actions: AgentItemActions,
    modifier: Modifier = Modifier,
) {
    val approval = item.body as? AgentItemBody.Approval ?: return
    AgentWaitingCard(modifier) {
        Text(
            text = item.title,
            style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Content),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )
        if (item.text.isNotBlank()) {
            AgentExpandableText(
                text = AnnotatedString(item.text),
                style =
                    MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                maxLines = APPROVAL_SUBJECT_MAX_LINES,
            )
        }
        AgentCutNoteLines(item)
        AgentRequestStatusLabel(actions)
        actions.approvalHolders?.let { holders ->
            Text(
                approvalWaitingText(holders),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (actions.enabled) AgentApprovalChoices(approval.choices, actions)
    }
}

/** "Waiting for Alice and Bob", or that no one in the chat may approve when the agent lists nobody. */
@Composable
private fun approvalWaitingText(holders: List<String>): String =
    if (holders.isEmpty()) {
        stringResource(R.string.agent_approval_nobody)
    } else {
        pluralStringResource(R.plurals.agent_approval_waiting_for, holders.size, listNames(holders))
    }

/**
 * Up to three short choices share one row, the declining ones apart from the allowing ones. Longer or more choices
 * stack at full width with the primary first, so every label stays readable at large font sizes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentApprovalChoices(
    choices: List<AgentApprovalChoice>,
    actions: AgentItemActions,
) {
    val primary = choices.firstOrNull { it.allows && !it.labelTruncated }
    val others = choices.filter { it.allows && it != primary } + choices.filterNot { it.allows }
    val stacked = listOfNotNull(primary) + others
    val short = choices.all { it.label.length <= SIDE_BY_SIDE_LABEL_LENGTH }
    if (short && choices.size == COMPACT_CHOICES) {
        AgentCompactChoiceLayout(declining = choices.count { !it.allows }) {
            AgentChoiceButtons(stacked, primary, actions, narrow = true)
        }
    } else if (short && choices.size < COMPACT_CHOICES) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            AgentChoiceButtons(choices.filterNot { it == primary } + listOfNotNull(primary), primary, actions)
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
            AgentChoiceButtons(stacked, primary, actions, Modifier.fillMaxWidth())
        }
    }
}

/** One button per choice, in the given order. A choice whose label arrived cut cannot be sent. */
@Composable
private fun AgentChoiceButtons(
    choices: List<AgentApprovalChoice>,
    primary: AgentApprovalChoice?,
    actions: AgentItemActions,
    modifier: Modifier = Modifier,
    narrow: Boolean = false,
) {
    choices.forEach { choice ->
        val enabled = actions.canSend && !choice.labelTruncated
        AgentChoiceButton(choice.label, choice == primary, enabled, modifier, narrow) {
            if (enabled) actions.onSend(AgentRequest.Choice(choiceId = choice.id, words = choice.label))
        }
    }
}

/**
 * The primary choice is the shared task button; every other choice is a text button of the same height, so one
 * action leads even on AMOLED where filled buttons are drawn as outlines. All keep at least the 48 dp touch target.
 * [narrow] ones leave less room beside their label, so that three fit on a phone's chat card.
 */
@Composable
internal fun AgentChoiceButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    narrow: Boolean = false,
    onClick: () -> Unit,
) {
    val text: @Composable () -> Unit = {
        // A choice is read in full before it is sent: its scope can sit at the end of a long label.
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
    if (primary) {
        val padding = if (narrow) NarrowPrimaryPadding else WhiteNoiseButtonDefaults.TaskContentPadding
        WhiteNoiseButton(onClick, modifier, enabled, contentPadding = padding) { text() }
    } else {
        TextButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.heightIn(min = WhiteNoiseButtonDefaults.TaskHeight),
            contentPadding = if (narrow) NarrowTextPadding else ButtonDefaults.TextButtonContentPadding,
        ) {
            text()
        }
    }
}

/** Shows local admission and the wait for the agent to confirm. */
@Composable
internal fun AgentRequestStatusLabel(actions: AgentItemActions) {
    val text =
        when (actions.status) {
            AgentRequestStatus.Idle -> {
                if (!actions.canRetry) return
                stringResource(R.string.agent_request_unanswered)
            }
            AgentRequestStatus.Sending -> stringResource(R.string.sending)
            AgentRequestStatus.AwaitingAgent -> stringResource(R.string.agent_request_sent, actions.agentName)
        }
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * The card for something that waits for a person. Same frame as polls and tool chips; the
 * stronger outline is the one cue that the chat needs the viewer.
 */
@Composable
internal fun AgentWaitingCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurfaceVariant),
    ) {
        Column(
            // The same frame as poll and rejected-attachment cards, so in-chat cards line up.
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            content = content,
        )
    }
}

private val NarrowPrimaryPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
private val NarrowTextPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
private const val APPROVAL_SUBJECT_MAX_LINES = 8
private const val SIDE_BY_SIDE_LABEL_LENGTH = 14
private const val COMPACT_CHOICES = 3
