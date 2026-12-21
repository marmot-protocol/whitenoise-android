package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRequestEncoder
import dev.ipf.whitenoise.android.core.agent.AgentRequestEvent
import dev.ipf.whitenoise.android.ui.conversation.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.ui.conversation.agent.allowsSecretAnswerTo
import dev.ipf.whitenoise.android.ui.conversation.agent.secretAnswersAllowed

/**
 * Whether this conversation may show and submit non-secret agent controls immediately, including on a freshly opened
 * positively seeded member chat before async `refreshMembers()` settles (#5878).
 *
 * Preserves every fail-closed safety gate (`inviteAcceptanceResolutionPending`, `showsBlockedLeave`,
 * `outboundBlockedByBlockOrInvite`, terminal group states, and `window.allowsSend`), and keeps a known DM disabled
 * before roster verification while its peer is still unresolved (`isDm && !membersVerified && dmPeerAccount == null`)
 * so the block list runs once the peer resolves. Secret-question answers still enforce a verified 2-member roster
 * separately via [allowsSecretAnswerTo] and live `groupMembers`.
 */
internal val ConversationController.canSendAgentControl: Boolean
    get() =
        !inviteAcceptanceResolutionPending &&
            !showsBlockedLeave &&
            !outboundBlockedByBlockOrInvite &&
            !(isDm && !membersVerified && dmPeerAccount == null) &&
            window.allowsSend &&
            canAcceptReaction(
                accountRef = conversationAccountRef,
                membersVerified = membersVerified,
                isSelfMember = isSelfMember,
                seededSelfMember = seededSelfMember,
                selfLeft = selfMembership.selfLeft,
                unrecoverable = group.unrecoverable,
                disbanding = group.disbanding,
                disbanded = group.isRetired,
            )

/**
 * Sends an answer or a control to the agent in this chat.
 *
 * An existing pending request for [target] is reused. The agent settles it with an updated
 * item, a message, or a `refused` notice that explains why it did not act.
 * Returns null when nothing was sent, after showing the failure. A chat that cannot send, and every
 * native or lock failure, is reported to the person; cancellation is rethrown. An answer to a secret
 * question is refused, with its own reason, unless the verified roster is still the viewer and the asking
 * agent alone when the lock is held (D-041, D-181).
 */
@Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod") // Admission checks share one commit lock.
internal suspend fun ConversationController.sendAgentRequest(
    item: AgentItem,
    request: AgentRequest,
    token: String,
): AgentRequestAdmission? {
    val target = AgentRequestTarget(item.rowId, item.agentPubkeyHex, isSession = item.body is AgentItemBody.Session)
    val event = AgentRequestEncoder.encode(target.agent, target.rowId, request)
    // The chat and account are fixed before the first suspension and checked again under the lock.
    val groupId = group.groupIdHex
    return try {
        val account = checkNotNull(boundAccountRef?.takeIf { canSendAgentControl && target.agent.isNotBlank() })
        val progress = retainedAgentRequestProgress()
        val excludedIds = progress.excludedAdmissionIds(target.rowId)
        val admission =
            appState.withGroupCommitLock(account, groupId) {
                check(canSendAgentControl && boundAccountRef == account && group.groupIdHex == groupId)
                if (request.isSecretAnswer && !allowsSecretAnswerTo(target.agent)) throw SecretAnswerRefused()
                appState.marmotIo {
                    check(isCurrentAgentSession(account, groupId, target))
                    // The cached roster can trail a commit MDK already applied, so read MDK's own roster here.
                    // A failed read fails the send, which keeps the draft.
                    if (request.isSecretAnswer &&
                        !secretAnswersAllowed(true, groupMembers(account, groupId), target.agent)
                    ) {
                        throw SecretAnswerRefused()
                    }
                    val history = agentNativeRequestHistory(account, groupId, listOf(target))
                    val outstanding = history.reusableRequest(target, excludedIds)
                    if (outstanding != null &&
                        request is AgentRequest.Set &&
                        request.setting == AGENT_MODEL_SETTING_ID
                    ) {
                        check(history.matchesSetting(outstanding.eventId, request))
                    }
                    outstanding ?: run {
                        if (request is AgentRequest.Interrupt && item.body is AgentItemBody.Turn) {
                            check(isCurrentAgentTurn(account, groupId, item))
                        }
                        admitAgentRequest(account, groupId, target, event, token)
                    }
                }
            }
        Log.i("WNAgents", "event=request_result outcome=accepted action=${request.logName}")
        admission
    } catch (refused: SecretAnswerRefused) {
        Log.i("WNAgents", "event=request_result outcome=refused action=${request.logName}")
        appState.presentFailure(R.string.agent_question_secret_refused, "AGENT_REQUEST", refused)
        null
    } catch (throwable: Throwable) {
        rethrowIfCancellation(throwable)
        Log.i("WNAgents", "event=request_result outcome=failed action=${request.logName}")
        appState.presentFailure(R.string.agent_request_failed, "AGENT_REQUEST", throwable)
        null
    }
}

private val AgentRequest.isSecretAnswer: Boolean get() = this is AgentRequest.Questions && secret

/** The chat stopped being the viewer and the asking agent alone before a secret answer could leave. */
private class SecretAnswerRefused : IllegalStateException("secret answer refused: roster no longer qualifies")

/**
 * Admits [event] under [token] and returns the request event MDK now owns.
 *
 * When admission ends ambiguously and MDK recovers ownership of the token, the recovered summary
 * carries no event ID. MDK's token status still names the owned event, so the request keeps its ID
 * even when the agent's confirmation already reached history, and the settlement observer clears it.
 * Callers must hold the group's commit lock, as [sendAgentRequest] does: the `outstanding ?: admit`
 * pairing relies on it.
 */
internal suspend fun MarmotInterface.admitAgentRequest(
    account: String,
    groupId: String,
    target: AgentRequestTarget,
    event: AgentRequestEvent,
    token: String,
): AgentRequestAdmission {
    val accepted =
        admitLocalSend(account, groupId, token, probeExistingAdmission = false) {
            sendCustomEventWithClientToken(account, groupId, event.kind, event.tags, event.content, token)
        }
    val eventId = accepted.messageIds.singleOrNull() ?: ownedLocalSendEventId(account, groupId, token)
    return AgentRequestAdmission(
        checkNotNull(eventId) { "MDK owns the agent request for ${target.rowId}, but names no event" },
    )
}

/** The event MDK owns for [token], read from its status rather than from message history. */
private fun MarmotInterface.ownedLocalSendEventId(
    account: String,
    groupId: String,
    token: String,
): String? =
    when (val status = localSendStatus(account, groupId, token)) {
        is LocalSendStatusFfi.Queued -> status.messageIdHex
        is LocalSendStatusFfi.EngineOwned -> status.messageIdHex
        is LocalSendStatusFfi.Completed -> status.summary.messageIds.singleOrNull()
        LocalSendStatusFfi.Rejected, LocalSendStatusFfi.RefusedNewMembers, null -> null
    }

/** Prevents a control from an older activity page acting on a session the UI has since replaced. */
private fun MarmotInterface.isCurrentAgentSession(
    account: String,
    group: String,
    target: AgentRequestTarget,
): Boolean {
    if (!target.isSession) return true
    val currentSession = latestAgentSession(account, group, target.agent)
    val item = currentSession?.agentItem
    return currentSession?.messageIdHex == target.rowId && item?.isOpen == true && !item.session.isNullOrBlank()
}

/** Checks the exact session and turn the Stop action showed after the admission history has been read. */
internal fun MarmotInterface.isCurrentAgentTurn(
    account: String,
    group: String,
    shown: AgentItem,
): Boolean {
    val session = shown.session?.takeIf(String::isNotBlank)
    val turn = shown.turn?.takeIf(String::isNotBlank) ?: return false
    val agent = shown.agentPubkeyHex
    val read = { query: TimelineMessageQueryFfi -> timelineMessages(account, query) }
    // Hermes has one session per sender. A session row may be missing from the local history.
    val currentSession = session?.let { latestAgentRow(group, agent, "session", it, read)?.agentItem }
    return currentSession?.isOpen != false &&
        latestAgentRow(group, agent, "turn", session, read)?.let { row ->
            val item = row.agentItem
            row.messageIdHex == shown.rowId &&
                item?.isOpen == true &&
                item.session == shown.session &&
                item.turn == turn
        } == true
}

/** Running and waiting items still accept their controls. */
private val AgentItemFfi.isOpen: Boolean
    get() = state == AgentItemStateFfi.RUNNING || state == AgentItemStateFfi.WAITING

/**
 * Returns the agent's newest usable session row in the group, paging back through the native timeline, or null when it
 * has none — a blocking call.
 */
internal fun MarmotInterface.latestAgentSession(
    account: String,
    group: String,
    agent: String,
): TimelineMessageRecordFfi? = readLatestAgentSession(group, agent) { timelineMessages(account, it) }

/** Both the activity sheet and request admission use authoritative native session order. */
internal fun readLatestAgentSession(
    group: String,
    agent: String,
    read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
): TimelineMessageRecordFfi? = latestAgentRow(group, agent, "session", read = read)

/**
 * Returns the agent's newest usable turn row in the group, paging back through the native timeline, or null when it
 * has none — a blocking call. A turn's row stays where its first event landed, so it can sit outside the chat's
 * window.
 */
internal fun MarmotInterface.latestAgentTurn(
    account: String,
    group: String,
    agent: String,
): TimelineMessageRecordFfi? = latestAgentRow(group, agent, "turn") { timelineMessages(account, it) }

/** The agent's newest usable row of [itemType] in [session] if specified, read page by page from the latest. */
private fun latestAgentRow(
    group: String,
    agent: String,
    itemType: String,
    session: String? = null,
    read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
): TimelineMessageRecordFfi? {
    var query =
        TimelineMessageQueryFfi
            .page(group, null, null, null, null, null, CONVERSATION_WINDOW_MAX_ROWS)
            .copy(sender = agent)
    while (true) {
        val page = read(query)
        page.messages
            .lastOrNull { it.isUsableAgentItem(itemType) && (session == null || it.agentItem?.session == session) }
            ?.let { return it }
        val oldest = page.messages.firstOrNull()
        if (oldest == null || !page.hasMoreBefore || oldest.messageIdHex == query.beforeMessageId) return null
        query = query.copy(before = oldest.timelineAt, beforeMessageId = oldest.messageIdHex)
    }
}

/** True for session items that are neither deleted nor invalidated. */
internal fun TimelineMessageRecordFfi.isUsableAgentSession(): Boolean = isUsableAgentItem("session")

/** True for [itemType] items that are neither deleted nor invalidated. */
internal fun TimelineMessageRecordFfi.isUsableAgentItem(itemType: String): Boolean =
    agentItem?.itemType == itemType &&
        !deleted &&
        invalidationStatus == null

private val AgentRequest.logName: String
    get() =
        when (this) {
            is AgentRequest.Choice -> "choice"
            is AgentRequest.Questions -> "questions"
            is AgentRequest.Interrupt -> "interrupt"
            is AgentRequest.NewSession -> "new_session"
            is AgentRequest.Set -> "set"
            is AgentRequest.Own -> "own"
        }
