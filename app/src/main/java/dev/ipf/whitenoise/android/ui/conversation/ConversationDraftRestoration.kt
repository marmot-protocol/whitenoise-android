package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.editor.DraftBackedPhoto
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.RevisionedMessageDraft
import dev.ipf.whitenoise.android.media.editor.editorDigest
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.delay

private const val DRAFT_RESTORATION_RETRY_DELAY_MILLIS = 250L

/** How many passes one restoration makes while a stored body the draft may still hold keeps going unread. */
private const val MAX_DRAFT_RESTORE_PASSES = 3

/** The native draft state one restoration reconciled: its owner, cleanup revision and composer inputs. */
internal data class DraftRestorationVersion(
    val owner: DraftDocumentOwner,
    val nativeRevision: Long,
    val inputsRevision: Long,
)

/** The outcome of one restoration pass. */
internal sealed interface DraftRestorePass<out T> {
    /** The pass ran to its end: [restored] is what it publishes, or null when it publishes nothing. */
    data class Finished<T>(
        val restored: T?,
    ) : DraftRestorePass<T>

    /** A stored body the draft may still hold went unread, so the pass published and recorded nothing. */
    data object Interrupted : DraftRestorePass<Nothing>
}

/**
 * Runs [pass] again after an interruption, up to [MAX_DRAFT_RESTORE_PASSES] passes in all. Returns what the first
 * finished pass restored, or null when every pass was interrupted, leaving the restore unrecorded so the next shelf or
 * cleanup change tries again.
 */
internal suspend fun <T> restoreRetryingInterruptions(pass: suspend () -> DraftRestorePass<T>): T? {
    repeat(MAX_DRAFT_RESTORE_PASSES) { index ->
        if (index > 0) delay(DRAFT_RESTORATION_RETRY_DELAY_MILLIS)
        val outcome = pass()
        if (outcome is DraftRestorePass.Finished) return outcome.restored
    }
    return null
}

/** Whether a restoration of [version] may still publish under the composer's current fences and inputs. */
internal fun restorationIsCurrent(
    version: DraftRestorationVersion,
    ownerFence: DraftDocumentOwnerFence,
    cleanupRevision: Long,
    inputsRevision: Long,
): Boolean =
    ownerFence.isCurrent(version.owner) &&
        cleanupRevision == version.nativeRevision &&
        inputsRevision == version.inputsRevision

/**
 * One bounded retry keeps a transient initial read from stranding the document shelf. The read carries its
 * revision, so a file-backed attachment's body can be streamed from the same draft state.
 */
internal suspend fun readDraftForRestoration(
    drafts: MessageDraftRepository,
    accountRef: String,
    groupIdHex: String,
): Result<RevisionedMessageDraft> {
    val initial = drafts.files.revisioned(accountRef, groupIdHex)
    if (initial.isSuccess) return initial
    delay(DRAFT_RESTORATION_RETRY_DELAY_MILLIS)
    return drafts.files.revisioned(accountRef, groupIdHex)
}

/** A native refresh cannot replace locally editable bytes or relabel freshly prepared picks. */
internal fun nativePhotosNeedingRestoration(
    nativeBySlot: Map<String, MessageDraftAttachmentFfi>,
    backedSlotIds: Set<String>,
    prepared: Map<String, DraftPreparedPhoto>,
): Map<String, MessageDraftAttachmentFfi> =
    nativeBySlot.filterKeys {
        it !in backedSlotIds && prepared[it]?.restoredFromNative != false
    }

/** Documents prepared by this composer retain their local lifetime across native refreshes. */
internal fun nativeDocumentsNeedingRestoration(
    nativeByUri: Map<String, MessageDraftAttachmentFfi>,
    prepared: Map<Uri, DraftPreparedPhoto>,
): Map<Uri, MessageDraftAttachmentFfi> =
    nativeByUri
        .mapKeys { (uri, _) -> Uri.parse(uri) }
        .filterKeys { prepared[it]?.restoredFromNative != false }

/** Wraps a native draft attachment as a prepared photo marked as restored from the native draft. */
private fun MessageDraftAttachmentFfi.asRestoredPhoto(): DraftPreparedPhoto =
    DraftPreparedPhoto(
        this,
        editorDigest(),
        restoredFromNative = true,
    )

/** Returns the slot ids whose restored photo is no longer among the live native attachment [nativeIds]. */
internal fun restoredPhotosMissingFrom(
    slots: List<PendingMediaSlot>,
    prepared: Map<String, DraftPreparedPhoto>,
    backed: Map<String, DraftBackedPhoto>,
    nativeIds: Set<String>,
): Set<String> =
    slots
        .filter { slot ->
            prepared[slot.id]?.let { it.restoredFromNative && it.attachment.id !in nativeIds } == true ||
                backed[slot.id]?.let { it.restoredFromNative && it.attachment.id !in nativeIds } == true
        }.mapTo(mutableSetOf()) { it.id }

/** Returns the document URIs whose restored attachment is no longer among the live native attachment [nativeIds]. */
internal fun restoredDocumentsMissingFrom(
    documents: List<Uri>,
    prepared: Map<Uri, DraftPreparedPhoto>,
    nativeIds: Set<String>,
): Set<Uri> =
    documents
        .filter { uri ->
            prepared[uri]?.let { it.restoredFromNative && it.attachment.id !in nativeIds } == true
        }.toSet()

internal data class DraftRestorationInputs(
    val slots: List<PendingMediaSlot>,
    val documentShelf: DraftDocumentShelf,
    val preparedPhotos: Map<String, DraftPreparedPhoto>,
    val preparedDocuments: Map<Uri, DraftPreparedPhoto>,
    val backedPhotos: Map<String, DraftBackedPhoto>,
    val descriptions: Map<String, String>,
) {
    val documents: List<Uri> get() = documentShelf.uris
}

internal data class DraftRestorationPlan(
    val removedPhotos: Set<String>,
    val removedDocuments: Set<Uri>,
    val retainedSlots: List<PendingMediaSlot>,
    val retainedDocuments: List<Uri>,
    val reconciliation: PersistedDraftAttachmentReconciliation,
)

internal data class DraftRestorationProjection(
    val inputs: DraftRestorationInputs,
    val media: List<PendingMediaSlot>,
    val documents: List<Uri>,
    val relinkedDocuments: Map<Uri, Uri> = emptyMap(),
) {
    /** The shelf this projection shows, with each relinked document's old URI, for the screen to merge in place. */
    fun shelf() = RestoredConversationAttachments(media, documents, relinkedDocuments)
}

/**
 * Plans which restored photos and documents to drop and which slots to keep, reconciling the composer against the
 * native draft minus [removedAttachmentIds].
 */
internal fun planDraftRestoration(
    inputs: DraftRestorationInputs,
    accountRef: String,
    groupIdHex: String,
    attachments: List<MessageDraftAttachmentFfi>,
    removedAttachmentIds: Set<String>,
): DraftRestorationPlan {
    val draftIds = attachments.mapTo(mutableSetOf()) { it.id }
    val nativeIds = draftIds - removedAttachmentIds
    val fencedIds = draftIds intersect removedAttachmentIds
    // A replacement composer may still have the saved picker slot for a pending native removal.
    val fencedSlots =
        if (fencedIds.isEmpty()) {
            emptyList()
        } else {
            inputs.slots
                .filter { slot -> visualDraftAttachmentIds(accountRef, groupIdHex, slot).any(fencedIds::contains) }
                .map(PendingMediaSlot::id)
        }
    val removedPhotos = restoredPhotosMissingFrom(inputs.slots, inputs.preparedPhotos, inputs.backedPhotos, nativeIds) + fencedSlots
    val removedDocuments = restoredDocumentsMissingFrom(inputs.documents, inputs.preparedDocuments, nativeIds)
    val retainedSlots = inputs.slots.filterNot { it.id in removedPhotos }
    val retainedDocuments = inputs.documents.filterNot { it in removedDocuments }
    val baseReconciliation =
        reconcilePersistedDraftAttachments(
            accountRef = accountRef,
            groupIdHex = groupIdHex,
            mediaSlotIds = retainedSlots.map(PendingMediaSlot::id),
            documentIdsByUri =
                retainedDocuments.map(Uri::toString).associateWith { uri ->
                    inputs.documentShelf.attachmentId(accountRef, groupIdHex, uri)
                },
            attachments = attachments,
            removedAttachmentIds = removedAttachmentIds,
        )
    val reconciliation =
        reconcileCrossShelfImportedDrafts(accountRef, groupIdHex, retainedSlots, retainedDocuments, baseReconciliation)
    return DraftRestorationPlan(removedPhotos, removedDocuments, retainedSlots, retainedDocuments, reconciliation)
}

/**
 * The plan's retained slots, each whose matched attachment [relinked] names showing its app-owned copy instead, and
 * the old shelf URI of each matched document [relinked] moves, mapped to the copy it shows.
 */
private fun relinkedShelf(
    plan: DraftRestorationPlan,
    relinked: Map<String, Uri>,
): Pair<List<PendingMediaSlot>, Map<Uri, Uri>> {
    val slots =
        plan.retainedSlots.map { slot ->
            val fresh = plan.reconciliation.mediaBySlotId[slot.id]?.let { relinked[it.id] }
            if (fresh == null) slot else slot.copy(uri = fresh)
        }
    val documents =
        plan.reconciliation.documentsByUriString.entries
            .mapNotNull { (uri, attachment) -> relinked[attachment.id]?.let { Uri.parse(uri) to it } }
            .toMap()
    return slots to documents
}

/**
 * Applies [plan] to [inputs], adding materialized native attachments and labelling restored photos with
 * [sourceUnavailable], to produce the visible shelf. Each shelf entry whose attachment id [relinked] names shows the
 * app-owned copy it gives instead of its old URI, in the same place on the shelf.
 */
@Suppress("LongParameterList") // One projection of the plan and everything the restore materialized for it.
internal fun projectDraftRestoration(
    inputs: DraftRestorationInputs,
    plan: DraftRestorationPlan,
    materialized: List<Pair<MessageDraftAttachmentFfi, Uri>>,
    removedAttachmentIds: Set<String>,
    sourceUnavailable: String,
    relinked: Map<String, Uri> = emptyMap(),
): DraftRestorationProjection {
    val restoredPhotos =
        nativePhotosNeedingRestoration(
            plan.reconciliation.mediaBySlotId,
            inputs.backedPhotos.keys,
            inputs.preparedPhotos,
        )
    var photos =
        inputs.preparedPhotos.filterKeys { it !in plan.removedPhotos } +
            restoredPhotos.mapValues { (_, attachment) -> attachment.asRestoredPhoto() }
    var documents =
        inputs.preparedDocuments.filterKeys { it !in plan.removedDocuments } +
            nativeDocumentsNeedingRestoration(plan.reconciliation.documentsByUriString, inputs.preparedDocuments)
                .mapValues { (_, attachment) -> attachment.asRestoredPhoto() }
    var descriptions = inputs.descriptions.filterKeys { it !in plan.removedPhotos }
    restoredPhotos.forEach { (slotId, attachment) ->
        if (attachment.mediaType.startsWith("image/", ignoreCase = true)) descriptions += slotId to sourceUnavailable
    }
    val (relinkedSlots, relinkedDocuments) = relinkedShelf(plan, relinked)
    documents = documents.mapKeys { (uri, _) -> relinkedDocuments[uri] ?: uri }
    val media = relinkedSlots.toMutableList()
    val documentUris = plan.retainedDocuments.map { relinkedDocuments[it] ?: it }.toMutableList()
    materialized.forEach { (attachment, uri) ->
        if (attachment.id in removedAttachmentIds) return@forEach
        val prepared = attachment.asRestoredPhoto()
        if (attachment.isComposerVisual() && !attachment.isComposerDocument()) {
            media += PendingMediaSlot(attachment.id, uri)
            photos += attachment.id to prepared
            if (attachment.mediaType.startsWith("image/", ignoreCase = true)) {
                descriptions += attachment.id to sourceUnavailable
            }
        } else {
            if (uri !in documentUris) documentUris += uri
            documents += uri to prepared
        }
    }
    val projected =
        inputs.copy(
            preparedPhotos = photos,
            preparedDocuments = documents,
            backedPhotos = inputs.backedPhotos.filterKeys { it !in plan.removedPhotos },
            descriptions = descriptions,
        )
    return DraftRestorationProjection(projected, media, documentUris, relinkedDocuments)
}
