package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The mounted composer's attachment-aware send, offered to senders that do not go through the composer.
 *
 * Staged media and documents live in the conversation screen, so a sender that only has draft text
 * (dictation) would publish a text-only message and leave the attachments behind. Such a sender asks
 * [hasStagedAttachments] first and, when true, sends the complete message through [sendWithCaption].
 *
 * @param hasStaged whether the composer currently holds attachments that an ordinary Send would carry.
 * @param isBusy whether the composer is still preparing attachments or already sending a batch, in
 *   which case an ordinary Send is ignored and this one must refuse rather than race it. This is only an
 *   early refusal off the main thread, so [dispatch] must still claim the send itself (see
 *   [StagedAttachmentSendClaim]), because a send can start between this check and the dispatch.
 * @param dispatch starts the composer's own attachment send on the main thread and reports whether it was
 *   accepted, reporting false without sending when another send already owns the shelf. It claims the handover
 *   it is given right before the first message is published and sends nothing once that is refused.
 */
internal class StagedAttachmentSender(
    private val hasStaged: () -> Boolean,
    private val isBusy: () -> Boolean,
    private val dispatch: (caption: String, handover: StagedSendHandover, onResult: (Boolean) -> Unit) -> Unit,
) {
    /** Whether an ordinary Send from this composer would carry staged attachments. */
    fun hasStagedAttachments(): Boolean = hasStaged()

    /**
     * Sends the staged attachments with [caption] as one message.
     *
     * Returns true once the message is visibly pending, after calling [onPendingShown], and false when
     * nothing was published (busy, nothing staged, or rejected) so the caller can keep its draft. The
     * [isBusy] check here is a fast refusal, the authoritative claim is taken inside [dispatch] on the main thread.
     * [claimHandover] can still refuse the send while its attachments are being prepared.
     */
    suspend fun sendWithCaption(
        caption: String,
        claimHandover: () -> Boolean = { true },
        onPendingShown: () -> Unit,
    ): Boolean = sendWithCaption(caption, StagedSendHandover(claimHandover, onPendingShown))

    /** Keep the original words separate from the outgoing translation for a mounted send. */
    suspend fun sendDictation(request: ConversationDictationSendRequest): Boolean {
        val handover = StagedSendHandover(request.beginDispatch, request.onPendingShown, request.awaitDispatchAdmission)
        handover.dictatedCaption =
            request.reservedRevision()?.let { revision ->
                MountedDictatedCaption(
                    request.accountRef,
                    request.groupIdHex,
                    revision,
                    request.recoveryText,
                    request.onDraftRestored,
                )
            }
        return sendWithCaption(request.payload, handover)
    }

    /** Keep a detached caption's wait and claim together until the shelf is ready. */
    internal suspend fun sendWithCaption(
        request: ConversationDictationSendRequest,
        claim: () -> Boolean,
    ): Boolean =
        sendWithCaption(
            request.payload,
            StagedSendHandover(claim, request.onPendingShown, request.awaitDispatchAdmission),
        )

    /** Start the shelf claim on Main and report the first visible row exactly once. */
    private suspend fun sendWithCaption(
        caption: String,
        handover: StagedSendHandover,
    ): Boolean {
        if (!hasStaged() || isBusy()) return false
        val result = CompletableDeferred<Boolean>()
        // The composer's send touches Compose state, so it starts on the main thread like a Send tap.
        withContext(Dispatchers.Main.immediate) {
            dispatch(caption, handover) { accepted ->
                if (accepted) handover.published()
                result.complete(accepted)
            }
        }
        return result.await()
    }
}

/**
 * The single point where a staged send stops being recallable, shared by every message the send publishes.
 *
 * Preparing attachments takes time, so whoever asked for the send may take it back until [claim] succeeds.
 * All calls belong on the main thread.
 */
internal class StagedSendHandover(
    private val claimHandover: () -> Boolean = { true },
    private val onPublished: () -> Unit = {},
    private val awaitHandoverAdmission: suspend () -> Boolean = { true },
) {
    /** Original chat captured by a detached reply before the composer stages its file inputs. */
    var detachedReply: DetachedAlbumDestination? = null

    /** Only the mounted non-reply caption row takes these words after claiming the draft. */
    var dictatedCaption: MountedDictatedCaption? = null

    private var claimed: Boolean? = null
    private var reported = false

    /** Waits before the first claim. A batch that already owns its send uses the existing decision. */
    suspend fun awaitAdmission(): Boolean = claimed ?: awaitHandoverAdmission()

    /** Keeps queue ownership current across a pending App Lock probe. */
    suspend fun claimAfterAdmission(isCurrent: () -> Boolean): Boolean = awaitAdmission() && isCurrent() && claim()

    /** Asks the owner once; later messages of the same send share that answer. */
    fun claim(): Boolean = claimed ?: claimHandover().also { claimed = it }

    /** Reports the first message that is visibly pending, even while its upload still runs. */
    fun published() {
        if (reported) return
        reported = true
        onPublished()
    }
}
