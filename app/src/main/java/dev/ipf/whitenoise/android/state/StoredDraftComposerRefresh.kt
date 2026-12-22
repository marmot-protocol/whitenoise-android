package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.ui.conversation.finishCollectionDraftCleanup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private val storedDraftAdmissionLocks = KeyedMutexPool()

/** Coordinates journal recovery with native admission, without waiting for an attachment transfer. */
internal suspend fun <T> withStoredDraftAdmission(
    account: String,
    group: String,
    block: suspend () -> T,
): T = storedDraftAdmissionLocks.withLock("$account|$group", block)

/** Orders an opening editor against cleanup. A cleanup's own refresh reads the save it already settled. */
internal suspend fun withComposerDraftHydration(
    account: String,
    group: String,
    afterCleanup: Boolean,
    hydrate: suspend () -> Unit,
) {
    if (afterCleanup) {
        hydrate()
    } else {
        withStoredDraftAdmission(account, group, hydrate)
    }
}

/** Captures this send's composer generation and any collection files it must preserve. */
internal fun WhiteNoiseAppState.captureDraftForSend(
    accountRef: String?,
    groupIdHex: String,
): DraftSendClearToken? =
    composerDraftExpansionBridge.captureForSend(accountRef, groupIdHex)?.let {
        it.copy(keepAttachments = hasCollectionDrafts(it.accountRef, it.groupIdHex))
    }

/** Clears only the draft and geometry generation durably accepted by MDK. */
internal fun WhiteNoiseAppState.clearDraftAfterSuccessfulSend(
    pendingClear: DraftSendClearToken,
    textOnly: Boolean = false,
) {
    val keep =
        textOnly ||
            pendingClear.keepAttachments ||
            hasCollectionDrafts(pendingClear.accountRef, pendingClear.groupIdHex)
    composerDraftExpansionBridge.clearAfterDurableAcceptance(pendingClear, keepAttachments = keep)
}

/** Refreshes the exact conversation's restored shelf when stored files have been durably accepted. */
internal fun ConversationController.recordStoredDraftConsumption() =
    appState.retainedConversationStates.recordNativeComposerCleanup(boundAccountRef, group.groupIdHex)

/** Marks a recovered native send accepted and refreshes any reopened shelf that still displays its files. */
internal fun ConversationController.recordRecoveredStoredDraft(
    key: String,
    summary: SendSummaryFfi,
) {
    recordOptimisticSendAcceptance(key, summary)
    recordStoredDraftConsumption()
}

/** Only the text generation captured at the send gesture can authorize removing a caption. */
internal fun ConversationController.ownsDraftCaption(retained: RetainedMediaUpload): Boolean {
    val captured = retained.draftSendClearToken ?: return false
    return captured.accountRef == boundAccountRef &&
        captured.groupIdHex == group.groupIdHex &&
        appState.messageDraftRepository.coordinated.isTextCurrent(
            captured.accountRef,
            captured.groupIdHex,
            captured.generation,
        )
}

/**
 * Admits [retained]'s uploaded [references] under the commit lock its caller holds. When MDK refuses a send of stored
 * draft files for a stale epoch, its Retry must upload the files again, so the send copies them out of the draft before
 * the lock is released and another send of this chat can clear the draft.
 */
internal suspend fun ConversationController.admitRetainedMedia(
    account: String,
    references: List<MediaAttachmentReferenceFfi>,
    retained: RetainedMediaUpload,
    token: String,
): SendSummaryFfi =
    if (retained.tracksDraftAcceptance) {
        withStoredDraftAdmission(account, group.groupIdHex) {
            admitMediaWithDraftRecovery(account, references, retained, token)
        }
    } else {
        admitMediaWithDraftRecovery(account, references, retained, token)
    }

/** Publishes media within any caller-owned draft admission fence. */
private suspend fun ConversationController.admitMediaWithDraftRecovery(
    account: String,
    references: List<MediaAttachmentReferenceFfi>,
    retained: RetainedMediaUpload,
    token: String,
): SendSummaryFfi {
    val caption = captureSentCaption(account, retained, token)
    val cleanup =
        recordStoredDraftAdmission(account, retained, token, caption)
            ?: recordReplyDraftAdmission(account, retained, token)
    if (cleanup == null) recordCollectionCaption(token, caption)
    return try {
        appState
            .marmotIo(MarmotTraceSection.MEDIA_SEND) {
                val ownsCaption = { ownsDraftCaption(retained) }
                val consuming = retained.draftUploadRevision.takeIf { ownsCaption() }
                val admission = DraftFilesAdmission(consuming, token, ownsCaption)
                publishRetainedMedia(account, group.groupIdHex, references, retained, admission)
            }.also {
                when {
                    cleanup == null -> Unit
                    cleanup.isReplyDraftCleanup -> settleReplyDraftAdmission(cleanup)
                    else -> settleStoredDraftAdmission(cleanup)
                }
            }
    } catch (
        @Suppress("TooGenericExceptionCaught") failure: Throwable,
    ) {
        cleanup?.let { record ->
            appState.attachmentCollections.update(record.id) { it.copy(paused = true) }
        }
        // The same refusal makes the Retry drop the references and upload again, see forgetUploadAfter.
        if (retained.isDraftStored && !retained.ownsDraftCopies && isStaleMediaReferenceEpoch(failure)) {
            keepDraftFiles(account, retained)
        }
        throw failure
    }
}

/**
 * Records exact native draft IDs, and the draft save [caption] names, with the client token before sending to MDK.
 * Retries use the same key.
 */
private suspend fun ConversationController.recordStoredDraftAdmission(
    account: String,
    retained: RetainedMediaUpload,
    token: String,
    caption: CollectionSentCaption?,
): AttachmentCollectionOperation? {
    if (!retained.tracksDraftAcceptance) return null
    val items =
        withContext(Dispatchers.IO) {
            retained.attachments.mapNotNull { attachment ->
                attachment.captureDraftSource()?.let { source ->
                    CollectionItem(
                        source.attachmentId,
                        "",
                        CollectionItemKind.DOCUMENT,
                        CollectionItemState.UPLOADING,
                        source,
                    )
                }
            }
        }
    val now = appState.attachmentCollections.now()
    val chunk = CollectionChunk(token, 0, items.map { it.id }, false, token, CollectionChunkState.UPLOADING)
    val record =
        AttachmentCollectionOperation(
            "stored-$token",
            account,
            group.groupIdHex,
            items,
            listOf(chunk),
            now,
            now,
            cleanupOnly = true,
            sentCaption = caption,
        )
    return startDraftCleanupRecord(account, record)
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
    try {
        withContext(Dispatchers.IO) {
            recorded =
                // Sign-out and wipe cancel the send; an account switch lets it finish (#5666).
                registry.start(record, admission) { isActive }
        }
        check(recorded) { "Could not record draft cleanup before admission" }
        return record
    } catch (cancelled: CancellationException) {
        // A retry may reuse a token MDK already knows. Reconcile it rather than discarding that evidence.
        if (recorded) {
            registry.update(record.id) { it.copy(paused = true) }
            appState.retainedConversationStates.recordNativeComposerCleanup(account, groupIdHex)
        }
        throw cancelled
    } finally {
        registry.admissions.release(admission)
    }
}

/** Completes a recorded admission, leaving the record recoverable until exact-ID cleanup succeeds. */
private suspend fun ConversationController.settleStoredDraftAdmission(record: AttachmentCollectionOperation) {
    val registry = appState.attachmentCollections
    registry.update(record.id) {
        it.withChunkState(
            record.chunks.single().id,
            CollectionChunkState.ACCEPTED,
            CollectionItemState.PUBLISHED,
            registry.now(),
        )
    }
    appState.finishCollectionDraftCleanup(record.id)
}
