package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRequestEncoder
import dev.ipf.whitenoise.android.core.agent.AgentRequestEvent
import dev.ipf.whitenoise.android.ui.conversation.agent.allowsSecretAnswerTo
import dev.ipf.whitenoise.android.ui.conversation.agent.isOver
import dev.ipf.whitenoise.android.ui.conversation.agent.noting
import dev.ipf.whitenoise.android.ui.conversation.agent.secretAnswersAllowed
import dev.ipf.whitenoise.android.ui.conversation.agent.unixSecondsNow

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
 * agent alone when the lock is held (D-041, D-181). A private key anywhere else in an answer, or in a
 * setting, is refused before anything is encoded.
 */
@Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod") // Admission checks share one commit lock.
internal suspend fun ConversationController.sendAgentRequest(
    item: AgentItem,
    request: AgentRequest,
    token: String,
): AgentRequestAdmission? {
    if (request.containsAccidentalSecret()) {
        appState.present(R.string.send_private_key_blocked)
        return null
    }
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
                val knownTurns = knownInterruptTurns(item, request)
                appState.marmotIo {
                    check(appState.isCurrentAgentSession(this, account, groupId, target, request))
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
                            val native = this
                            val turn =
                                appState.lookUpAgent(native, account, groupId, target.agent) {
                                    noting(this@sendAgentRequest, native, knownTurns) { currentTurn(item) }
                                }
                            // A failed read refuses this Stop, but the turn still offers it. The deadline comes
                            // last, since it can pass during either read.
                            check(turn != null && !isOver(this, turn) && !hasDisappeared(turn))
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

/** Includes previously seen successors when admitting a Stop for a turn. */
private fun ConversationController.knownInterruptTurns(
    item: AgentItem,
    request: AgentRequest,
): List<AgentItem> =
    if (request is AgentRequest.Interrupt && item.body is AgentItemBody.Turn) {
        agentTimeline.sessionReads.turnsToCheck(item.agentPubkeyHex, listOf(item))
    } else {
        emptyList()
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

/**
 * Prevents a control from an older activity page acting on a session the UI has since replaced. New session and
 * setting changes (`set`) act on the current session item whatever its state (D-175, D-190); own actions still need
 * that item to be open and to name its session.
 */
private suspend fun WhiteNoiseAppState.isCurrentAgentSession(
    native: MarmotInterface,
    account: String,
    group: String,
    target: AgentRequestTarget,
    request: AgentRequest,
): Boolean {
    if (!target.isSession) return true
    val currentSession =
        lookUpAgent(native, account, group, target.agent) {
            confirm(AGENT_SESSION_ITEM)
            currentSession()
        }
    val item = currentSession?.agentItem
    val takesRequest =
        request is AgentRequest.NewSession ||
            request is AgentRequest.Set ||
            (item?.isOpen == true && !item.session.isNullOrBlank())
    return currentSession?.messageIdHex == target.rowId && takesRequest
}

/** Whether [row] has expired. A loaded row counts until the transcript hides it, which can wait for the reader. */
internal fun ConversationController.hasDisappeared(row: TimelineMessageRecordFfi): Boolean {
    // A cached sender copy can still lack the deadline Activity learned for this same row.
    val deadline = retentionDeadlineForSearch(row) ?: agentTimeline.sessionReads.deadlines[row.messageIdHex]
    val expired = deadline != null && deadline <= unixSecondsNow()
    return expired && agentTimeline.rows.none { it.source.usable && it.source.messageId == row.messageIdHex }
}

/**
 * The row of the turn the Stop action showed while its exact session and turn still run, or null. It is checked after
 * the admission history has been read.
 */
internal fun AgentRowLookup.Look.currentTurn(shown: AgentItem): TimelineMessageRecordFfi? {
    val session = shown.session?.takeIf(String::isNotBlank)
    val turn = shown.turn?.takeIf(String::isNotBlank) ?: return null
    confirm(AGENT_TURN_ITEM, session = session)
    return runningTurn(session)?.takeIf { row ->
        row.messageIdHex == shown.rowId && row.agentItem?.session == shown.session && row.agentItem?.turn == turn
    }
}

/**
 * The turn [session] is working on, or null when its newest one has ended or the session is closed. Without a name it
 * is the agent's newest turn, if that one names no session either. [find] gives the newest row of a type and session.
 */
internal fun AgentRowLookup.Look.runningTurn(
    session: String?,
    find: (itemType: String, session: String?) -> TimelineMessageRecordFfi? = { type, name -> newest(type, name) },
): TimelineMessageRecordFfi? {
    val row = find(AGENT_TURN_ITEM, session)
    val item = row?.agentItem?.takeIf { it.isOpen && it.session?.takeIf(String::isNotBlank) == session }
    // Hermes has one session per sender. A session row may be missing from the local history.
    val current = item?.session?.takeIf(String::isNotBlank)?.let { find(AGENT_SESSION_ITEM, it)?.agentItem }
    return row?.takeIf { item != null && current?.isOpen != false }
}

/** Running and waiting items still accept their controls. */
internal val AgentItemFfi.isOpen: Boolean
    get() = state == AgentItemStateFfi.RUNNING || state == AgentItemStateFfi.WAITING

/** True for session items that are neither deleted nor invalidated. */
internal fun TimelineMessageRecordFfi.isUsableAgentSession(): Boolean = isUsableAgentItem(AGENT_SESSION_ITEM)

/** True for session and turn items that are neither deleted nor invalidated. */
internal fun TimelineMessageRecordFfi.isUsableAgentWork(): Boolean {
    val isSession = isUsableAgentItem(AGENT_SESSION_ITEM)
    return isSession || isUsableAgentItem(AGENT_TURN_ITEM)
}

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
