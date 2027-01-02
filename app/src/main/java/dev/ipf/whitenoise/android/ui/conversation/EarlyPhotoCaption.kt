package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot

/** An inactive cleanup digest cannot authorize a different timestamp on its own. */
internal const val LATE_PHOTO_PROOF = ":late:"

/** The native ids of the original picks, excluding rows deliberately taken from the saved shelf. */
internal fun AttachmentCollectionOperation.earlyPhotoRows(): Set<String> =
    items
        .filter { it.kind == CollectionItemKind.MEDIA && it.storedDraft == null }
        .mapTo(HashSet()) { stagedPhotoAttachmentId(accountRef, groupIdHex, it.id) }

/** Only a pick still owned by the composer may finish preparation or publish a native row. */
internal fun ConversationMediaDraftState.canPreparePhoto(
    slot: PendingMediaSlot,
    accountRef: String,
): Boolean = ownsActiveVisual(slot, accountRef) && !appState.earlySendOwnsPhoto(accountRef, groupIdHex, slot.id)

/** A preparation that waited for admission cannot put the collection's pick back into the composer. */
internal fun WhiteNoiseAppState.earlySendOwnsPhoto(
    account: String,
    group: String,
    slot: String,
): Boolean =
    attachmentCollections.operations.value.values.any { operation ->
        operation.sentEarly &&
            operation.accountRef == account &&
            operation.groupIdHex == group &&
            operation.items.any { it.id == slot && it.kind == CollectionItemKind.MEDIA && it.storedDraft == null }
    }

/**
 * A restored operation may see a native commit that the original caption read missed. Before deleting that
 * evidence, enable its cleanup digest only for an observed row of that send. The digest still binds the original
 * draft creation time, prose, outgoing address and every surviving attachment. A failed write leaves the row.
 */
internal suspend fun WhiteNoiseAppState.recordLatePhotoRows(
    account: String,
    group: String,
    saved: MessageDraftFfi,
): Boolean {
    val registry = attachmentCollections
    val stored = saved.mediaAttachments.mapTo(HashSet()) { it.id }
    val pending =
        registry.operations.value.values
            .filter { it.sentEarly && it.accountRef == account && it.groupIdHex == group }
            .filter { LATE_PHOTO_PROOF in it.draftCaptionProof.orEmpty() }
    for (operation in pending) {
        val proof = checkNotNull(operation.draftCaptionProof)
        val armed = saved.observedCleanupProof(operation, proof, stored) ?: continue
        val persisted =
            registry.updateDurably(operation.id) {
                if (it.draftCaptionProof == proof) it.copy(draftCaptionProof = armed) else it
            }
        if (persisted == null) {
            registry.update(operation.id) {
                if (it.draftCaptionProof == armed) it.copy(draftCaptionProof = proof) else it
            }
            return false
        }
    }
    return true
}

/** Establish that the claimed row is the only difference before allowing the cleanup timestamp to change. */
private fun MessageDraftFfi.observedCleanupProof(
    operation: AttachmentCollectionOperation,
    proof: String,
    stored: Set<String>,
): String? {
    val picks = operation.earlyPhotoRows()
    if (replyToMessageIdHex != null || groupIdHex != operation.groupIdHex || picks.none(stored::contains)) return null
    val cleaned = copy(mediaAttachments = mediaAttachments.filterNot { it.id in picks })
    val expected = ":" + proof.substringAfter(LATE_PHOTO_PROOF)
    return proof.replace(LATE_PHOTO_PROOF, ":").takeIf { cleaned.addressedCaption(operation, expected) != null }
}
