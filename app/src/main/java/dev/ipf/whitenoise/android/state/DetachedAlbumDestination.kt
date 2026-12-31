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
    private val onMismatch: ((String?) -> Unit)? = null,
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
    suspend fun requireOriginal(current: String) {
        val resolved = checkNotNull(resolve()) { "Cannot verify the original chat" }
        if (current != group || resolved.isStitchedSuccessorOf(group) || resolved.isRetired) {
            reject(resolved.groupIdHex.takeIf { resolved.isStitchedSuccessorOf(group) })
        }
    }

    /** Disbanding can be temporary. Only a retired original or a joined replacement ends the send. */
    suspend fun onConfirmedMiss(failure: MarmotKitException) {
        when (failure) {
            is MarmotKitException.MessageDraftRevisionConflict -> reject()
            is MarmotKitException.GroupDisbanding -> {
                val resolved = resolve() ?: return
                if (resolved.isStitchedSuccessorOf(group)) reject(resolved.groupIdHex)
                if (resolved.isRetired) reject()
            }
            else -> Unit
        }
    }

    /** Albums have a journal watcher. Replies return their words directly after a definite refusal. */
    fun reject(successor: String? = null): Nothing {
        onMismatch?.invoke(successor)
        throw OptimisticSendCancelledException()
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
        val original = checkNotNull(revision)
        try {
            marmot.saveMessageDraftInputsIfRevision(account, original, savedText, reply, emptyList())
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
    publish: suspend (MessageDraftRevisionFfi?) -> LocalSendAcceptanceFfi,
): SendSummaryFfi {
    val destination = retained.detachedAlbum
    return admitLocalSend(account, group, token, onConfirmedMiss = { destination?.onConfirmedMiss(it) }) {
        if (destination == null) publish(null) else destination.publishBound(this, account, publish)
    }
}
