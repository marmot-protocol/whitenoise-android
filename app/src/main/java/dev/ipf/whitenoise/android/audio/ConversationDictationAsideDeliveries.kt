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
    var replyInvalidated: Boolean,
    /** The translation choice of its composer changed, so no translated text may go out. */
    var translationInvalidated: Boolean,
) {
    /** The person lost this chat while the send was beside the slot. */
    var targetRemoved = false

    /**
     * The step that ends this send without delivering it, set once that is known. The failure it leads to is shown by
     * the controls of the session slot, so the step runs when the send is back there.
     */
    var resume: (() -> Unit)? = null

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
