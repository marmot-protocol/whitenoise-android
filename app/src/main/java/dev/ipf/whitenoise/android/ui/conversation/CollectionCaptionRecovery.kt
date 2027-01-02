package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.prependAgentMention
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
private const val ADDRESS_ONLY = "address-only."

/** An operation retaining photos outside the draft needs a way to recognize its caption after process death. */
internal suspend fun bindCollectionCaptionToDraft(
    state: WhiteNoiseAppState,
    operation: AttachmentCollectionOperation,
): AttachmentCollectionOperation {
    val live = operation.liveCaption ?: return operation
    if (operation.ownedByComposerDraft || live.text.isNullOrBlank()) return operation
    if (live.draftText?.isBlank() == true && live.text == operation.followUpCaption) {
        return operation.copy(draftCaptionProof = ADDRESS_ONLY + taggedCaptionDigest(operation.id, live.text))
    }
    val save =
        state.savedCaption(operation, live.draftClear)?.takeIf {
            if (live.draftText != null) it.content == live.draftText else it.content.trim() == live.text
        }
    // Live sending may proceed from memory. Never silently drop the caption after a failed initial read.
    return operation.copy(draftCaptionProof = save?.bindProof(operation, live.text) ?: UNVERIFIED_CAPTION)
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
    if (proof.startsWith(ADDRESS_ONLY)) return operation.restoreAddressOnly(proof)
    val clear = state.captureDraftForSend(operation.accountRef, operation.groupIdHex)
    val save = state.savedCaption(operation, clear) ?: return null
    val outgoing = save.addressedCaption(operation, proof) ?: return null
    return operation.copy(
        liveCaption = LiveCollectionCaption(outgoing, clear, save.content),
        draftCaptionProof = save.bindProof(operation, outgoing),
    )
}

/** A synthesized Agent address never owns any text the user may have typed since Send. */
private fun AttachmentCollectionOperation.restoreAddressOnly(proof: String): AttachmentCollectionOperation? {
    val address = followUpCaption ?: return null
    if (proof != ADDRESS_ONLY + taggedCaptionDigest(id, address)) return null
    return copy(liveCaption = LiveCollectionCaption(address, draftClear = null, draftText = ""))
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

/** Keep the original exact-save proof for plain captions and additionally bind any transformed outgoing text. */
private fun MessageDraftFfi.proofFor(
    operation: AttachmentCollectionOperation,
    outgoing: String,
): String {
    val raw = taggedCaptionDigest("${operation.id}:$createdAtMs:$updatedAtMs", content)
    return if (outgoing == content.trim()) raw else taggedCaptionDigest(raw, outgoing)
}

/**
 * Only the removal of a claimed photo row can explain the new native timestamp. Keep a conditional digest
 * for a row that becomes visible after this read. It cannot match until recovery observes the row on disk.
 */
private fun MessageDraftFfi.bindProof(
    operation: AttachmentCollectionOperation,
    outgoing: String,
): String {
    val exact = proofFor(operation, outgoing)
    if (!operation.sentEarly) return exact
    val picks = operation.earlyPhotoRows()
    if (picks.isEmpty()) return exact
    val remaining = mediaAttachments.filterNot { it.id in picks }
    val cleaned = copy(mediaAttachments = remaining)
    val separator = if (remaining.size == mediaAttachments.size) LATE_PHOTO_PROOF else ":"
    return exact + separator + cleaned.afterRemovalProof(operation, outgoing)
}

/** Bind the surviving attachment IDs and original creation time as well as the exact draft and outgoing text. */
private fun MessageDraftFfi.afterRemovalProof(
    operation: AttachmentCollectionOperation,
    outgoing: String,
): String {
    val rows = mediaAttachments.joinToString { "${it.id.length}:${it.id}" }
    val raw = taggedCaptionDigest("${operation.id}:$createdAtMs:after-removal:$rows", content)
    return taggedCaptionDigest(raw, outgoing)
}

/** Never consult today's Agent selection. Only the original published string can satisfy the send's proof. */
internal fun MessageDraftFfi.addressedCaption(
    operation: AttachmentCollectionOperation,
    proof: String,
): String? {
    val exact = proof.substringBefore(':')
    val cleaned = proof.substringAfter(':', "")
    val candidates =
        sequence {
            yield(content.trim())
            for (source in listOf(content, content.trim()).distinct()) {
                for (npub in operation.followUpAgentMentions) {
                    yield(prependAgentMention(source, npub.removePrefix("@")).trim())
                }
            }
        }
    return candidates.firstOrNull { text ->
        proofFor(operation, text) == exact ||
            (operation.sentEarly && cleaned.isNotEmpty() && afterRemovalProof(operation, text) == cleaned)
    }
}

/**
 * Once the expected rows have gone, pin the new exact revision before the reopened composer can edit it.
 * If the process stopped between removal and this write, the same proof still works on the next reopen.
 */
internal suspend fun WhiteNoiseAppState.bindCleanedCollectionCaptions(
    account: String,
    group: String,
) {
    val registry = attachmentCollections
    val pending =
        registry.operations.value.values
            .filter { it.accountRef == account && it.groupIdHex == group && it.sentEarly }
            .filter { ':' in it.draftCaptionProof.orEmpty() && LATE_PHOTO_PROOF !in it.draftCaptionProof.orEmpty() }
    if (pending.isEmpty()) return
    val save = messageDraftRepository.draftWithBodiesOf(account, group, emptySet()).getOrNull() ?: return
    if (save.groupIdHex != group || save.replyToMessageIdHex != null) return
    for (operation in pending) {
        val proof = checkNotNull(operation.draftCaptionProof)
        val text = save.addressedCaption(operation, proof) ?: continue
        val refreshed = save.bindProof(operation, text).substringBefore(LATE_PHOTO_PROOF)
        if (refreshed != proof) {
            registry.updateDurably(operation.id) { if (it == operation) it.copy(draftCaptionProof = refreshed) else it }
        }
    }
}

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
