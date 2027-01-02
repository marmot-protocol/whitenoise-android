package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentRequestAdmission
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.answersUnaddressed
import dev.ipf.whitenoise.android.state.retainedAgentRequestProgress
import dev.ipf.whitenoise.android.state.sendAgentRequest
import java.util.UUID

/** What a row needs to offer actions: who the agent is, whether acting is possible, and how. */
@Stable
internal data class AgentItemActions(
    val agentName: String,
    val enabled: Boolean,
    /** The item these requests act on. A Stop is keyed to it, so a press never carries over to a later turn. */
    val rowId: String? = null,
    val status: AgentRequestStatus = AgentRequestStatus.Idle,
    val onSend: (AgentRequest) -> Unit = {},
    val sessionControls: Boolean = false,
    /**
     * Display only: names of the members an approval waits for when the agent lists them and not the viewer. Empty
     * means the agent lists nobody; null means no note.
     */
    val approvalHolders: List<String>? = null,
    /** True only in a chat of the viewer and the agent alone, the one place a secret answer may be typed (D-041). */
    val secretAnswers: Boolean = false,
    /**
     * Sends an answer to a secret question and returns whether the roster let it start; the callback then reports
     * whether MDK admitted it. By default it refuses and sends nothing.
     */
    val onSendSecret: SecretAnswerSend = RefuseSecretAnswer,
    /** True when more than two people share the chat, where the agent hears only messages that mention it (D-075). */
    val groupChat: Boolean = false,
    /** Puts text in the composer draft without sending it; null where this row has no composer to fill. */
    val onInsertDraft: ((String) -> Unit)? = null,
    /** Active account's public key in hex, used to evaluate declared session prompt/approval rights. */
    val viewerPubkeyHex: String? = null,
    /** An unanswered attempt has released this row for a manual retry. */
    val noResponse: Boolean = false,
    /** Where a question card keeps its ordinary answer; null leaves the answer to the card, as in previews. */
    val questionDraft: AgentQuestionDraft? = null,
) {
    val canSend: Boolean get() = enabled && status == AgentRequestStatus.Idle

    /** A timed-out action may have become read-only before the agent answered. */
    val canRetry: Boolean get() = canSend && noResponse
}

/** The default for rows that never take a secret answer; one shared instance keeps [AgentItemActions] equal. */
private val RefuseSecretAnswer: SecretAnswerSend = { _, _ -> false }

/** Sends a request, returns whether it started, and later reports whether it was admitted. */
internal typealias SecretAnswerSend = (request: AgentRequest, onAdmitted: (Boolean) -> Unit) -> Boolean

@Stable
internal class AgentRequestSender(
    private val progress: AgentRequestProgress,
    val rowId: String,
    private val agent: String,
    private val session: String? = null,
    private val answersUnaddressed: Boolean = false,
    private val modelSetting: AgentSessionSetting? = null,
    private val start: (AgentRequest, String, (AgentRequestAdmission?) -> Unit) -> Unit,
) {
    val status: AgentRequestStatus get() = progress.status(rowId)
    val noResponse: Boolean get() = progress.noResponse(rowId)

    /**
     * Starts the request with a fresh token unless the row already has one in flight or awaiting the agent, then
     * records its admission or clears it on failure. [onAdmitted] says whether it was admitted; a request that
     * never started counts as not admitted.
     */
    fun send(
        request: AgentRequest,
        onAdmitted: (Boolean) -> Unit = {},
    ) {
        if (status != AgentRequestStatus.Idle) return onAdmitted(false)
        val token = UUID.randomUUID().toString()
        val modelTarget =
            session?.let { sessionId ->
                val change = (request as? AgentRequest.Set)?.takeIf { it.setting == AGENT_MODEL_SETTING_ID }
                change?.let { selected ->
                    val displayValue = modelSetting?.displayOption(selected.value) ?: selected.value
                    AgentRequestTarget(rowId, agent, isSession = true).also { target ->
                        progress.beginModelChange(
                            AgentModelChange(target, sessionId, selected.value, token, displayValue = displayValue),
                            answersUnaddressed,
                        )
                    }
                }
            }
        progress.begin(rowId, agent)
        start(request, token) { admission ->
            progress.completeAdmission(rowId, admission)
            modelTarget?.let { progress.admitModelChange(it, token, admission) }
            onAdmitted(admission != null)
        }
    }
}

/** Shared by the inline requests and the activity sheet for one conversation. */
internal val LocalAgentRequestProgress = compositionLocalOf { AgentRequestProgress() }

/** Returns the conversation's retained request progress, re-resolved when the controller, account or group changes. */
@Composable
internal fun rememberAgentRequestProgress(controller: ConversationController): AgentRequestProgress {
    val account = controller.conversationAccountRef
    val group = controller.group.groupIdHex
    return remember(controller, account, group) { controller.retainedAgentRequestProgress() }
}

/**
 * Whether a running session may lie further back than the finished or unnamed [session] item, because no read that
 * looks everywhere has succeeded yet. If one does, the send check refuses New session for that item.
 */
internal fun AgentSessionReads.mayHideRunningSession(session: AgentItem): Boolean =
    session.body is AgentItemBody.Session &&
        !session.sessionCanSend &&
        latest[session.agentPubkeyHex.lowercase()]?.serial == 0L

/** Sends the row's requests to the agent that wrote it. Item versions share the same guard. */
@Composable
internal fun rememberAgentRequestSender(
    item: AgentItem,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    progress: AgentRequestProgress = LocalAgentRequestProgress.current,
): AgentRequestSender {
    val target = AgentRequestTarget(item.rowId, item.agentPubkeyHex, isSession = item.body is AgentItemBody.Session)
    val sessionBody = item.body as? AgentItemBody.Session
    val session = item.session.takeIf { target.isSession && item.state.isOpen }
    val answersUnaddressed = sessionBody?.answersUnaddressed == true
    val modelSetting = sessionBody?.settings?.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }
    return remember(progress, controller, target, item.session, session, item.turn, answersUnaddressed, modelSetting) {
        AgentRequestSender(
            progress = progress,
            rowId = item.rowId,
            agent = item.agentPubkeyHex,
            start = { request, token, onCompleted ->
                appState.launchMutation {
                    var admission: AgentRequestAdmission? = null
                    try {
                        admission = controller.sendAgentRequest(item, request, token)
                    } finally {
                        onCompleted(admission)
                    }
                }
            },
            session = session,
            answersUnaddressed = answersUnaddressed,
            modelSetting = modelSetting,
        )
    }
}
