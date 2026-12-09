package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.ui.conversation.finishCollectionDraftCleanup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAGGED_DRAFT_ID_PREFIX = "tagged-caption-"

/**
 * Journals the exact native composer save before a tagged send can be accepted. If the process stopped between
 * acceptance and draft cleanup, a new tap on that same save recovers its recorded token. No draft text is journaled.
 */
internal suspend fun WhiteNoiseAppState.recoverOrRecordTaggedComposerDraft(
    account: String,
    group: String,
    text: String,
    token: String,
): SendSummaryFfi? {
    val bridge = composerDraftExpansionBridge
    val generation = bridge.sentPresentation.pendingGenerationFor(account, group, text) ?: return null
    bridge.flushText(account, group)
    return withStoredDraftAdmission(account, group) {
        val saved = marmotIo { selectedMessageDraft(account, group).draft }
        val current = messageDraftRepository.coordinated.isTextCurrent(account, group, generation)
        if (!current) return@withStoredDraftAdmission null
        // Recovery may have cleared the selected save after the editor captured it for this tap.
        val matchingSave = checkNotNull(saved?.takeIf { it.content.trim() == text }) { "Tagged composer save changed" }
        recoverTaggedDraftSave(account, group, matchingSave) ?: run {
            recordTaggedDraftSave(account, group, matchingSave, token)
            null
        }
    }
}

/** Finds the same saved draft even if the editor that started the original send was stopped. */
private suspend fun WhiteNoiseAppState.recoverTaggedDraftSave(
    account: String,
    group: String,
    draft: SelectedMessageDraftContentFfi,
): SendSummaryFfi? {
    val registry = attachmentCollections
    val restored = withContext(Dispatchers.IO) { registry.journaledFor(account, group) }
    val live = registry.operations.value.values
    for (operation in restored + live) {
        val receipt = operation.sentCaption ?: continue
        if (operation.accountRef != account || operation.groupIdHex != group ||
            !operation.id.startsWith(TAGGED_DRAFT_ID_PREFIX) ||
            receipt.draftCreatedAtMs != draft.createdAtMs || receipt.draftUpdatedAtMs != draft.updatedAtMs
        ) {
            continue
        }
        val recovered = marmotIo { recoveredLocalSend(account, group, receipt.clientToken) }
        if (recovered != null) return recovered
    }
    return null
}

/** Registers a cleanup-only record under the existing draft journal and account-removal fence. */
private suspend fun WhiteNoiseAppState.recordTaggedDraftSave(
    account: String,
    group: String,
    draft: SelectedMessageDraftContentFfi,
    token: String,
) {
    val registry = attachmentCollections
    val admission = registry.admissions.begin(account, group)
    val epoch = mediaUploadSessionEpoch()
    val now = registry.now()
    val chunk = CollectionChunk(token, 0, emptyList(), false, token, CollectionChunkState.UPLOADING)
    val record =
        AttachmentCollectionOperation(
            "$TAGGED_DRAFT_ID_PREFIX$token",
            account,
            group,
            emptyList(),
            listOf(chunk),
            now,
            now,
            cleanupOnly = true,
            sentCaption = CollectionSentCaption(token, draft.createdAtMs, draft.updatedAtMs),
        )
    try {
        val recorded =
            withContext(Dispatchers.IO) {
                registry.start(record, admission) {
                    shouldAcceptMediaUploadForAccount(account, epoch, activeAccountRef, mediaUploadSessionEpoch())
                }
            }
        check(recorded) { "Could not record the tagged draft before admission" }
    } finally {
        registry.admissions.release(admission)
    }
}

/** Reuses the existing exact-save cleanup; the journal stays recoverable if cleanup is interrupted. */
internal fun WhiteNoiseAppState.completeTaggedComposerDraft(token: String) {
    val registry = attachmentCollections
    val id = "$TAGGED_DRAFT_ID_PREFIX$token"
    registry.update(id) {
        it.withChunkState(token, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, registry.now())
    } ?: return
    mutationsScope.launch { finishCollectionDraftCleanup(id) }
}
