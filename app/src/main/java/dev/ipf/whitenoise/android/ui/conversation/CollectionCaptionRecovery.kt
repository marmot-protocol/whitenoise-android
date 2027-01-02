package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.LiveCollectionCaption
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.captureDraftForSend
import dev.ipf.whitenoise.android.state.resumedWithout
import dev.ipf.whitenoise.android.state.shouldAcceptMediaUploadForAccount
import dev.ipf.whitenoise.android.state.taggedCaptionDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val CAPTION_FLUSH_MS = 1_000L
private const val UNVERIFIED_CAPTION = "unverified"

/** An operation retaining photos outside the draft needs a way to recognize its caption after process death. */
internal suspend fun bindCollectionCaptionToDraft(
    state: WhiteNoiseAppState,
    operation: AttachmentCollectionOperation,
): AttachmentCollectionOperation {
    val live = operation.liveCaption ?: return operation
    if (operation.ownedByComposerDraft || live.text.isNullOrBlank()) return operation
    val save = state.savedCaption(operation, live.draftClear)?.takeIf { it.content.trim() == live.text }
    // Live sending may proceed from memory. Never silently drop the caption after a failed initial read.
    return operation.copy(draftCaptionProof = save?.proofFor(operation) ?: UNVERIFIED_CAPTION)
}

/**
 * Resume only borrows an unchanged native caption for an unsettled carrier. A missing or edited save leaves
 * the photos paused. The normal send path still records its own acceptance receipt before native admission.
 */
internal suspend fun recoverSavedCollectionCaption(
    state: WhiteNoiseAppState,
    operation: AttachmentCollectionOperation,
): AttachmentCollectionOperation? {
    val proof = operation.draftCaptionProof ?: return operation
    if (operation.liveCaption != null || operation.chunks.none { it.carriesCaption && !it.state.isSettled }) {
        return operation
    }
    if (proof == UNVERIFIED_CAPTION) return null
    val clear = state.captureDraftForSend(operation.accountRef, operation.groupIdHex)
    val save = state.savedCaption(operation, clear) ?: return null
    return operation
        .takeIf { save.proofFor(it) == proof }
        ?.copy(liveCaption = LiveCollectionCaption(save.content.trim(), clear))
}

/** Read text without hydrating media. A newer editor generation or a pending translation cannot clear this save. */
private suspend fun WhiteNoiseAppState.savedCaption(
    operation: AttachmentCollectionOperation,
    clear: DraftSendClearToken?,
): MessageDraftFfi? {
    val account = operation.accountRef
    val group = operation.groupIdHex
    val owner = clear?.takeIf { it.accountRef == account && it.groupIdHex == group && it.translationEdit == null }
    if (owner == null) return null
    withTimeoutOrNull(CAPTION_FLUSH_MS) { composerDraftExpansionBridge.flushText(account, group) } ?: return null
    val saved = messageDraftRepository.draftWithBodiesOf(account, group, emptySet()).getOrNull() ?: return null
    val editing = owner.recoveryDraft?.textFieldValue?.text
    return saved.takeIf {
        it.groupIdHex == group &&
            it.replyToMessageIdHex == null &&
            (editing == null || editing == it.content) &&
            messageDraftRepository.coordinated.isTextCurrent(account, group, owner.generation)
    }
}

/** Include the exact text as saves within one millisecond can share timestamps. Scope the digest to this send. */
private fun MessageDraftFfi.proofFor(operation: AttachmentCollectionOperation): String =
    taggedCaptionDigest("${operation.id}:$createdAtMs:$updatedAtMs", content)

/** Keep the results of native token checks even if a changed draft prevents sending, so Discard remains usable. */
internal suspend fun WhiteNoiseAppState.resumeWithSavedCaption(
    paused: AttachmentCollectionOperation,
    reconciled: AttachmentCollectionOperation,
    sessionEpoch: Long,
): AttachmentCollectionOperation? {
    val ready = recoverSavedCollectionCaption(this, reconciled)
    val current =
        shouldAcceptMediaUploadForAccount(paused.accountRef, sessionEpoch, activeAccountRef, mediaUploadSessionEpoch())
    val registry = attachmentCollections
    if (!current || registry.operations.value[paused.id] != paused) return null
    val next = ready?.resumedWithout(ready.unrecoverableItemIds, 1, registry.now()) ?: reconciled
    val updated =
        withContext(Dispatchers.IO) {
            registry.update(paused.id) { if (it == paused) next else it }
        }
    if (updated !== next) return null
    if (ready == null) {
        if (next.needsStoredDraftCleanup) finishCollectionDraftCleanup(next.id)
        present(R.string.error_try_again)
        return null
    }
    return next
}
