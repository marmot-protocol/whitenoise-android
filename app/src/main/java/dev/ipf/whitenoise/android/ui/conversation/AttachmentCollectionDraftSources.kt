package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.core.content.FileProvider
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.SharedPlaintextWrite
import dev.ipf.whitenoise.android.media.editor.withOptionalLock
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionAdmission
import dev.ipf.whitenoise.android.state.CollectionDraftSourceFiles
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftFileCopy
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.UnverifiedStoredDraftPdf
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.captureDraftSource
import dev.ipf.whitenoise.android.state.consumeCollectionDraftFiles
import dev.ipf.whitenoise.android.state.deferRestoredTaggedCaptionCleanup
import dev.ipf.whitenoise.android.state.isReplyDraftCleanup
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.reconcilePendingAcceptedReplyCleanups
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.sendOwnedDraftIds
import dev.ipf.whitenoise.android.state.shouldAcceptMediaUploadForAccount
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_DISK_RESERVE_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.prepareStagingDirectory
import dev.ipf.whitenoise.android.ui.conversation.media.usableSpaceFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Reopens the persisted shelf when resuming an operation that still belongs to the composer. */
internal fun WhiteNoiseAppState.discardReconciledComposerCollection(paused: AttachmentCollectionOperation) {
    if (!attachmentCollections.discard(paused.id)) {
        retainedConversationStates.recordNativeComposerCleanup(paused.accountRef, paused.groupIdHex)
    }
}

/**
 * Records accepted ownership before removing stored originals and the accepted caption. A failed draft read or write
 * leaves the journal recoverable, and repeating a successful removal finds no matching native IDs or draft save.
 * A caption a restored record clears, after a restart, is reloaded out of an editor that still shows it.
 */
internal suspend fun WhiteNoiseAppState.finishCollectionDraftCleanup(operationId: String) {
    val registry = attachmentCollections
    val operation = registry.operations.value[operationId]
    if (operation == null || !operation.needsStoredDraftCleanup || deferRestoredTaggedCaptionCleanup(operation)) return
    val recorded = registry.updateDurably(operationId) { it } ?: return
    val accepted = recorded.pendingDraftFiles
    val caption = recorded.pendingSentCaption
    var captionCleared = false
    val consumed =
        runCatchingCancellable {
            marmotIo { consumeCollectionDraftFiles(recorded, accepted, caption) { captionCleared = true } }
        }.getOrDefault(false)
    if (consumed) {
        val ids = accepted.mapTo(HashSet()) { it.attachmentId }
        registry.update(operationId) { operation ->
            val remaining =
                operation.items.map { item ->
                    val source = item.storedDraft
                    if (source != null && source.attachmentId in ids) {
                        item.copy(storedDraft = source.copy(consumed = true))
                    } else {
                        item
                    }
                }
            operation.copy(
                items = remaining,
                sentCaption = operation.sentCaption.takeUnless { it == caption },
                updatedAtMs = registry.now(),
            )
        }
        retainedConversationStates.recordNativeComposerCleanup(recorded.accountRef, recorded.groupIdHex)
        // A live send clears its own editor on acceptance. A record restored after a restart has no such owner, and
        // the reopened editor may already show the caption this just removed.
        if (captionCleared && recorded.paused) loadDraft(recorded.accountRef, recorded.groupIdHex, afterCleanup = true)
    }
}

/** Result of journaling a collection operation while keeping Main-confined route checks on Main. */
internal enum class CollectionAdmissionResult {
    ADMITTED,
    ROUTE_CHANGED,
    STORAGE_FAILED,
}

/**
 * Journals [operation] on IO while keeping Main-confined [canQueue] rechecks on the caller's thread.
 * If the route or caption changed during the IO handoff, the unstarted operation is discarded before
 * settlement so no stale-route send begins and no Compose state is read off-Main. [claimHandover] is asked last,
 * so a send taken back during the journal write is discarded the same way.
 */
@Suppress("LongParameterList") // Account, upload epoch, operation, admission fence, and Main route guard.
internal suspend fun WhiteNoiseAppState.admitCollectionOperation(
    account: String,
    sessionEpoch: Long,
    operation: AttachmentCollectionOperation,
    admission: CollectionAdmission,
    canQueue: () -> Boolean,
    claimHandover: () -> Boolean = { true },
): CollectionAdmissionResult {
    if (!canQueue()) return CollectionAdmissionResult.ROUTE_CHANGED
    val canStart = {
        val active = activeAccountRef
        shouldAcceptMediaUploadForAccount(account, sessionEpoch, active, mediaUploadSessionEpoch())
    }
    val started = withContext(Dispatchers.IO) { attachmentCollections.start(operation, admission, canStart) }
    return when {
        !started -> CollectionAdmissionResult.STORAGE_FAILED
        canQueue() && claimHandover() -> CollectionAdmissionResult.ADMITTED
        else -> {
            attachmentCollections.discard(operation.id, keepOriginals = true)
            CollectionAdmissionResult.ROUTE_CHANGED
        }
    }
}

/** Resolves collection, single-file, and deferred accepted-reply cleanups before opening a sendable native shelf. */
internal suspend fun WhiteNoiseAppState.reconcileDraftSends(
    account: String,
    controller: ConversationController,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
) {
    val group = controller.group
    if (!group.isRetired && !group.unrecoverable) {
        reconcilePendingAcceptedReplyCleanups(account, group.groupIdHex)
        restoreCollectionOperations(
            account,
            group.groupIdHex,
            readable = { canReadCollectionUri(appContext, it) },
            providerReadTimeoutMs = providerReadTimeoutMs,
        )
        dropEarlySendRows(account, group.groupIdHex)
    }
}

/**
 * Original draft IDs the composer shelf must not offer: those covered by a collection, held until a journal release
 * succeeds, or still owned by a send of this chat. A reply keeps its picks on the shelf
 * until acceptance, so its cleanup record hides only originals MDK accepted and Android has not yet removed. A send
 * that took photos early may have no draft row for one, so it hides that photo's pick by the pick's own id.
 */
internal fun WhiteNoiseAppState.collectionOwnedDraftIds(
    account: String,
    group: String,
): Set<String> =
    attachmentCollections.operations.value.values
        .filter { it.accountRef == account && it.groupIdHex == group }
        .flatMapTo(HashSet()) { operation ->
            if (operation.isReplyDraftCleanup) {
                operation.pendingDraftFiles.map { it.attachmentId }
            } else {
                operation.items.mapNotNull { item ->
                    (item.storedDraft?.attachmentId ?: operation.earlyPickId(item)).takeUnless {
                        item.state == CollectionItemState.SKIPPED ||
                            item.state == CollectionItemState.CANCELLED
                    }
                }
            }
        } + attachmentCollections.draftReleaseJournal.ownedOriginals(account, group) +
        sendOwnedDraftIds(account, group) + detachedStagedSends.ownedDraftIds(account, group)

/** Copies stored bodies from their selected native revision before the collection accepts the composer shelf. */
internal suspend fun WhiteNoiseAppState.copyStoredCollectionSources(
    context: Context,
    operation: AttachmentCollectionOperation,
    request: CollectionSendRequest,
    permit: SharedPlaintextWrite,
): AttachmentCollectionOperation =
    withSharedPlaintextWrite(permit) {
        ownCollectionDraftSources(context, operation, request) { pending, target ->
            val descriptor = checkNotNull(pending.draftFile)
            marmotIo { DraftFileCopy(this, operation.accountRef, operation.groupIdHex, descriptor).into(target) }
        }
    }

/**
 * Journals will use the operation's private copies, so disposing or restoring the composer, or clearing the cache,
 * cannot remove a later chunk's input. That covers stored bodies and the prepared bytes, edits included, that are
 * only in memory. The caller deletes this operation's directory if it never commits the journal. Runs on I/O.
 */
internal suspend fun ownCollectionDraftSources(
    context: Context,
    operation: AttachmentCollectionOperation,
    request: CollectionSendRequest,
    copy: suspend (PendingAttachment, File) -> Boolean,
): AttachmentCollectionOperation {
    val prepared =
        request.imageSlots.map { request.preparedImages[it.id] } +
            request.documentUris.map { request.preparedDocuments[it] }
    val files = CollectionDraftSourceFiles(context)
    val owned =
        operation.items.zip(prepared).mapIndexed { index, (item, body) ->
            val descriptor = body?.draftFile
            if (body == null) {
                item
            } else if (descriptor == null && body.plaintextBytes.isEmpty()) {
                item.copy(storedDraft = body.captureDraftSource())
            } else if (descriptor == null) {
                val target = files.fileFor(context, operation, index, heldSuffix(body.mediaType))
                item.copy(
                    uri = writePreparedCollectionItem(context, target, body),
                    storedDraft = body.captureDraftSource(),
                    heldMediaType = body.mediaType,
                )
            } else {
                val target = files.fileFor(context, operation, index, heldSuffix(body.mediaType))
                item.copy(
                    uri =
                        copyStoredCollectionItem(
                            context,
                            target,
                            body,
                            android.net.Uri.parse(item.uri) in request.keepPdfMetadata,
                            copy,
                        ),
                    storedDraft = body.captureDraftSource(),
                )
            }
        }
    return operation.copy(items = owned)
}

/** Writes a prepared body held only in memory to the operation's own file, and returns its provider URI. */
private fun writePreparedCollectionItem(
    context: Context,
    target: File,
    body: PendingAttachment,
): String {
    val directory = checkNotNull(target.parentFile)
    if (!prepareStagingDirectory(directory) ||
        usableSpaceFor(directory) < body.byteCount + FILE_BACKED_DISK_RESERVE_BYTES
    ) {
        throw IOException("Could not retain a prepared collection attachment")
    }
    target.writeBytes(body.plaintextBytes)
    val name = MediaPipeline.safeDisplayName(body.fileName, "attachment")
    return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target, name).toString()
}

/** Uses a private buffer on disk, verifies the exact body, and publishes only its completed provider URI. */
private suspend fun copyStoredCollectionItem(
    context: Context,
    target: File,
    pending: PendingAttachment,
    keepPdfMetadata: Boolean,
    copy: suspend (PendingAttachment, File) -> Boolean,
): String {
    val name = MediaPipeline.safeDisplayName(pending.fileName, "attachment")
    val directory = checkNotNull(target.parentFile)
    if (!prepareStagingDirectory(directory) ||
        usableSpaceFor(directory) < pending.byteCount + FILE_BACKED_DISK_RESERVE_BYTES ||
        !copy(pending, target)
    ) {
        throw IOException("Could not retain stored collection attachment")
    }
    if (!keepPdfMetadata && PdfMetadataScrubber.scrub(target) is PdfMetadataResult.Refused) {
        throw UnverifiedStoredDraftPdf()
    }
    return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target, name).toString()
}

/** Journals [operation] for [request], whose owner can take the send back until this admission succeeds. */
internal suspend fun WhiteNoiseAppState.admitCollectionOperation(
    request: CollectionSendRequest,
    operation: AttachmentCollectionOperation,
    sessionEpoch: Long,
    admission: CollectionAdmission,
): CollectionAdmissionResult {
    val send = request.sendAdmission
    // Provider reads have finished. A native commit either precedes this read or sees the collection's claim.
    val commits = send.photoCommitMutex.takeIf { operation.sentEarly && !send.detached }
    return commits.withOptionalLock {
        val bound = if (send.detached) operation else bindCollectionCaptionToDraft(this, operation)
        admitCollectionOperation(
            operation.accountRef,
            sessionEpoch,
            bound,
            admission,
            send.canQueue,
            send.handover::claim,
        )
    }
}
