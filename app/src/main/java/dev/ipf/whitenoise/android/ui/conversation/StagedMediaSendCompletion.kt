package dev.ipf.whitenoise.android.ui.conversation

/** Separates one UI attempt result from the logical send's eventual, identity-checked shelf cleanup. */
internal class StagedMediaSendCompletion(
    private val onAccepted: () -> Unit,
    private val onRejected: () -> Unit,
    private val onSettled: (lateSettlement: Boolean) -> Unit,
) {
    private var reported = false
    private var settled = false

    /** Durable success can follow a rejected attempt via bubble Retry, but never reports that attempt twice. */
    fun accept() {
        val lateSettlement = reported
        if (!settled) {
            settled = true
            onSettled(lateSettlement)
        }
        if (!reported) {
            reported = true
            onAccepted()
        }
    }

    /** Releases the attempt's claim once while preserving the logical send's separate completion owner. */
    fun reject() {
        if (!reported) {
            reported = true
            onRejected()
        }
    }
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
