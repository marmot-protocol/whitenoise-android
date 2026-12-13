package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.ReceivedMessageFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemBodyParser
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_MODEL_SETTING_ID
import org.json.JSONObject

internal enum class AgentModelChangeStatus {
    Pending,
    Confirmed,
    Unconfirmed,
}

/** The model a person selected for an agent's next fresh prompt. */
internal data class AgentModelChange(
    val target: AgentRequestTarget,
    val session: String,
    val value: String,
    val token: String,
    val eventId: String? = null,
    val expiresAt: Long = SystemClock.elapsedRealtime() + AGENT_MODEL_TIMEOUT_MILLIS,
    val status: AgentModelChangeStatus = AgentModelChangeStatus.Pending,
    val followUpTurnRowId: String? = null,
    val confirmedVersion: Long? = null,
) {
    fun timedOut(now: Long): Boolean = status == AgentModelChangeStatus.Pending && now >= expiresAt

    fun allowsPrompt(
        current: AgentModelSession?,
        allowFollowUp: Boolean,
    ): Boolean {
        if (status != AgentModelChangeStatus.Confirmed || current == null || !current.reports(this)) return false
        val activeTurn = current.activeTurnRowId.takeIf { current.foldsPromptsIntoActiveTurn }
        return if (activeTurn == null) followUpTurnRowId == null else allowFollowUp && followUpTurnRowId == activeTurn
    }

    fun samePromptChoice(other: AgentModelChange): Boolean =
        token == other.token &&
            target == other.target &&
            session == other.session &&
            value == other.value &&
            followUpTurnRowId == other.followUpTurnRowId
}

/** The model and prompt behavior the agent currently reports for its open session. */
internal data class AgentModelSession(
    val rowId: String,
    val session: String,
    val model: String?,
    val foldsPromptsIntoActiveTurn: Boolean,
    val activeTurnRowId: String?,
    val version: Long,
) {
    fun reports(change: AgentModelChange): Boolean =
        rowId == change.target.rowId &&
            session == change.session &&
            model == change.value &&
            change.confirmedVersion?.let { it <= version } != false
}

/** A settlement must name the request and itself report the selected model in the targeted session. */
internal data class AgentModelSettlement(
    val sender: String,
    val requestId: String,
    val rowId: String?,
    val session: String?,
    val model: String?,
    val refused: Boolean,
    val version: Long?,
) {
    fun matches(change: AgentModelChange): Boolean = rowId == change.target.rowId && session == change.session && model == change.value && version != null
}

internal fun AppMessageRecordFfi.agentModelSettlements(): Sequence<AgentModelSettlement> =
    if (invalidated) emptySequence() else rawAgentModelSettlements(kind, sender, messageIdHex, tags)

internal fun ReceivedMessageFfi.agentModelSettlements(): Sequence<AgentModelSettlement> = rawAgentModelSettlements(kind, sender, messageIdHex, tags)

@Suppress("ReturnCount") // Validate the event and the required tags before decoding its body.
private fun rawAgentModelSettlements(
    kind: ULong,
    sender: String,
    messageId: String,
    tags: List<MessageTagFfi>,
): Sequence<AgentModelSettlement> {
    if (kind != AgentItemReader.ITEM_KIND && kind != 1009uL) return emptySequence()
    val requestIds = tags.agentSettlementIds().toList()
    if (requestIds.isEmpty()) return emptySequence()
    val fields = tags.singleTagValue("fields") ?: return emptySequence()
    val session = tags.singleTagValue("session")
    val rowId = tags.singleTagValue("e") ?: messageId
    val version = tags.singleTagValue("v")?.toLongOrNull()
    return agentModelSettlements(sender, rowId, session, fields, version, requestIds.asSequence())
}

internal fun TimelineMessageRecordFfi.projectedAgentModelSettlements(): Sequence<AgentModelSettlement> {
    val item = agentItem ?: return emptySequence()
    if (deleted || invalidationStatus != null) return emptySequence()
    return agentModelSettlements(
        sender,
        messageIdHex,
        item.session,
        item.fieldsJson,
        item.version.toLong(),
        item.settles.asSequence(),
    )
}

@Suppress("LongParameterList") // Raw and projected message types each supply these wire fields.
private fun agentModelSettlements(
    sender: String,
    rowId: String,
    session: String?,
    fields: String,
    version: Long?,
    requestIds: Sequence<String>,
): Sequence<AgentModelSettlement> {
    val body = parseAgentModelBody(fields)
    val refused = (body as? AgentItemBody.Notice)?.kind == AgentNoticeKind.Refused
    val model = (body as? AgentItemBody.Session)?.reportedModel
    if (!refused && model == null) return emptySequence()
    return requestIds.map { AgentModelSettlement(sender, it, rowId, session, model, refused, version) }
}

@Suppress("ReturnCount") // Each missing or unusable session field closes the send gate.
internal fun TimelineMessageRecordFfi.currentAgentModelSession(turn: TimelineMessageRecordFfi?): AgentModelSession? {
    val item = agentItem ?: return null
    val session = item.session?.takeIf(String::isNotBlank) ?: return null
    if (!item.state.isOpenAgentModelState()) return null
    val body = parseAgentModelBody(item.fieldsJson) as? AgentItemBody.Session ?: return null
    val activeTurnRowId =
        turn?.messageIdHex?.takeIf {
            val current = turn.agentItem
            current != null && current.session == session && current.state.isOpenAgentModelState()
        }
    return AgentModelSession(
        messageIdHex,
        session,
        body.reportedModel,
        body.foldsPromptsIntoActiveTurn,
        activeTurnRowId,
        item.version.toLong(),
    )
}

internal val AgentItemBody.Session.reportedModel: String?
    get() = settings.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }?.value

private fun parseAgentModelBody(fields: String): AgentItemBody? = runCatching { AgentItemBodyParser.parse(JSONObject(fields)) }.getOrNull()

private fun AgentItemStateFfi.isOpenAgentModelState(): Boolean = this == AgentItemStateFfi.RUNNING || this == AgentItemStateFfi.WAITING

internal const val AGENT_MODEL_TIMEOUT_MILLIS = 45_000L
