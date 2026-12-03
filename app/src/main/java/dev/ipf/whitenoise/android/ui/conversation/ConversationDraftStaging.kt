package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.editorDigest
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.closeQuietly
import dev.ipf.whitenoise.android.ui.conversation.media.isLegacyRestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal fun legacyOccurrenceIndex(
    slots: List<PendingMediaSlot>,
    slot: PendingMediaSlot,
): Int? =
    if (slot.isLegacyRestore()) {
        slots.takeWhile { it.id != slot.id }.count { it.isLegacyRestore() && it.uri == slot.uri }
    } else {
        null
    }

/**
 * Adds one video or document pick to the native draft under [attachmentId]. A pick read into a private file
 * becomes a file-backed attachment; any other is written inline.
 */
internal suspend fun stageGenericAttachment(
    drafts: MessageDraftRepository,
    groupIdHex: String,
    accountRef: String,
    attachmentId: String,
    pending: PendingAttachment,
): DraftPreparedPhoto? =
    if (pending.sourceFile != null) {
        stageFileBackedAttachment(drafts, DraftAttachmentTarget(accountRef, groupIdHex, attachmentId), pending)
    } else {
        stageInlineAttachment(drafts, DraftAttachmentTarget(accountRef, groupIdHex, attachmentId), pending)
    }

/** Writes [pending]'s bytes into the draft, recovering the authoritative copy of an id the draft already holds. */
private suspend fun stageInlineAttachment(
    drafts: MessageDraftRepository,
    target: DraftAttachmentTarget,
    pending: PendingAttachment,
): DraftPreparedPhoto? {
    val (accountRef, groupIdHex, attachmentId) = target
    val attachment = pending.toMessageDraftAttachment(attachmentId)
    val admission =
        drafts.addAttachment(accountRef, groupIdHex, attachment)
    val committed =
        when (admission) {
            is MessageDraftMutationResult.Success -> attachment
            MessageDraftMutationResult.DuplicateAttachment ->
                drafts
                    .draft(accountRef, groupIdHex)
                    .getOrNull()
                    ?.mediaAttachments
                    ?.firstOrNull { it.id == attachmentId }
            else -> null
        } ?: return null
    return DraftPreparedPhoto(
        committed,
        committed.editorDigest(),
        restoredFromNative =
            admission == MessageDraftMutationResult.DuplicateAttachment &&
                committed.isComposerVisual() &&
                !committed.isComposerDocument(),
    )
}

/** Alternate native document ID for a legacy reclassified imported media slot, or null for ordinary slots. */
internal fun legacyImportedDocumentId(
    accountRef: String,
    groupIdHex: String,
    slotId: String,
    uri: Uri,
): String? {
    val identity = ImportedShareIdentity(accountRef, groupIdHex)
    return if (slotId == identity.mediaSlotId(uri)) identity.documentAttachmentId(uri) else null
}

/** Native identities a saved visual occurrence may already own, including its legacy imported form. */
internal fun visualDraftAttachmentIds(
    accountRef: String,
    groupIdHex: String,
    slot: PendingMediaSlot,
): Set<String> =
    buildSet {
        add(stagedPhotoAttachmentId(accountRef, groupIdHex, slot.id))
        add(slot.id)
        legacyImportedDocumentId(accountRef, groupIdHex, slot.id, slot.uri)?.let(::add)
    }

/** Adds one shelf video, or an image that cannot be edited, under its slot's stable attachment id. */
internal suspend fun stageVisualDraft(
    drafts: MessageDraftRepository,
    groupIdHex: String,
    accountRef: String,
    slot: PendingMediaSlot,
    pending: PendingAttachment,
): DraftPreparedPhoto? {
    val attachmentId = stagedPhotoAttachmentId(accountRef, groupIdHex, slot.id)
    val candidateIds = visualDraftAttachmentIds(accountRef, groupIdHex, slot)
    val existing =
        drafts
            .draft(accountRef, groupIdHex)
            .getOrNull()
            ?.mediaAttachments
            ?.firstOrNull { it.id in candidateIds }
    if (existing != null) {
        pending.sourceFile?.let { source -> withContext(NonCancellable + Dispatchers.IO) { source.closeQuietly() } }
        return DraftPreparedPhoto(existing, existing.editorDigest(), restoredFromNative = true)
    }
    return stageGenericAttachment(drafts, groupIdHex, accountRef, attachmentId, pending)
}

/** Matches legacy reclassified imported shelf entries against native drafts across media and document IDs. */
internal fun reconcileCrossShelfImportedDrafts(
    accountRef: String,
    groupIdHex: String,
    retainedSlots: List<PendingMediaSlot>,
    retainedDocuments: List<Uri>,
    reconciliation: PersistedDraftAttachmentReconciliation,
): PersistedDraftAttachmentReconciliation {
    if (reconciliation.unmatched.isEmpty()) return reconciliation
    val identity = ImportedShareIdentity(accountRef, groupIdHex)
    val mediaByDocId =
        buildMap {
            for (slot in retainedSlots) {
                val docId = legacyImportedDocumentId(accountRef, groupIdHex, slot.id, slot.uri)
                if (docId != null && slot.id !in reconciliation.mediaBySlotId) put(docId, slot.id)
            }
        }
    val docByMediaId =
        buildMap {
            for (uri in retainedDocuments) {
                val key = uri.toString()
                val mediaId = identity.mediaSlotId(uri)
                if (mediaId != null && key !in reconciliation.documentsByUriString) put(mediaId, key)
            }
        }
    val media = reconciliation.mediaBySlotId.toMutableMap()
    val documents = reconciliation.documentsByUriString.toMutableMap()
    val remaining = mutableListOf<dev.ipf.marmotkit.MessageDraftAttachmentFfi>()
    for (attachment in reconciliation.unmatched) {
        val mediaSlotId = mediaByDocId[attachment.id]
        val documentUri = docByMediaId[attachment.id]
        when {
            mediaSlotId != null && mediaSlotId !in media -> media[mediaSlotId] = attachment
            documentUri != null && documentUri !in documents -> documents[documentUri] = attachment
            else -> remaining += attachment
        }
    }
    return PersistedDraftAttachmentReconciliation(media, documents, remaining)
}
