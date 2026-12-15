package dev.ipf.whitenoise.android.ui.conversation.agent

import android.icu.text.ListFormatter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * Display only: the keys of the members a right is limited to, when the agent lists members and the viewer is not one
 * of them. The list is empty when it names nobody. Null for `everyone`, a listed viewer, a missing right or an unknown
 * viewer. The agent alone enforces its rights, so nothing here blocks a request.
 */
internal fun AgentRightHolders?.limitedExcluding(viewerPubkeyHex: String?): List<String>? {
    val members = this as? AgentRightHolders.Members
    val limited = members != null && viewerPubkeyHex != null && !members.includes(viewerPubkeyHex)
    return if (limited) members.keys.distinctBy { it.lowercase() } else null
}

/** The keys a waiting approval waits for when its agent's session limits approving to members other than the viewer. */
internal fun approvalHolderKeys(
    rights: AgentSessionRights?,
    viewerPubkeyHex: String?,
): List<String>? = rights?.approve.limitedExcluding(viewerPubkeyHex)

/**
 * Names of the members who alone may prompt, when the agent lists members and the viewer is not among them.
 * Empty when the agent lists nobody; null when anyone or the viewer may prompt, or rights are absent.
 */
internal fun AgentSessionRights?.promptHolderNames(
    viewerPubkeyHex: String?,
    nameOf: (String) -> String,
): List<String>? = this?.prompt.limitedExcluding(viewerPubkeyHex)?.map(nameOf)

/** The newest loaded session row of [agent] and its version, which change when the agent restates its rights. */
internal fun List<TimelineMessage>.latestSessionVersion(agent: String): Pair<String, Long>? =
    lastOrNull { row ->
        row.projected?.agentItem?.itemType == "session" && row.record.sender.equals(agent, ignoreCase = true)
    }?.let { row -> AgentItemReader.read(row.record, row.projected)?.let { row.id to it.version } }

/**
 * The keys a waiting [item] approval waits for, read from the agent's latest session; null for any other item, for an
 * approval the viewer may answer, and until that read succeeds. The read runs only for a waiting approval and again
 * when the newest loaded session row changes. Callers resolve the keys to names while composing, so names follow
 * profiles.
 */
@Composable
internal fun rememberApprovalHolderKeys(
    item: AgentItem,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): List<String>? {
    val account = controller.conversationAccountRef
    val waiting = item.body is AgentItemBody.Approval && item.state == AgentItemState.Waiting
    if (!waiting || account == null) return null
    val group = controller.group.groupIdHex
    val viewer = controller.conversationAccountIdHex
    val agent = item.agentPubkeyHex
    val session = controller.timeline.latestSessionVersion(agent)
    val requestKey = listOf(account, group, agent, viewer, item.rowId, item.version, session)
    val result by produceState<Pair<List<Any?>, List<String>?>?>(null, requestKey) {
        // A failed read is retried, so a limited right shows once a read succeeds.
        val read = readUntilSuccess { appState.readAgentSelectorSession(account, group, agent) }
        value = requestKey to approvalHolderKeys((read.session?.body as? AgentItemBody.Session)?.rights, viewer)
    }
    return result?.takeIf { (key, _) -> key == requestKey }?.second
}

/** [names] joined as the current locale writes a list, such as "Alice, Bob and Carol". */
@Composable
internal fun listNames(names: List<String>): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(names, locale) { ListFormatter.getInstance(locale).format(names) }
}
