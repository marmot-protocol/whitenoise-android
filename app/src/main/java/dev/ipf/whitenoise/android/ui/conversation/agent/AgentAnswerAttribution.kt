package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.MessageUpdateFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Uses authenticated senders of retained requests in the open activity window. */
@Composable
internal fun rememberAgentAnswerAttribution(
    controller: ConversationController,
    rows: List<TimelineMessage>,
): Map<String, String> {
    val inputs =
        remember(rows) {
            rows.mapNotNull { row ->
                val item = row.projected?.agentItem ?: return@mapNotNull null
                if (item.alerts || item.settles.isEmpty()) return@mapNotNull null
                AgentItemReader.input(row.record, row.projected)?.let { row.id to it }
            }
        }
    val replies =
        remember(controller, inputs) {
            inputs.mapNotNull { (id, input) -> settledAnswer(controller, id, input) }
        }
    val account = controller.conversationAccountRef
    val group = controller.group.groupIdHex
    return produceState(emptyMap<String, String>(), controller, account, group, replies) {
        value = emptyMap()
        if (account != null && replies.isNotEmpty()) {
            runCatchingCancellable {
                val stream =
                    withContext(NonCancellable) {
                        controller.appState.marmotIo {
                            subscribeMessages(account, group, null, listOf(AgentItemReader.REQUEST_KIND))
                        }
                    }
                stream.use {
                    val requestedIds = replies.flatMap { it.requests }.toSet()
                    val matching =
                        controller.appState.marmotIo {
                            stream
                                .snapshot()
                                .mapNotNull { it.answerIn(requestedIds) }
                                .associateByTo(mutableMapOf()) { it.id }
                        }
                    value = findAnswerAttribution(replies, matching)
                    while (true) {
                        // The blocking native read stays off the dispatcher that writes the produced value.
                        val update = withContext(Dispatchers.IO) { stream.next() }
                        val event = (update as? MessageUpdateFfi.Message)?.received?.message ?: break
                        if (event.messageIdHex in requestedIds) {
                            matching[event.messageIdHex] = AnswerEvent(event.messageIdHex, event.sender, event.tags)
                            value = findAnswerAttribution(replies, matching)
                        }
                    }
                }
            }
        }
    }.value
}

private data class SettledAnswer(
    val rowId: String,
    val agent: String,
    val requests: List<String>,
    val action: String,
)

private data class AnswerEvent(
    val id: String,
    val sender: String,
    val tags: List<MessageTagFfi>,
)

/** Returns this record as an answer event when it is one of the requested ids and has not been invalidated. */
private fun AppMessageRecordFfi.answerIn(requestedIds: Set<String>): AnswerEvent? =
    if (invalidated || messageIdHex !in requestedIds) null else AnswerEvent(messageIdHex, sender, tags)

/**
 * Describes an answered approval or question that settles at least one request, or null for other rows, deleted rows
 * and alerts.
 */
private fun settledAnswer(
    controller: ConversationController,
    rowId: String,
    input: AgentItemReader.Input,
): SettledAnswer? {
    val action =
        when (val body = controller.agentTimeline.itemFor(input)?.body) {
            is AgentItemBody.Approval -> "choice".takeIf { body.answeredChoiceId != null }
            is AgentItemBody.Question -> "questions".takeIf { body.answers != null }
            else -> null
        }
    return action?.let { SettledAnswer(rowId, input.sender, input.item.settles, it) }
}

/**
 * Maps each answered row to the one sender whose request it settles, leaving out rows that no request or several
 * senders answer.
 */
private fun findAnswerAttribution(
    replies: List<SettledAnswer>,
    requests: Map<String, AnswerEvent>,
): Map<String, String> =
    replies
        .mapNotNull { reply ->
            reply.requests
                .mapNotNull(requests::get)
                .filter { request -> request.isAnswerTo(reply) }
                .map { it.sender }
                .distinct()
                .singleOrNull()
                ?.let { reply.rowId to it }
        }.toMap()

/** True when the request addresses exactly the reply's row and agent with the action that answered it. */
private fun AnswerEvent.isAnswerTo(reply: SettledAnswer): Boolean {
    val targets = tags.filter { it.values.firstOrNull() == "e" }
    val agents = tags.filter { it.values.firstOrNull() == "p" }
    val addressesReply =
        targets.singleOrNull()?.values?.getOrNull(1) == reply.rowId &&
            agents.singleOrNull()?.values?.getOrNull(1) == reply.agent
    if (!addressesReply) return false
    val details = tags.singleOrNull { it.values.firstOrNull() == "details" }?.values?.getOrNull(1)
    val action = details?.let { runCatching { JSONObject(it).optString("action") }.getOrNull() }
    return action == reply.action
}
