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
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.isOpenSubagentTask
import dev.ipf.whitenoise.android.core.agent.isSubagentTask
import dev.ipf.whitenoise.android.core.agent.quietSince
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The subagent `task` item that roots the open thread, read at its latest version. The activity page holds only
 * top-level items of the thread's own rows, so the task is read from MDK's retained rows and re-read whenever the page
 * changes, which is when the task's edits (done, stopped) arrive.
 */
@Composable
internal fun rememberSubagentThreadTask(
    controller: ConversationController,
    page: TimelinePageFfi?,
    taskId: String?,
): AgentItem? =
    produceState<AgentItem?>(null, controller, page, taskId) {
        val account = controller.conversationAccountRef
        if (taskId == null || account == null) {
            value = null
            return@produceState
        }
        val read =
            runCatchingCancellable {
                controller.appState.marmotIo {
                    retainedThreadParent(account, controller.group.groupIdHex, taskId)
                }
            }.getOrNull()
        value =
            read
                ?.let { AgentItemReader.read(TimelineProjector.toAppMessageRecord(it), it) }
                ?.takeIf { it.isSubagentTask() }
    }.value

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
            status = requests.status,
            onSend = requests::send,
        )
    Column(Modifier.fillMaxWidth().testTag(AGENT_SUBAGENT_HEADER_TAG)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.Section),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            Text(
                text = agentActivitySubject(task).ifBlank { agentActivityTitle(task) },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (task.isOpenSubagentTask() && actions.enabled) AgentStopButton(actions)
        }
        AgentSubagentQuietNote(task, Modifier.padding(horizontal = WhiteNoiseSpacing.Section))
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

/** "no news since 14:02" under a running subagent that has been quiet for 30 minutes, nothing otherwise. */
@Composable
internal fun AgentSubagentQuietNote(
    item: AgentItem,
    modifier: Modifier = Modifier,
    nowSeconds: ULong = System.currentTimeMillis().div(1000).toULong(),
) {
    val since = item.quietSince(nowSeconds) ?: return
    Text(
        text = subagentQuietText(since),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = Dimens.spaceXs).testTag(AGENT_SUBAGENT_QUIET_TAG),
    )
}

internal const val AGENT_SUBAGENT_HEADER_TAG = "agent.subagent.header"
internal const val AGENT_SUBAGENT_NOTE_TAG = "agent.subagent.note"
internal const val AGENT_SUBAGENT_QUIET_TAG = "agent.subagent.quiet"
