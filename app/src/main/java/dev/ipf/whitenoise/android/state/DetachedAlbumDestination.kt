package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SendSummaryFfi

/** A detached album stays bound to the original draft even if MDK starts following a chat upgrade. */
internal class DetachedAlbumDestination(
    private val group: String,
    private val revision: MessageDraftRevisionFfi?,
    private val savedText: String,
    private val reply: String?,
    private val recovery: DetachedReplyRecovery? = null,
    private val resolve: suspend () -> AppGroupRecordFfi?,
) {
    /** A redirect found during preparation belongs to the pre-dispatch notice owner until the send is claimed. */
    var redirectedBeforeClaim: String? = null
        private set

    /** Reject a migrated draft before matching or changing any of its rows. */
    fun ownsDraft(selectedGroup: String): Boolean {
        if (selectedGroup.equals(group, ignoreCase = true)) return true
        redirectedBeforeClaim = selectedGroup
        return false
    }

    /** Check before transfer and publication. An unavailable lookup leaves the send retryable. */
    suspend fun requireOriginal(
        controller: ConversationController,
        key: String,
    ) {
        val resolved = resolve()
        // Cancel can withdraw the row while this lookup is suspended, before any network transfer.
        controller.requireOptimisticSendNotCancelled(key)
        checkNotNull(resolved) { "Cannot verify the original chat" }
        if (controller.group.groupIdHex != group || resolved.isStitchedSuccessorOf(group) || resolved.isRetired) {
            val successor = resolved.groupIdHex.takeIf { resolved.isStitchedSuccessorOf(group) }
            reject(successor, retired = resolved.isRetired || successor != null)
        }
    }

    /** A failed transfer can skip the final destination check. Keep Retry until retirement is confirmed. */
    fun deferRecovery(token: String) {
        recovery?.let { it.notices.defer(it, token) }
    }

    /** Disbanding can be temporary. Only a retired original or a joined replacement ends the send. */
    suspend fun onConfirmedMiss(
        failure: MarmotKitException,
        token: String,
    ) {
        if (failure is MarmotKitException.MessageDraftRevisionConflict) {
            // The draft can move after the revision advance, inside native reply admission.
            if (recovery != null) rejectIfRetired()
            reject()
        }
        if (failure is MarmotKitException.GroupDisbanding) rejectIfRetired()
        // A retryable refusal (including a stale upload epoch) can precede a later chat upgrade.
        deferRecovery(token)
    }

    /** Only the original chat's authoritative lookup can identify its joined successor. */
    private suspend fun rejectIfRetired() {
        val resolved = resolve() ?: return
        if (resolved.isStitchedSuccessorOf(group)) reject(resolved.groupIdHex, retired = true)
        if (resolved.isRetired) reject(retired = true)
    }

    /** Albums have a journal watcher. Replies return their words directly after a definite refusal. */
    private fun reject(
        successor: String? = null,
        retired: Boolean = false,
    ): Nothing {
        recovery?.let { it.notices.settle(it, retired, successor) }
        throw OptimisticSendCancelledException()
    }

    /** Abandon the pending check when the failed upload is discarded or the send is accepted. */
    fun stopChecking() {
        recovery?.let { it.notices.withdraw(it) }
    }

    /**
     * MDK checks a prepared snapshot's revision owner inside admission, after resolving the lineage head.
     * The album owns a snapshot, not the entire draft. Advance the exact original revision with its own
     * text and reply, retaining every attachment (including stored files) via the input-save API. If the
     * draft already moved, leave it alone. The old revision can now guard the group without consuming the
     * shelf, overwriting newer typing or persisting the translated caption. [publish] only borrows the
     * revision for this call because the album needs it again on Retry.
     */
    suspend fun publishBound(
        marmot: MarmotInterface,
        account: String,
        publish: suspend (MessageDraftRevisionFfi) -> LocalSendAcceptanceFfi,
    ): LocalSendAcceptanceFfi {
        recovery?.let { if (!it.notices.withdraw(it)) throw OptimisticSendCancelledException() }
        val original = checkNotNull(revision)
        try {
            val saved = marmot.saveMessageDraftInputsIfRevision(account, original, savedText, reply, emptyList())
            recovery?.reserved = saved.draft
        } catch (_: MarmotKitException.MessageDraftRevisionConflict) {
            // Already superseded. Never retry the save against a more recent draft.
        }
        return publish(original)
    }
}

/** Native ownership always wins. Only a definite rejection can return a detached caption to its owner. */
internal suspend fun MarmotInterface.admitPreparedSelection(
    account: String,
    group: String,
    retained: RetainedMediaUpload,
    token: String,
    onCollectionMiss: () -> Unit = {},
    publish: suspend (MessageDraftRevisionFfi?) -> LocalSendAcceptanceFfi,
): SendSummaryFfi {
    val destination = retained.detachedAlbum
    val miss: suspend (MarmotKitException) -> Unit = { failure ->
        if (retained.dictatedCaption != null) retained.admissionDispatched = false
        // A retirement can throw cancellation below. Let its watcher see the definite miss first.
        if (destination != null && retained.draftHandling == RetainedDraftHandling.COLLECTION_CHUNK) {
            onCollectionMiss()
            retained.admissionDispatched = false
        }
        destination?.onConfirmedMiss(failure, token)
    }
    return admitLocalSend(account, group, token, onConfirmedMiss = miss) {
        if (destination == null) publish(null) else destination.publishBound(this, account, publish)
    }
}
