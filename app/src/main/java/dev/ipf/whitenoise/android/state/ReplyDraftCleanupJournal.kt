package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val REPLY_DRAFT_ID_PREFIX = "reply-draft-"

/** One native draft save, named by its creation and update times without putting any of its text on disk. */
internal data class DraftSaveStamp(
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/** The stamp naming this exact draft save. */
internal val SelectedMessageDraftContentFfi.saveStamp: DraftSaveStamp
    get() = DraftSaveStamp(createdAtMs, updatedAtMs)

/** Whether this record settles a staged reply's composer draft, rather than a collection or a stored-file send. */
internal val AttachmentCollectionOperation.isReplyDraftCleanup: Boolean
    get() = id.startsWith(REPLY_DRAFT_ID_PREFIX)

/**
 * Journals what a media reply staged into the composer draft before MDK is asked to accept it under [token]. MDK
 * consumes that draft at admission only while it is unchanged and every pick has its own row. Otherwise Android removes
 * the sent rows and caption afterwards, and this record lets a restart finish that removal if the process stopped
 * first. The record names the sent rows by fingerprint and the staged save by its stamp, so a newer edit survives.
 * It also notes the reply target the draft held before staging, so a restart can put it back as live cleanup does.
 * Null when the reply staged nothing into the draft. A reply's picks stay on the shelf until acceptance and are hidden
 * after it until removed, see `collectionOwnedDraftIds`.
 */
internal suspend fun ConversationController.recordReplyDraftAdmission(
    account: String,
    retained: RetainedMediaUpload,
    token: String,
): AttachmentCollectionOperation? {
    val staged = retained.stagedReplyForCleanupRecord ?: return null
    val save = staged.stagedSave
    if (retained.replyTarget == null || staged.revision == null || save == null) return null
    val items = staged.stagedAttachmentFingerprints.map { (id, sent) -> sentReplyRow(id, sent) }
    val now = appState.attachmentCollections.now()
    val chunk = CollectionChunk(token, 0, items.map { it.id }, false, token, CollectionChunkState.UPLOADING)
    val prior = staged.previous?.replyToMessageIdHex
    val injected = staged.stagedReplyTarget != null && staged.stagedReplyTarget != prior
    val caption =
        CollectionSentCaption(
            token,
            save.createdAtMs,
            save.updatedAtMs,
            staged.stagedReplyTarget,
            replyTargetInjected = injected,
            priorReplyTarget = prior,
        )
    val record =
        AttachmentCollectionOperation(
            "$REPLY_DRAFT_ID_PREFIX$token",
            account,
            group.groupIdHex,
            items,
            listOf(chunk),
            now,
            now,
            cleanupOnly = true,
            sentCaption = caption,
        )
    return startDraftCleanupRecord(account, record).also { retained.bindStagedReplyCleanupRecord(it.id) }
}

/**
 * A staged reply row the record can remove after acceptance: the same id, size, file name and MIME type and, for an
 * inline row, the same body.
 */
private fun sentReplyRow(
    id: String,
    sent: StagedAttachmentFingerprint,
): CollectionItem {
    val inlineSha256 = sent.sha256.takeUnless { sent.fileBacked || it.isEmpty() }
    val source =
        CollectionStoredDraft(
            id,
            sent.byteCount,
            sent.mediaType,
            sent.fileBacked,
            inlineSha256 = inlineSha256,
            fileName = sent.fileName,
        )
    return CollectionItem(id, "", CollectionItemKind.DOCUMENT, CollectionItemState.UPLOADING, source)
}

/**
 * Records MDK's acceptance durably. Android's own cleanup runs next and releases the record, see
 * [releaseReplyDraftRecord]; until then a restart finds an accepted record and finishes the cleanup itself.
 */
internal suspend fun ConversationController.settleReplyDraftAdmission(record: AttachmentCollectionOperation) {
    val registry = appState.attachmentCollections
    registry.updateDurably(record.id) {
        it.withChunkState(
            record.chunks.single().id,
            CollectionChunkState.ACCEPTED,
            CollectionItemState.PUBLISHED,
            registry.now(),
        )
    }
}

/** Forgets [staged]'s cleanup record once Android has settled its draft, so no restart repeats that cleanup. */
internal fun WhiteNoiseAppState.releaseReplyDraftRecord(staged: MediaReplyDraft) {
    val id = staged.cleanupRecordId ?: return
    val registry = attachmentCollections
    registry.update(id) { operation ->
        operation.chunks
            .fold(operation) { op, chunk ->
                op.withChunkState(
                    chunk.id,
                    CollectionChunkState.ACCEPTED,
                    CollectionItemState.PUBLISHED,
                    registry.now(),
                )
            }.let { accepted ->
                accepted.copy(
                    items = accepted.items.map { it.copy(storedDraft = it.storedDraft?.copy(consumed = true)) },
                    sentCaption = null,
                )
            }
    }
}

/**
 * Journals the cleanup-only [record] under the chat's admission fence before its send is offered to MDK, so a restart
 * can finish removing what MDK accepted. A start cancelled after writing is kept paused for reconciliation.
 */
internal suspend fun ConversationController.startDraftCleanupRecord(
    account: String,
    record: AttachmentCollectionOperation,
): AttachmentCollectionOperation {
    val registry = appState.attachmentCollections
    val groupIdHex = group.groupIdHex
    val admission = registry.admissions.begin(account, groupIdHex)
    var recorded = false
    var returned = false
    try {
        withContext(Dispatchers.IO) {
            recorded =
                // Sign-out and wipe cancel the send; an account switch lets it finish (#5666).
                registry.start(record, admission) { isActive }
        }
        check(recorded) { "Could not record draft cleanup before admission" }
        returned = true
        return record
    } finally {
        // Recorded but never returned means the start was cancelled after writing. A retry may reuse a token MDK
        // already knows, so keep the record paused for reconciliation rather than discarding that evidence.
        if (recorded && !returned) {
            registry.update(record.id) { it.copy(paused = true) }
            appState.retainedConversationStates.recordNativeComposerCleanup(account, groupIdHex)
        }
        registry.admissions.release(admission)
    }
}
