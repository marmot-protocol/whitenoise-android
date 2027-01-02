package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting

/** What an agent is doing, read from its current session's loaded items and its running turn. */
internal enum class AgentStatus {
    /** A turn is running. */
    Working,

    /** An approval or question is open and the viewer may answer it. */
    WaitingForYou,

    /** An approval or question is open that someone else must answer. */
    Waiting,

    /** Nothing is open. */
    Idle,
}

/** Who the overview is for and how to name people, resolved once by the caller. */
@Immutable
internal data class AgentOverviewPeople(
    val viewerPubkeyHex: String?,
    val agentName: String,
    val agentPictureUrl: String?,
    val allowRemoteAvatarFetch: Boolean = true,
    /** The picture MarmotKit stores for the agent; while present the public [agentPictureUrl] is not fetched. */
    val agentPicture: ImageBitmap? = null,
    val nameOf: (String) -> String,
)

/**
 * The overview while it loads: [overviews] stays null until the latest page and every agent's session have been read,
 * then lists each agent that has a session, possibly none.
 */
@Immutable
internal data class AgentOverviewLoad(
    val overviews: List<AgentOverview>?,
    val disconnected: Boolean,
    /** The turns the chat's latest activity page has held and those it has shown to be gone. */
    val page: AgentPageTurns = AgentPageTurns(),
    val onRetry: () -> Unit,
)

/** One agent's overview: its latest session item, that item's body, its status and a refusal it has not moved past. */
@Immutable
internal data class AgentOverview(
    val session: AgentItem,
    val body: AgentItemBody.Session,
    val status: AgentStatus,
    val refusal: AgentItem? = null,
) {
    val agentPubkeyHex: String get() = session.agentPubkeyHex

    /** True when the session's own actions can be used. Settings (`set`) and New session do not need it. */
    val sessionCanSend: Boolean get() = session.sessionCanSend
}

/**
 * True when a session item can take session-scoped own actions: it is open and names its session. Settings (`set`) and
 * New session act on the agent's current session item whatever its state (D-175, D-190), so a joined
 * (`session == null`) or ended current session still offers them.
 */
internal val AgentItem.sessionCanSend: Boolean get() = state.isOpen && !session.isNullOrBlank()

/**
 * Builds an overview for each agent in [sessions], in their order, skipping items that are not sessions. [items] are
 * the agents' loaded items in timeline order; only the approvals and questions of the agent's current session count
 * towards its status. An agent works while it has one of the [running] turns, from [rememberWorkingAgentTurns], in any
 * session.
 */
internal fun agentOverviews(
    sessions: List<AgentItem>,
    items: List<AgentItem>,
    viewerPubkeyHex: String?,
    running: List<AgentItem> = emptyList(),
): List<AgentOverview> =
    sessions.mapNotNull { session ->
        val body = session.body as? AgentItemBody.Session ?: return@mapNotNull null
        val own = items.filter { it.agentPubkeyHex.equals(session.agentPubkeyHex, ignoreCase = true) }
        val current = own.filter { it.belongsTo(session.session) }
        val works = running.hasOneOf(session.agentPubkeyHex)
        AgentOverview(
            session = session,
            body = body,
            status = agentStatus(current, works, body.rights, viewerPubkeyHex),
            refusal = own.lastOrNull()?.takeIf { it.isRefusal() },
        )
    }

/** Whether one of these turns is of the agent [hex]. */
internal fun List<AgentItem>.hasOneOf(hex: String): Boolean = any { it.agentPubkeyHex.equals(hex, ignoreCase = true) }

/**
 * Waiting on one of [items] comes first, since an open approval or question also leaves its turn open. After it comes
 * whether the agent [works] on a turn. The rights decide only whether the wait reads as the viewer's; the agent alone
 * decides who may answer.
 */
internal fun agentStatus(
    items: List<AgentItem>,
    works: Boolean,
    rights: AgentSessionRights?,
    viewerPubkeyHex: String?,
): AgentStatus {
    val waiting = items.filter { it.state == AgentItemState.Waiting }
    val approvals = waiting.any { it.body is AgentItemBody.Approval }
    val questions = waiting.any { it.body is AgentItemBody.Question }
    return when {
        approvals && rights.allowsApprove(viewerPubkeyHex) -> AgentStatus.WaitingForYou
        questions && rights.allowsPrompt(viewerPubkeyHex) -> AgentStatus.WaitingForYou
        approvals || questions -> AgentStatus.Waiting
        works -> AgentStatus.Working
        else -> AgentStatus.Idle
    }
}

/** True when the agent lists [viewerPubkeyHex] as able to prompt, or states no rights. */
internal fun AgentSessionRights?.allowsPrompt(viewerPubkeyHex: String?): Boolean =
    this == null ||
        viewerPubkeyHex != null &&
        prompt.includes(viewerPubkeyHex)

/** True when the agent lists [viewerPubkeyHex] as able to approve, or states no rights. */
internal fun AgentSessionRights?.allowsApprove(viewerPubkeyHex: String?): Boolean =
    this == null ||
        viewerPubkeyHex != null &&
        approve.includes(viewerPubkeyHex)

/**
 * A setting marked `approve` needs the right to approve; any other setting needs the right to prompt. An owner-only
 * setting with a named owner is also limited to that owner.
 */
internal fun AgentSessionRights?.allowsChange(
    setting: AgentSessionSetting,
    viewerPubkeyHex: String?,
): Boolean {
    val owner = setting.requiredOwner
    if (owner != null && !owner.equals(viewerPubkeyHex, ignoreCase = true)) return false
    return if (setting.approve) allowsApprove(viewerPubkeyHex) else allowsPrompt(viewerPubkeyHex)
}

/**
 * Names who holds a right in one short line: [everyone], [nobody] for an empty list, or the members with the viewer
 * first as [you] and the rest named by [nameOf], joined by commas.
 */
internal fun rightHoldersLabel(
    holders: AgentRightHolders,
    viewerPubkeyHex: String?,
    everyone: String,
    you: String,
    nobody: String,
    nameOf: (String) -> String,
): String {
    val keys = (holders as? AgentRightHolders.Members)?.keys?.distinctBy { it.lowercase() }
    return when {
        keys == null -> everyone
        keys.isEmpty() -> nobody
        else -> {
            val (viewer, others) =
                keys.partition { viewerPubkeyHex != null && it.equals(viewerPubkeyHex, ignoreCase = true) }
            (viewer.map { you } + others.map(nameOf)).joinToString(", ")
        }
    }
}

private fun AgentItem.belongsTo(session: String?): Boolean =
    session.isNullOrBlank() ||
        this.session.isNullOrBlank() ||
        this.session == session

private fun AgentItem.isRefusal(): Boolean = (body as? AgentItemBody.Notice)?.kind == AgentNoticeKind.Refused

/** Naming the group after the agent's session title: the [name] it would get and whether [onRename] may run now. */
@Immutable
internal data class AgentGroupRename(
    val name: String,
    val enabled: Boolean,
    val onRename: () -> Unit,
)

/**
 * The session's [title] on one line as the group's new name, or null when there is no title or [groupName] already
 * reads the same.
 */
internal fun sessionTitleGroupName(
    title: String?,
    groupName: String,
): String? =
    title
        ?.replace(WhitespaceRun, " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != groupName.trim() }

private val WhitespaceRun = Regex("\\s+")
