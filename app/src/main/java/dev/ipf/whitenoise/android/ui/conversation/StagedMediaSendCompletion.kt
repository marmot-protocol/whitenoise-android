package dev.ipf.whitenoise.android.ui.conversation

/** Separates one UI attempt result from the logical send's eventual, identity-checked shelf cleanup. */
internal class StagedMediaSendCompletion(
    private val onAccepted: () -> Unit,
    private val onRejected: () -> Unit,
    private val onSettled: (lateSettlement: Boolean) -> Unit,
) {
    private var reported = false
    private var settled = false
    private var canClearLateDraft: () -> Boolean = { true }

    /** Attaches the late-retry draft ownership guard without altering trailing-lambda construction sites. */
    fun withLateDraftGuard(guard: () -> Boolean): StagedMediaSendCompletion = apply { canClearLateDraft = guard }

    /** Durable success can follow a rejected attempt via bubble Retry, but never reports that attempt twice. */
    fun accept() {
        acceptAndShouldClearDraft()
    }

    /**
     * Settles the logical send and reports whether it still owned the composer draft, shelf, and reply selection so
     * a late bubble Retry never deletes a draft the user kept for a modified shelf or different reply target.
     */
    fun acceptAndShouldClearDraft(): Boolean {
        val lateSettlement = reported
        if (!settled) {
            settled = true
            onSettled(lateSettlement)
        }
        if (!reported) {
            reported = true
            onAccepted()
        }
        return !lateSettlement || canClearLateDraft()
    }

    /** Releases the attempt's claim once while preserving the logical send's separate completion owner. */
    fun reject() {
        if (!reported) {
            reported = true
            onRejected()
        }
    }
}

/** Builds a [StagedMediaSendCompletion] that gates late draft cleanup on both admission and reply version. */
@Suppress("LongParameterList") // Completion callbacks, admission guard, and captured reply version.
internal fun ConversationMediaSender.stagedSendCompletion(
    onAccepted: () -> Unit,
    onRejected: () -> Unit,
    onSettled: (lateSettlement: Boolean) -> Unit,
    admission: StagedSendAdmission,
    replyTarget: String?,
    replyVersion: Long,
): StagedMediaSendCompletion =
    StagedMediaSendCompletion(onAccepted, onRejected, onSettled).withLateDraftGuard {
        admission.canClearLateDraft() && (replyTarget == null || controller.replySelectionVersion == replyVersion)
    }

/** Settlement guard for a staged send: shelf ownership always applies; draft/reply ownership guards late retry. */
internal class StagedSendSettlement(
    private val sameDraftAndReply: () -> Boolean,
    private val sameShelfOwner: () -> Boolean,
) : () -> Boolean {
    override operator fun invoke(): Boolean = sameShelfOwner()

    /** True when the shelf still belongs to this send, plus draft and reply ownership on [lateSettlement]. */
    operator fun invoke(lateSettlement: Boolean): Boolean = sameShelfOwner() && (!lateSettlement || sameDraftAndReply())
}
