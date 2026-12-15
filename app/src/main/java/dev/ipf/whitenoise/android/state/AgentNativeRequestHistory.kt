package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** The first-event ID addresses a request to this row, including a session's controls. */
internal data class AgentRequestTarget(
    val rowId: String,
    val agent: String,
    val isSession: Boolean = false,
)

/** The native timestamp is in Unix seconds. Fresh admissions start their wait at local acceptance. */
internal data class AgentRequestAdmission(
    val eventId: String,
    val recordedAt: ULong? = null,
) {
    /** Bound clock skew to one wait and never grant a fresh window just for reopening the chat. */
    fun remainingMillis(wallMillis: Long = System.currentTimeMillis()): Long {
        val sent = recordedAt?.let(IdentityFormatter::epochMillis) ?: return AGENT_REPLY_TIMEOUT_MILLIS
        val age = (wallMillis.coerceAtLeast(0L) - sent).coerceAtLeast(0L)
        return (AGENT_REPLY_TIMEOUT_MILLIS - age).coerceAtLeast(0L)
    }
}

internal const val AGENT_REPLY_TIMEOUT_MILLIS = 45_000L

internal class AgentNativeRequestHistory(
    records: List<AppMessageRecordFfi>,
) {
    private val requests =
        records.filter { it.kind == AgentItemReader.REQUEST_KIND && it.direction == "sent" }
    val invalidatedIds: Set<String> = requests.filter { it.invalidated }.map { it.messageIdHex }.toSet()
    val confirmations: Set<Pair<String, String>> =
        records
            .asSequence()
            .filter { !it.invalidated && it.kind in AGENT_SETTLEMENT_KINDS }
            .flatMap { row -> row.tags.agentSettlementIds().map { row.sender to it } }
            .toSet()

    val modelSettlements: List<AgentModelSettlement> = records.flatMap { it.agentModelSettlements().toList() }

    /** Never satisfy a new selection by reusing a different control on the same row. */
    fun matchesSetting(
        eventId: String,
        setting: AgentRequest.Set,
    ): Boolean {
        val body =
            requests
                .firstOrNull { it.messageIdHex == eventId }
                ?.singleTag("details")
                ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return false
        return body.optString("action") == "set" &&
            body.optString("setting") == setting.setting &&
            body.optString("value") == setting.value
    }

    /** Deduplicate a tap against an active wait only. A retry must get a new event and token. */
    fun reusableRequest(
        target: AgentRequestTarget,
        excluded: Set<String>,
    ): AgentRequestAdmission? = outstanding(target)?.takeUnless { it.eventId in excluded || it.remainingMillis() == 0L }

    /** The newest unsettled, valid request this device sent for [target], or null when none is waiting. */
    fun outstanding(target: AgentRequestTarget): AgentRequestAdmission? =
        // Retention can prune the settlement for a previous request independently of the request.
        newestWithTies(requests.filter { it.matchesTarget(target) })
            .asSequence()
            .filterNot { it.invalidated || (target.agent to it.messageIdHex) in confirmations }
            .maxByOrNull { it.messageIdHex }
            ?.let { AgentRequestAdmission(it.messageIdHex, it.recordedAt) }
}

/** Snapshot of pending UI choices. Duplicate prevention always uses the default exhaustive read. */
internal data class AgentRequestReplay(
    val admittedIds: Set<String> = emptySet(),
    val models: Map<String, AgentModelChange> = emptyMap(),
    val recentOnly: Set<String> = emptySet(),
    val finishedIds: Set<String> = emptySet(),
)

/** The native send transaction records the raw request before returning durable acceptance. */
internal suspend fun MarmotInterface.agentNativeRequestHistory(
    account: String,
    group: String,
    targets: List<AgentRequestTarget>,
    replay: AgentRequestReplay = AgentRequestReplay(),
): AgentNativeRequestHistory =
    readAgentRequestHistory(ownAgentRequests(account, group), targets, replay) { limit ->
        messages(account, group, limit, AGENT_SETTLEMENT_KINDS)
    }

/** Select the newest requests before excluding finished ones so an older request cannot resurface. */
internal suspend fun readAgentRequestHistory(
    requests: List<AppMessageRecordFfi>,
    targets: List<AgentRequestTarget>,
    replay: AgentRequestReplay,
    read: (UInt) -> List<AppMessageRecordFfi>,
): AgentNativeRequestHistory {
    val targetsById = targets.associateBy(AgentRequestTarget::rowId)
    // Only each target's newest request, with its ties, can be outstanding. Older ones would make the
    // settlement replay page back to the session's first control, or the whole chat once one is pruned.
    val newestPerTarget =
        requests
            .mapNotNull { request ->
                targetsById[request.singleTag("e")]?.takeIf(request::matchesTarget)?.let { it to request }
            }.groupBy({ it.first }, { it.second })
            .values
            .flatMap(::newestWithTies)
    val relevant =
        (requests.filter { it.messageIdHex in replay.admittedIds } + newestPerTarget)
            .distinctBy { it.messageIdHex }
            .filterNot { it.messageIdHex in replay.finishedIds }
    val awaiting =
        relevant
            .filterNot { it.invalidated }
            .mapNotNull { request -> request.singleTag("p")?.let { it to request.messageIdHex } }
            .toSet()
    val settlements = readAgentSettlements(awaiting, replay, read)
    return AgentNativeRequestHistory(relevant + settlements)
}

/** Reads every agent request this account sent in the group, as a blocking native call. */
internal fun MarmotInterface.ownAgentRequests(
    account: String,
    group: String,
): List<AppMessageRecordFfi> {
    val kinds = listOf(AgentItemReader.REQUEST_KIND)
    return messages(account, group, null, kinds).filter { it.direction == "sent" }
}

/** Agent-created timestamps can predate the request. Widen only for requests that need recovery. */
internal suspend fun readAgentSettlements(
    awaiting: Set<Pair<String, String>>,
    replay: AgentRequestReplay = AgentRequestReplay(),
    read: (UInt) -> List<AppMessageRecordFfi>,
): List<AppMessageRecordFfi> {
    if (awaiting.isEmpty()) return emptyList()
    var limit = AGENT_RECENT_SETTLEMENTS
    while (true) {
        currentCoroutineContext().ensureActive()
        val rows = read(limit)
        val unmatched = awaiting.toMutableSet()
        val matched = rows.filter { it.settlesAwaitedRequest(unmatched, replay.models) }
        if (rows.size.toUInt() < limit || unmatched.all { it.second in replay.recentOnly }) return matched
        limit = if (limit == AGENT_RECENT_SETTLEMENTS) AGENT_SETTLEMENT_REPLAY_PAGE else limit * 2u
    }
}

/** A generic acknowledgement cannot stop recovery before the matching model receipt or refusal. */
private fun AppMessageRecordFfi.settlesAwaitedRequest(
    unmatched: MutableSet<Pair<String, String>>,
    models: Map<String, AgentModelChange>,
): Boolean {
    if (invalidated) return false
    var matched = false
    for (id in tags.agentSettlementIds()) {
        val key = sender to id
        if (key !in unmatched) continue
        matched = true
        val change = models[id]
        if (change == null || agentModelSettlements().any { it.answers(id, change) }) unmatched.remove(key)
    }
    return matched
}

/** The caller already checked the sender against the addressed agent. */
private fun AgentModelSettlement.answers(
    id: String,
    change: AgentModelChange,
): Boolean = requestId == id && (refused || matches(change))

/** The most recently recorded requests; equal timestamps all count, so ties resolve by event ID later. */
private fun newestWithTies(requests: List<AppMessageRecordFfi>): List<AppMessageRecordFfi> {
    val newest = requests.maxWithOrNull(compareBy({ it.recordedAt }, { it.receivedAt })) ?: return emptyList()
    return requests.filter { it.recordedAt == newest.recordedAt && it.receivedAt == newest.receivedAt }
}

/**
 * True when the request addresses this target's agent and row with an action of the target's kind — a session action
 * for session rows, an answer or interrupt otherwise.
 */
private fun AppMessageRecordFfi.matchesTarget(target: AgentRequestTarget): Boolean {
    val details =
        singleTag("details")?.takeIf { singleTag("p") == target.agent && singleTag("e") == target.rowId }
            ?: return false
    val action = runCatching { JSONObject(details).optString("action") }.getOrNull()
    return action in if (target.isSession) SESSION_ACTIONS else ITEM_ACTIONS
}

/** Returns the value of the tag named `name`, or null when the tag is missing or appears more than once. */
private fun AppMessageRecordFfi.singleTag(name: String): String? = tags.singleTagValue(name)

/** Returns the tag's value only when exactly one tag of that name exists. */
internal fun List<MessageTagFfi>.singleTagValue(name: String): String? {
    val tag = singleOrNull { it.values.firstOrNull() == name }
    return tag?.values?.getOrNull(1)
}

/** Event ids named by the `settles` tags, in tag order. */
internal fun List<MessageTagFfi>.agentSettlementIds(): Sequence<String> =
    asSequence().mapNotNull { tag ->
        tag.values.getOrNull(1)?.takeIf { tag.values.firstOrNull() == "settles" }
    }

private val ITEM_ACTIONS = setOf("choice", "questions", "interrupt")
private val SESSION_ACTIONS = setOf("set", "new_session", "own")
internal val AGENT_SETTLEMENT_KINDS = listOf(9uL, MESSAGE_EDIT_EVENT_KIND, 1111uL, AgentItemReader.ITEM_KIND)
internal const val AGENT_RECENT_SETTLEMENTS = 32u
private const val AGENT_SETTLEMENT_REPLAY_PAGE = 400u
