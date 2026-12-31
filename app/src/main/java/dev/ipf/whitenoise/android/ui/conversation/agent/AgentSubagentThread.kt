@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.isOpenSubagentTask
import dev.ipf.whitenoise.android.core.agent.isSubagentTask
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The subagent `task` item that roots the open thread, read at its latest version. The activity page holds only
 * top-level items of the thread's own rows, so the task is read from MDK's retained rows and re-read whenever the page
 * changes, which is when the task's edits (done, stopped) arrive. A failed read keeps the task this thread already
 * shows; only a read that finds it gone clears it.
 */
@Composable
internal fun rememberSubagentThreadTask(
    controller: ConversationController,
    page: TimelinePageFfi?,
    taskId: String?,
    onReadSettled: (() -> Unit)? = null,
): AgentItem? {
    val account = controller.conversationAccountRef
    val input =
        key(controller, account, taskId) {
            produceState<AgentItemReader.Input?>(null, page) {
                if (taskId == null || account == null) return@produceState
                try {
                    runCatchingCancellable {
                        findRetainedThreadParent(taskId) { id ->
                            controller.appState.marmotIo {
                                retainedThreadParent(account, controller.group.groupIdHex, id)
                            }
                        }
                    }.onSuccess { value = it?.subagentTaskInput() }
                } finally {
                    onReadSettled?.invoke()
                }
            }.value
        }
    return remember(controller, input, taskId) {
        input
            ?.takeIf { it.rowId == taskId }
            ?.let(controller.agentTimeline::itemFor)
            ?.takeIf { it.isSubagentTask() }
    }
}

/** Keep only the usable task fields read by the thread header and request restoration. */
internal fun TimelineMessageRecordFfi.subagentTaskInput(): AgentItemReader.Input? {
    if (deleted || invalidationStatus != null || agentItem?.itemType != "task") return null
    return AgentItemReader.input(this)
}

/** The task's title and state with its Stop, above the thread's rows. */
@Composable
internal fun AgentSubagentThreadHeader(
    task: AgentItem,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    readOnly: Boolean,
) {
    val requests = rememberAgentRequestSender(task, controller, appState)
    val actions =
        AgentItemActions(
            agentName = appState.displayNameForAccount(controller.conversationAccountRef, task.agentPubkeyHex),
            enabled = !readOnly,
            rowId = task.rowId,
            status = requests.status,
            noResponse = requests.noResponse,
            onSend = requests::send,
        )
    AgentSubagentHeading(task, actions)
}

/** Show the same unanswered Stop beside the task title here and in the activity list. */
@Composable
internal fun AgentSubagentHeading(
    task: AgentItem,
    actions: AgentItemActions,
) {
    val canStop = task.isOpenSubagentTask() && actions.enabled
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.Section)
                .testTag(AGENT_SUBAGENT_HEADER_TAG),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = agentActivitySubject(task).ifBlank { agentActivityTitle(task) },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (canStop && actions.noResponse) AgentRequestStatusLabel(actions)
        }
        if (canStop) AgentStopButton(actions)
    }
}

/** Says that a subagent takes no direct messages, where a composer would be. */
@Composable
internal fun AgentSubagentThreadNote(modifier: Modifier = Modifier) {
    Text(
        text = stringResource(R.string.agent_subagents_thread_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.Section, vertical = Dimens.spaceXs)
                .testTag(AGENT_SUBAGENT_NOTE_TAG),
    )
}

internal const val AGENT_SUBAGENT_HEADER_TAG = "agent.subagent.header"
internal const val AGENT_SUBAGENT_NOTE_TAG = "agent.subagent.note"
