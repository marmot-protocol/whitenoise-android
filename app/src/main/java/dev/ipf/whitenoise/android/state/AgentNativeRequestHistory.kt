package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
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
        val latest = wallMillis.coerceAtLeast(0L)
        val sent = recordedAt
        if (sent == null || sent > (latest / MILLIS_PER_SECOND).toULong()) return AGENT_REPLY_TIMEOUT_MILLIS
        val age = latest - sent.toLong() * MILLIS_PER_SECOND
        return (AGENT_REPLY_TIMEOUT_MILLIS - age).coerceAtLeast(0L)
    }
}

internal const val AGENT_REPLY_TIMEOUT_MILLIS = 45_000L
private const val MILLIS_PER_SECOND = 1_000L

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
        retired: String?,
        expired: String?,
    ): AgentRequestAdmission? =
        outstanding(target)?.takeUnless {
            it.eventId == retired || it.eventId == expired || it.remainingMillis() == 0L
        }

    /** The newest unsettled, valid request this device sent for [target], or null when none is waiting. */
    fun outstanding(target: AgentRequestTarget): AgentRequestAdmission? =
        // Retention can prune the settlement for a previous request independently of the request.
        newestWithTies(requests.filter { it.matchesTarget(target) })
            .asSequence()
            .filterNot { it.invalidated || (target.agent to it.messageIdHex) in confirmations }
            .maxByOrNull { it.messageIdHex }
            ?.let { AgentRequestAdmission(it.messageIdHex, it.recordedAt) }
}

/** The native send transaction records the raw request before returning durable acceptance. */
internal fun MarmotInterface.agentNativeRequestHistory(
    account: String,
    group: String,
    targets: List<AgentRequestTarget>,
    admittedIds: Set<String> = emptySet(),
): AgentNativeRequestHistory {
    val requests = ownAgentRequests(account, group)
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
    val relevant = (requests.filter { it.messageIdHex in admittedIds } + newestPerTarget).distinctBy { it.messageIdHex }
    val awaiting =
        relevant
            .filterNot { it.invalidated }
            .mapNotNull { request -> request.singleTag("p")?.let { it to request.messageIdHex } }
            .toSet()
    val settlements =
        readAgentSettlements(awaiting) { limit ->
            messages(account, group, limit, AGENT_SETTLEMENT_KINDS)
        }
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

/** Agent-created timestamps can predate the request by any amount. Stop on a match or exhaustion. */
internal fun readAgentSettlements(
    awaiting: Set<Pair<String, String>>,
    read: (UInt) -> List<AppMessageRecordFfi>,
): List<AppMessageRecordFfi> {
    if (awaiting.isEmpty()) return emptyList()
    var limit = AGENT_SETTLEMENT_REPLAY_PAGE
    while (true) {
        val replay = read(limit)
        val unmatched = awaiting.toMutableSet()
        val matched = mutableListOf<AppMessageRecordFfi>()
        for (row in replay.asSequence().filterNot { it.invalidated }) {
            val count = unmatched.size
            row.tags.agentSettlementIds().forEach { unmatched.remove(row.sender to it) }
            if (unmatched.size < count) matched.add(row)
            if (unmatched.isEmpty()) break
        }
        if (unmatched.isEmpty() || replay.size.toUInt() < limit) return matched
        limit *= 2u
    }
}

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
private const val AGENT_SETTLEMENT_REPLAY_PAGE = 400u
