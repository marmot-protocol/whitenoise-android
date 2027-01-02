package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One admitted dictation send; true once the transport accepts it. */
internal typealias ConversationDictationSend = suspend (ConversationDictationSendRequest) -> Boolean

/** Keep the dictated words for recovery and recheck translation ownership at handover. */
internal fun ConversationDictationSend.withTranslatedPayload(
    text: String,
    translationStillCurrent: () -> Boolean,
    awaitTranslationAdmission: suspend () -> Boolean,
): ConversationDictationSend =
    { request ->
        val guarded =
            request.translated(text).copy(
                awaitDispatchAdmission = { awaitTranslationAdmission() && translationStillCurrent() },
                dispatchAdmissionIsCurrent = translationStillCurrent,
                beginDispatch = { translationStillCurrent() && request.beginDispatch() },
            )
        guarded.awaitDispatchAdmission() && this(guarded)
    }

/**
 * Owns the immutable send claim until admission, rejection or pending transport.
 *
 * A launched Send stays recallable: it may reserve the captured draft, but only the handover — the frame the
 * pending message is added, or the first MDK send call without a mounted chat — makes it final.
 */
internal class ConversationDictationCompletionDispatchOwner(
    private val recovery: () -> ConversationDictationDraftRecovery,
) {
    /** The session whose message has been handed over, so nothing can recall it any more. */
    var dispatchedSessionId by mutableStateOf<Long?>(null)
        private set
    private var sendJob: Job? = null
    private var dispatchClaim: ConversationDictationDispatchClaim? = null
    private var blockedNoticeAttemptedSession: Long? = null
    private var blockedNoticePublishedSession: Long? = null

    /** True from the start of a Send until its outcome, whether or not it has been handed over. */
    val launched: Boolean
        get() = dispatchClaim != null

    /** True while a launched Send holds the captured draft, so the draft store no longer shows that text. */
    val holdsDraft: Boolean
        get() = dispatchClaim?.emptiedRevision != null

    /** Clears the publication outcome before a new Send. */
    fun resetBlockedNotice() {
        blockedNoticeAttemptedSession = null
        blockedNoticePublishedSession = null
    }

    /** Publishes once for the current Send gesture and reports whether the top notice owns its announcement. */
    fun publishBlockedNoticeOnce(
        sessionId: Long,
        publish: () -> Unit,
    ): Boolean {
        if (blockedNoticeAttemptedSession != sessionId) {
            blockedNoticeAttemptedSession = sessionId
            blockedNoticePublishedSession = null
            if (runCatching(publish).isSuccess) blockedNoticePublishedSession = sessionId
        }
        return blockedNoticePublishedSession == sessionId
    }

    fun finishDispatch() {
        dispatchClaim = null
    }

    fun clearDispatchOwnership() {
        dispatchClaim = null
        dispatchedSessionId = null
    }

    internal data class DispatchContext(
        val sessionId: Long,
        val target: ConversationDictationTarget,
        val request: ConversationDictationSendRequest,
        val admissionTarget: ConversationDictationTarget,
    )

    /**
     * [prepare] runs before the [timeoutMillis] handoff deadline starts, under its own bounds such as
     * the translation provider's, and returns the send it admits. Null or a failure retains the draft.
     */
    internal data class Transport(
        val timeoutMillis: Long,
        val prepare: suspend (ConversationDictationSendRequest) -> ConversationDictationSend?,
    )

    internal data class DispatchGuards(
        val currentSessionId: () -> Long?,
        val processing: () -> Boolean,
        val emptyDraft: (ConversationDictationTarget) -> Long?,
        val restoreDraft: (ConversationDictationTarget, Long?) -> Long?,
    )

    internal data class DispatchOutcomes(
        val onHandedOver: () -> Unit = {},
        val onPending: (ConversationDictationDispatchClaim) -> Unit,
        val onAccepted: (ConversationDictationDispatchClaim) -> Unit,
        val onRetained: (ConversationDictationDispatchClaim, Boolean?) -> Unit,
        val onSeparateNotice: () -> Unit = {},
        val onDraftRestored: () -> Unit = {},
    )

    internal data class DispatchCallbacks(
        val guards: DispatchGuards,
        val outcomes: DispatchOutcomes,
    )

    /** Withdraws a Send that was not handed over and returns the claim whose captured draft is still owed. */
    fun recall(): ConversationDictationDispatchClaim? {
        val claim = dispatchClaim?.takeIf { dispatchedSessionId == null }
        if (claim != null) cancelBeforeTransport()
        return claim
    }

    fun cancelBeforeTransport() {
        dispatchClaim = null
        sendJob?.cancel()
        sendJob = null
    }

    /** Releases the dispatch claim and notice ownership when the controller resets. */
    fun reset() {
        cancelBeforeTransport()
        dispatchedSessionId = null
        resetBlockedNotice()
    }

    /** One immutable dispatch claim owns admission, pre-transport rollback and terminal outcome. */
    fun launchDispatch(
        scope: CoroutineScope,
        context: DispatchContext,
        transport: Transport,
        callbacks: DispatchCallbacks,
    ) {
        val claim = ConversationDictationDispatchClaim(context.admissionTarget)
        dispatchClaim = claim
        val guardedRequest = guardedRequest(context, callbacks.guards, callbacks.outcomes, claim)
        sendJob =
            scope.launch(start = CoroutineStart.LAZY) {
                if (callbacks.guards.currentSessionId() != context.sessionId) return@launch
                try {
                    val send = transport.prepareOrNull(guardedRequest)
                    // A handoff timeout stays null (unknown); only a prepare that admits nothing is a plain refusal.
                    val accepted =
                        if (send == null) {
                            false
                        } else {
                            sendDictationUntilHandoff(transport.timeoutMillis, guardedRequest, send)
                        }
                    if (dispatchClaim !== claim ||
                        callbacks.guards.currentSessionId() != context.sessionId ||
                        !callbacks.guards.processing()
                    ) {
                        return@launch
                    }
                    if (accepted == true) {
                        callbacks.outcomes.onAccepted(claim)
                    } else {
                        callbacks.outcomes.onRetained(claim, accepted)
                    }
                } finally {
                    if (dispatchClaim === claim &&
                        callbacks.guards.currentSessionId() == context.sessionId &&
                        callbacks.guards.processing()
                    ) {
                        callbacks.outcomes.onRetained(claim, null)
                    }
                }
            }
        sendJob?.start()
    }

    /** Binds [context]'s request to [claim], so a recalled or replaced Send can neither reserve nor hand over. */
    private fun guardedRequest(
        context: DispatchContext,
        guards: DispatchGuards,
        outcomes: DispatchOutcomes,
        claim: ConversationDictationDispatchClaim,
    ): ConversationDictationSendRequest {
        val sessionId = context.sessionId
        val claimIsCurrent = { dispatchClaim === claim && guards.currentSessionId() == sessionId }
        val unclaimed = { claimIsCurrent() && dispatchedSessionId == null }
        val reserve = { unclaimed() && reserveDraft(context, guards, claim) }
        return context.request.copy(
            onDraftRestored = outcomes.onDraftRestored,
            onTextSendSettled = { durablyAccepted ->
                val outcome = if (durablyAccepted) "durably_accepted" else "terminal_failure"
                // The next dictation may already be active when this transport finishes.
                conversationDictationDiagnostic("event=send_outcome outcome=$outcome session=$sessionId")
            },
            reserveDispatch = reserve,
            reservedRevision = { claim.emptiedRevision },
            takeForNotice = {
                val current = unclaimed()
                if (current) {
                    // Rollback through the old id could write the replacement draft a second time.
                    dispatchClaim = null
                    sendJob = null
                    outcomes.onSeparateNotice()
                }
                current
            },
            beginDispatch = {
                reserve().also { handedOver ->
                    if (handedOver) {
                        dispatchedSessionId = sessionId
                        outcomes.onHandedOver()
                    }
                }
            },
            onDispatchRejectedBeforeTransport = {
                // After the handover MDK may already own the message, so the send can only end as unconfirmed.
                if (unclaimed() && claim.emptiedRevision != null) rejectBeforeTransport(context, guards, claim)
            },
            onPendingShown = {
                if (claimIsCurrent() && dispatchedSessionId == sessionId) {
                    // Pending transport outlives dictation teardown.
                    sendJob = null
                    outcomes.onPending(claim)
                }
            },
        )
    }

    /** Empties the captured draft once for [claim]; a draft that changed first refuses the send. */
    private fun reserveDraft(
        context: DispatchContext,
        guards: DispatchGuards,
        claim: ConversationDictationDispatchClaim,
    ): Boolean {
        if (claim.emptiedRevision != null) return true
        claim.emptiedRevision = guards.emptyDraft(context.admissionTarget)
        claim.emptiedRevision?.let {
            recovery().updateDispatch(context.sessionId, context.target, clearedRevision = it)
        }
        return claim.emptiedRevision != null
    }

    /** Gives the captured draft back because nothing reached the transport. */
    private fun rejectBeforeTransport(
        context: DispatchContext,
        guards: DispatchGuards,
        claim: ConversationDictationDispatchClaim,
    ) {
        conversationDictationDiagnostic("event=send_outcome outcome=rejected_before_transport")
        claim.restoredRevision = guards.restoreDraft(context.admissionTarget, claim.emptiedRevision)
        // A temporarily unavailable host write still owes restoration of this exact clear.
        // Retained completion transfers the revision into the existing recovery owner.
        if (claim.restoredRevision != null) claim.emptiedRevision = null
        recovery().updateDispatch(context.sessionId, context.target, restoredRevision = claim.restoredRevision)
    }
}

/** Prepares the send for [request]; null when preparation fails. */
private suspend fun ConversationDictationCompletionDispatchOwner.Transport.prepareOrNull(
    request: ConversationDictationSendRequest,
): ConversationDictationSend? =
    runCatchingCancellable {
        prepare(request)
    }.getOrNull()

/** Conditional empty write of [admissionTarget]'s draft and its reversible pre-transport restoration. */
internal class ConversationDictationDispatchClaim(
    val admissionTarget: ConversationDictationTarget,
    var emptiedRevision: Long? = null,
    var restoredRevision: Long? = null,
) {
    fun recoveredTarget(target: ConversationDictationTarget): ConversationDictationTarget =
        target.copy(capturedDraftRevision = restoredRevision ?: target.capturedDraftRevision)
}
