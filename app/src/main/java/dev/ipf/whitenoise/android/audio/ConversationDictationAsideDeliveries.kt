package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * One Send that left the session slot before it finished, so that a recording for another chat could be transcribed.
 *
 * It keeps the completion state of its own session: the membership check or the send that is still running, the claim
 * on its draft and its recovery receipt. Until [resume] is set, the send is still on its way.
 */
internal class ConversationDictationAsideDelivery(
    val sessionId: Long,
    val target: ConversationDictationTarget,
    val completion: ConversationDictationCompletionOwner,
    /** The reply of its composer changed, so the send must not go out under the reply it captured. */
    @Volatile var replyInvalidated: Boolean,
    /** The translation choice of its composer changed, so no translated text may go out. */
    @Volatile var translationInvalidated: Boolean,
) {
    /** The person lost this chat while the send was beside the slot. */
    var targetRemoved = false

    /**
     * The step that ends this send without delivering it, set once that is known. The failure it leads to is shown by
     * the controls of the session slot, so the step runs when the send is back there.
     */
    var resume: (() -> Unit)? by mutableStateOf(null)

    /** Whether the message was handed over and no confirmation came, so that it may have arrived all the same. */
    val unconfirmed: Boolean
        get() = resume != null && completion.dispatch.dispatchedSessionId == sessionId

    val key: ConversationDictationKey
        get() = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
}

/**
 * The sends that go on beside the session slot, oldest first.
 *
 * The slot transcribes one recording at a time. A dictation whose words are ready and that only has its Send left does
 * not need it, so it steps aside when a recording for another chat waits. One is beside the slot only while another
 * dictation has it: as soon as the slot is free and no recording can take it, the oldest comes back and ends there.
 */
internal class ConversationDictationAsideDeliveries {
    var all: List<ConversationDictationAsideDelivery> by mutableStateOf(emptyList())
        private set

    /** The session that came back to the slot last. The foreground service only protects it, it records nothing. */
    var returnedSessionId: Long? = null
        private set

    /** Whether no further send may leave the slot. */
    val full: Boolean
        get() = all.size >= MAX_ASIDE

    /** The send of [sessionId] while it is beside the slot. */
    fun of(sessionId: Long): ConversationDictationAsideDelivery? = all.firstOrNull { it.sessionId == sessionId }

    /** Whether a send for this chat is beside the slot, which a later recording for the chat has to wait for. */
    fun holds(key: ConversationDictationKey): Boolean = all.any { it.key == key }

    /** Puts a send beside the slot, behind the ones already there. */
    fun add(delivery: ConversationDictationAsideDelivery) {
        all = all + delivery
    }

    /** Forgets a send that was handed over or whose account is gone. */
    fun remove(delivery: ConversationDictationAsideDelivery) {
        all = all - delivery
    }

    /** Takes the send that goes back to the slot: one that already ended first, then the oldest. */
    fun takeNext(): ConversationDictationAsideDelivery? {
        val next = all.firstOrNull { it.resume != null } ?: all.firstOrNull() ?: return null
        all = all - next
        returnedSessionId = next.sessionId
        return next
    }

    internal companion object {
        /** As many as recordings can wait, since each of them can let one send step aside. */
        const val MAX_ASIDE = ConversationDictationFollowUpOwner.MAX_QUEUED
    }
}

/** The completion state of one session, bound to this controller's access to drafts and open edits. */
internal fun ConversationDictationController.newCompletionOwner() =
    ConversationDictationCompletionOwner(
        readDraft = { readTargetDraft(it) },
        writeDraft = { target, revision, value -> writeTargetDraft(target, revision, value) },
        completionWrite = { target, revision, value -> completeTargetDraft(target, revision, value) },
        translationLockGeneration = translationLockGeneration,
    )

/** The completion state of [sessionId]: its own while its send is beside the slot, the slot's otherwise. */
internal fun ConversationDictationController.completionOf(sessionId: Long): ConversationDictationCompletionOwner =
    asideDeliveries.of(sessionId)?.completion ?: completion

/** Whether [sessionId] still has a delivery to finish, in the session slot or beside it. */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.ownsDelivery(sessionId: Long): Boolean =
    state.sessionId == sessionId || asideDeliveries.of(sessionId) != null

/** Whether the person lost the chat that the delivery of [sessionId] belongs to. */
internal fun ConversationDictationController.deliveryTargetRemoved(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.targetRemoved ?: draftTargetRemoved

/** Whether the reply captured by [sessionId] no longer matches its composer, so its Send fails closed. */
internal fun ConversationDictationController.replyInvalidatedFor(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.replyInvalidated ?: (originReplyInvalidatedSessionId == sessionId)

/** Whether the translation choice captured by [sessionId] was changed, so its Send fails closed. */
internal fun ConversationDictationController.translationInvalidatedFor(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.translationInvalidated ?: (originTranslationInvalidatedSessionId == sessionId)

/** Whether the slot holds a send that came back from beside it and is still on its way. */
internal val ConversationDictationController.returnedSendInSlot: Boolean
    get() = state is ConversationDictationState.Processing && state.sessionId == asideDeliveries.returnedSessionId

/** The cancelled session no longer owns commands, but its recorder still needs the microphone registration. */
internal val ConversationDictationController.closingRecorder: Boolean
    get() = state is ConversationDictationState.Idle && foregroundLease.releaseDeferred

/** Promotion only protects an existing recording, failure or send. It must not open another recognizer. */
internal val ConversationDictationController.leaseOnlyProtects: Boolean
    get() = state is ConversationDictationState.Failed || returnedSendInSlot || closingRecorder

/**
 * The recording that takes the session slot next: the oldest whose chat has no send beside the slot, because that
 * message has to arrive first. [busy] is the chat of a dictation that is about to step aside. None while the queue is
 * held.
 */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.nextFollowUp(
    busy: ConversationDictationKey? = null,
): ConversationDictationFollowUpOwner.Pending? =
    followUp.head { it.key == busy || asideDeliveries.holds(it.key) }

/** Whether the Send of [sessionId] can still end: it is being processed in the slot, or goes on beside it. */
internal fun ConversationDictationController.sendUnderWay(sessionId: Long): Boolean =
    asideDeliveries.of(sessionId)?.let { it.resume == null } ?: (state is ConversationDictationState.Processing)

/**
 * Whether a recording waits that a failure in the slot has to make way for: one that can take the slot now, or one
 * whose chat has a send beside the slot that already ended and only needs the slot to say so.
 */
internal fun ConversationDictationController.recordingNeedsSlot(): Boolean =
    followUp.head { pending -> asideDeliveries.all.any { it.key == pending.key && it.resume == null } } != null

/**
 * Whether the chat's own Send has to wait for a dictated message beside the slot: one that is still on its way, as
 * while it had the slot, or one that was handed over without a confirmation. The words of the latter are back in the
 * draft, and sending them again could deliver the message twice, so Send waits until the warning was shown in the slot
 * and dismissed there. A send that was refused holds nothing, its words can be sent at once.
 */
internal fun ConversationDictationController.dictatedSendHoldsComposer(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    asideDeliveries.all.any {
        it.target.matchesConversation(accountRef, groupIdHex) && (it.resume == null || it.unconfirmed)
    }

/** Whether a send for this chat is beside the slot, so that no new dictation for the chat may overtake it. */
internal fun ConversationDictationController.sendBesideSlotFor(
    accountRef: String,
    groupIdHex: String,
): Boolean = asideDeliveries.holds(ConversationDictationKey.from(accountRef, groupIdHex))
