package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.withStoredDraftAdmission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Recovers this conversation's journaled operations after the process ended. An operation MDK accepted no
 * chunk of is dropped: the composer's native draft still owns that selection and caption, and sending it
 * from here too would duplicate it. Any other is shown paused, naming the items that can no longer be read.
 */
internal suspend fun WhiteNoiseAppState.restoreCollectionOperations(
    accountRef: String,
    groupIdHex: String,
    readable: (String) -> Boolean,
    tokenStatus: suspend (String) -> CollectionTokenStatus? = mdkCollectionTokenStatus(accountRef, groupIdHex),
) {
    withStoredDraftAdmission(accountRef, groupIdHex) {
        val registry = attachmentCollections
        registry.operations.value.values
            .filter { it.accountRef == accountRef && it.groupIdHex == groupIdHex && it.needsStoredDraftCleanup }
            .forEach { finishCollectionDraftCleanup(it.id) }
        withContext(Dispatchers.IO) { registry.journaledFor(accountRef, groupIdHex) }.forEach { journaled ->
            restoreCollectionOperation(journaled, readable, tokenStatus)
        }
    }
}

/** Reconciles the native send tokens and retains accepted records until any selected-draft cleanup succeeds. */
private suspend fun WhiteNoiseAppState.restoreCollectionOperation(
    journaled: AttachmentCollectionOperation,
    readable: (String) -> Boolean,
    tokenStatus: suspend (String) -> CollectionTokenStatus?,
) {
    val registry = attachmentCollections
    val admission = registry.admissions.begin(journaled.accountRef, journaled.groupIdHex)
    try {
        val statuses = collectionTokenStatuses(journaled, { false }, tokenStatus)
        val reconciled = journaled.withTokenStatuses(statuses, registry.now())
        // A token MDK could not be asked about may already be sent, so its record is kept for another try.
        val unresolved = CollectionTokenStatus.UNRESOLVED in statuses.values
        val unrecoverable =
            withContext(Dispatchers.IO) {
                reconciled.items
                    .filter { !it.state.isSettled && (it.uri.isBlank() || !readable(it.uri)) }
                    .mapTo(linkedSetOf()) { it.id }
            }
        val restored = reconciled.copy(paused = true, unrecoverableItemIds = unrecoverable)
        if (!registry.adopt(restored, admission)) return
        when {
            reconciled.needsStoredDraftCleanup -> finishCollectionDraftCleanup(reconciled.id)
            !unresolved && (reconciled.ownedByComposerDraft || reconciled.nextChunk == null) -> {
                registry.discard(reconciled.id)
                if (journaled.items.any { it.storedDraft != null }) {
                    retainedConversationStates.recordNativeComposerCleanup(journaled.accountRef, journaled.groupIdHex)
                }
            }
        }
    } finally {
        registry.admissions.release(admission)
    }
}
