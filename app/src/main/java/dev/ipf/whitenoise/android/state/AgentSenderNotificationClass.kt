package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter

/** How many of a sender's newest messages in a chat are read to see whether it has sent an agent item. */
internal const val AGENT_PROBE_ROWS = 50u

/** A sender that has not sent an agent item is checked again after this long, so a new agent is noticed. */
private const val NOT_AN_AGENT_RECHECK_MILLIS = 2 * 60 * 1000L

private const val MAX_REMEMBERED_SENDERS = 256

/** Enough for everyone in large groups. */
private const val MAX_CHECKED_SENDERS = 2048

/**
 * Whether a chat member is an AI agent: it has sent an agent item (a session, turn or tool row) in that chat. The
 * answer comes from stored messages, never from a name, an emoji or the words of a reply. An agent stays one for
 * the life of the process; a member that is not yet one is looked at again after [NOT_AN_AGENT_RECHECK_MILLIS].
 */
internal class AgentSenderClassifier(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onAgent: (account: String, group: String, sender: String) -> Unit = { _, _, _ -> },
) {
    private val agents = LinkedHashSet<String>()
    private val checkedAt = LinkedHashMap<String, Long>()

    /** [probe] reads the stored messages once; a failed read counts as not an agent and is not remembered. */
    suspend fun isAgent(
        account: String,
        group: String,
        sender: String,
        probe: suspend () -> Boolean?,
    ): Boolean {
        val key = keyOf(account, group, sender)
        val now = nowMillis()
        val known =
            synchronized(this) {
                when {
                    key in agents -> true
                    checkedAt[key]?.let { now - it < NOT_AN_AGENT_RECHECK_MILLIS } == true -> false
                    else -> null
                }
            }
        val found = known ?: probe()?.also { record(account, group, sender, it, now) }
        return found ?: false
    }

    /** Remembers an agent found elsewhere, also over a recent answer that it was none. */
    fun remember(
        account: String,
        group: String,
        sender: String,
    ) = record(account, group, sender, found = true, now = nowMillis())

    private fun keyOf(
        account: String,
        group: String,
        sender: String,
    ) = "$account|$group|${sender.lowercase()}"

    private fun record(
        account: String,
        group: String,
        sender: String,
        found: Boolean,
        now: Long,
    ) {
        val key = keyOf(account, group, sender)
        synchronized(this) {
            if (found) {
                agents += key
                onAgent(account, group, sender)
                checkedAt.remove(key)
            } else {
                checkedAt[key] = now
            }
            while (agents.size > MAX_REMEMBERED_SENDERS) agents.remove(agents.first())
            while (checkedAt.size > MAX_CHECKED_SENDERS) checkedAt.remove(checkedAt.keys.first())
        }
    }
}

/** Whether this message shows that its sender is an agent: it is an agent item that was not taken back. */
internal val TimelineMessageRecordFfi.provesAgent: Boolean
    get() = agentItem != null && !deleted && invalidationStatus == null

/** True when [sender]'s newest stored messages in [group] include an agent item that is not deleted. */
internal fun hasAgentItems(
    group: String,
    sender: String,
    read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
): Boolean =
    read(
        TimelineMessageQueryFfi
            .page(group, null, null, null, null, null, AGENT_PROBE_ROWS)
            .copy(sender = sender),
    ).messages.any { it.provesAgent }

private val agentSenders = AgentSenderClassifier(onAgent = AgentSenderRegistry::remember)

/**
 * Returns [update] unchanged after remembering the sender of a plain chat message when it is an AI agent, so the
 * message is posted on the quiet Agent replies channel. MDK classifies only its legacy agent events; an agent's
 * final answer arrives as an ordinary message. A reaction, a message from the user or a failed read leaves the
 * routing alone, so nothing is hidden by mistake.
 */
internal suspend fun WhiteNoiseAppState.rememberAgentSender(update: NotificationUpdateFfi): NotificationUpdateFfi {
    val sender = update.sender.accountIdHex.trim()
    val plainMessage =
        update.trigger == NotificationTriggerFfi.NEW_MESSAGE &&
            !update.isFromSelf &&
            !LocalNotificationFormatter.isReaction(update)
    if (!plainMessage || sender.isEmpty()) return update
    if (sentAgentItems(update.accountRef, update.groupIdHex, sender)) {
        rememberKnownAgent(update.accountRef, sender)
    }
    return update
}

/** Keeps [agent], whom a look through stored messages found in that chat, for its badge and its notifications. */
internal fun WhiteNoiseAppState.rememberFoundAgent(
    accountRef: String,
    agent: AgentCandidate,
) {
    agentSenders.remember(accountRef, agent.groupIdHex, agent.accountIdHex)
    rememberKnownAgent(accountRef, agent.accountIdHex)
}

/** Whether [sender]'s newest stored messages in this chat hold an agent item; a failed read says no. */
private suspend fun WhiteNoiseAppState.sentAgentItems(
    accountRef: String,
    groupIdHex: String,
    sender: String,
): Boolean =
    agentSenders.isAgent(accountRef, groupIdHex, sender) {
        runCatchingCancellable {
            marmotIo { hasAgentItems(groupIdHex, sender) { timelineMessages(accountRef, it) } }
        }.getOrNull()
    }
