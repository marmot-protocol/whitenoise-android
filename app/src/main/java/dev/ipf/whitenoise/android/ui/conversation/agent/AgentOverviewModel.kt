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

/** What an agent is doing, read from the items already loaded for its current session. */
internal enum class AgentStatus {
    /** A turn is open. */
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
 * What the overview sheet displays: either a loaded session [Overview] or an explicitly requested [Unavailable] agent.
 */
internal sealed interface AgentOverviewSelection {
    val agentPubkeyHex: String

    @Immutable
    data class Overview(
        val overview: AgentOverview,
    ) : AgentOverviewSelection {
        override val agentPubkeyHex: String get() = overview.agentPubkeyHex
    }

    @Immutable
    data class Unavailable(
        override val agentPubkeyHex: String,
    ) : AgentOverviewSelection
}

/**
 * Picks which agent the overview displays:
 * - If [selectedHex] matches a loaded overview in [overviews], show that overview.
 * - If [selectedHex] was explicitly requested and has not been displayed in this sheet yet ([displayedHex] does not
 *   match it), keep it as [AgentOverviewSelection.Unavailable] rather than silently showing another agent's controls.
 * - Otherwise (no explicit request, or an already-displayed agent disappeared from [overviews]), fall back to the first
 *   loaded overview, unless the sheet was [pinned] to [selectedHex] from that agent's More settings: a pinned agent
 *   that leaves stays [AgentOverviewSelection.Unavailable] until the person switches agents or closes the sheet.
 */
internal fun resolveAgentOverviewSelection(
    overviews: List<AgentOverview>,
    selectedHex: String?,
    displayedHex: String?,
    pinned: Boolean = false,
): AgentOverviewSelection? {
    val matched =
        selectedHex?.let { target ->
            overviews.firstOrNull { it.agentPubkeyHex.equals(target, ignoreCase = true) }
        }
    return when {
        matched != null -> AgentOverviewSelection.Overview(matched)
        selectedHex != null && (pinned || !selectedHex.equals(displayedHex, ignoreCase = true)) ->
            AgentOverviewSelection.Unavailable(selectedHex)
        else -> overviews.firstOrNull()?.let { AgentOverviewSelection.Overview(it) }
    }
}

/**
 * Builds an overview for each agent in [sessions], in their order, skipping items that are not sessions. [items] are
 * the agents' loaded items in timeline order; only those of the agent's current session count towards its status.
 * [latestTurns] hold each agent's running or newest turn, which can sit outside the loaded items; see
 * [withLatestTurn].
 */
internal fun agentOverviews(
    sessions: List<AgentItem>,
    items: List<AgentItem>,
    viewerPubkeyHex: String?,
    latestTurns: List<AgentItem> = emptyList(),
): List<AgentOverview> =
    sessions.mapNotNull { session ->
        val body = session.body as? AgentItemBody.Session ?: return@mapNotNull null
        val own = items.filter { it.agentPubkeyHex.equals(session.agentPubkeyHex, ignoreCase = true) }
        val turn = latestTurns.lastOrNull { it.agentPubkeyHex.equals(session.agentPubkeyHex, ignoreCase = true) }
        val current = own.withLatestTurn(turn).filter { it.belongsTo(session.session) }
        AgentOverview(
            session = session,
            body = body,
            status = agentStatus(current, body.rights, viewerPubkeyHex),
            refusal = own.lastOrNull()?.takeIf { it.isRefusal() },
        )
    }

/**
 * Adds the agent's latest [turn] to its loaded items. The same row already loaded stays unless [turn] is a newer
 * version of it.
 */
internal fun List<AgentItem>.withLatestTurn(turn: AgentItem?): List<AgentItem> {
    val loaded = turn?.let { latest -> firstOrNull { it.rowId == latest.rowId } }
    return when {
        turn == null -> this
        loaded == null -> this + turn
        turn.version > loaded.version -> map { if (it.rowId == turn.rowId) turn else it }
        else -> this
    }
}

/**
 * Waiting comes first, since an open approval or question also leaves its turn open. The rights decide only whether
 * the wait reads as the viewer's; the agent alone decides who may answer.
 */
internal fun agentStatus(
    items: List<AgentItem>,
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
        items.any { it.body is AgentItemBody.Turn && it.state.isOpen } -> AgentStatus.Working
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
