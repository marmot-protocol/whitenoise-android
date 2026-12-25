package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.SharedPlaintextWrite
import dev.ipf.whitenoise.android.media.editor.InlineBodies
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.media.sharedPlaintextSuffix
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionDraftSourceFiles
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.skipItems
import dev.ipf.whitenoise.android.state.withFailedItems
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_DISK_RESERVE_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadHandle
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.openBoundedInputStream
import dev.ipf.whitenoise.android.ui.conversation.media.prepareStagingDirectory
import dev.ipf.whitenoise.android.ui.conversation.media.releaseUnadoptedStagedSources
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import dev.ipf.whitenoise.android.ui.conversation.media.usableSpaceFor
import java.io.File
import java.io.IOException

/** Whether a send that is no reply becomes a journaled collection: several picks, or a photo nobody prepared yet. */
internal fun sendsAsCollection(
    pickCount: Int,
    unpreparedPhotoIds: Set<String>,
): Boolean = pickCount > 1 || unpreparedPhotoIds.isNotEmpty()

/**
 * How large an unprepared photo of [sourceBytes] and [mediaType] may be once prepared at [quality], for planning
 * albums. Preparing bounds a camera photo's pixels, so a large original no longer splits an album its prepared copy
 * fits into, nor does one whose provider gives no size. Other types can be sent as they are, so they count in full.
 */
internal fun estimatedPreparedPhotoBytes(
    sourceBytes: Long?,
    mediaType: String,
    quality: MediaQuality,
): Long? {
    val growthTenths = REENCODE_GROWTH_TENTHS[mediaType.lowercase()]
    if (growthTenths == null || quality.preservesOriginalImageBytes) return sourceBytes
    val edge = quality.imageMaxEdgePx.toLong()
    // One byte a pixel is more than a detailed photo needs at these JPEG qualities.
    val bound = edge * edge
    return sourceBytes?.let { minOf(bound, it * growthTenths / TENTHS) } ?: bound
}

/**
 * Gives an [operation] that took unprepared photos its own copy of every photo or video still in memory or in the
 * picker, so the send survives the composer, the picker's grant and the process. A photo is read before the shared
 * write lock is taken, because a slow provider must not hold up other files.
 *
 * Send is held until this returns, so all the photos share one [providerReadTimeoutMs], of which a photo gets only a
 * part while others wait behind it. One that is not copied by then keeps its picker URI and is read again with the
 * composer's patience once the send is accepted, see [ChunkItemReads]. Photos are copied one at a time: a read given up
 * on can keep its worker, and several would leave none for that.
 */
internal suspend fun holdEarlyPhotos(
    context: Context,
    operation: AttachmentCollectionOperation,
    request: CollectionSendRequest,
    permit: SharedPlaintextWrite,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): AttachmentCollectionOperation {
    if (request.unpreparedPhotoIds.isEmpty()) return operation
    val files = CollectionDraftSourceFiles(context.cacheDir)
    val shared = SharedReadDeadline(providerReadTimeoutMs)
    val lastToRead = operation.items.indexOfLast { it.id in request.unpreparedPhotoIds }
    val items =
        operation.items.mapIndexed { index, item ->
            val deadline = shared.forPick(othersWait = index < lastToRead)
            val body =
                if (item.id in request.unpreparedPhotoIds) {
                    deadline.withTimeLeft { readPickedPhoto(context, Uri.parse(item.uri), it) }
                } else {
                    request.preparedImages[item.id]?.heldBody()
                }
            if (body == null) {
                item
            } else {
                val target = files.fileFor(context, operation, index, heldSuffix(body.mediaType))
                val uri = withSharedPlaintextWrite(permit) { body.writeTo(context, target, deadline) }
                if (uri == null) item else item.copy(uri = uri, heldMediaType = body.mediaType)
            }
        }
    return operation.copy(items = items, sentEarly = true)
}

/**
 * Whether a photo of [bytes] waits for the next message, because the [heldBytes] prepared before it leave no room. A
 * photo too large for any message gains nothing by waiting.
 */
internal fun AttachmentCollectionOperation.movesToNextMessage(
    heldBytes: Long,
    bytes: Long,
): Boolean = sentEarly && heldBytes > 0L && heldBytes + bytes > ConversationController.MEDIA_RETAINED_MAX_BYTES

/**
 * Reads one item as an attachment of its own; every file it stages is added to [staged]. An unprepared photo may take
 * [firstByteTimeoutMs] to open.
 */
internal suspend fun ConversationMediaSender.prepareItem(
    run: CollectionRun,
    item: CollectionItem,
    staged: MutableCollection<StagedUploadSource>,
    firstByteTimeoutMs: Long = providerReadTimeoutMs,
): ConversationMediaSender.PreparedStagedAttachments {
    val uri = Uri.parse(item.uri)
    val media = item.kind == CollectionItemKind.MEDIA
    return prepareStagedAttachments(
        imageSlots = if (media) listOf(PendingMediaSlot(item.id, uri)) else emptyList(),
        documentUris = if (media) emptyList() else listOf(uri),
        preparedImageAttachments = listOfNotNull(run.preparedImage(item.id)?.let { item.id to it }).toMap(),
        preparedDocumentAttachments = listOfNotNull(run.preparedDocument(uri)?.let { uri to it }).toMap(),
        allowFileBacked = true,
        staging = FileBackedSendStaging { staged += it },
        keepPdfMetadata = run.keepPdfMetadata,
        pickKey = run::pickKey,
        ownedMime = item.ownedMediaType?.let { mapOf(uri to it) }.orEmpty(),
        firstByteMs = firstByteTimeoutMs,
    )
}

/**
 * Settles the picks of a chunk that could not be read, and tells whether the chunk may still be sent. A send that took
 * photos early holds the whole message and names each such photo, because the composer never got to refuse it. Any
 * other send skips and counts them, as the composer had already shown what it could prepare.
 */
internal suspend fun WhiteNoiseAppState.settleUnreadPicks(
    operation: AttachmentCollectionOperation,
    chunkId: String,
    unread: Set<String>,
    reason: Int?,
    staged: Collection<StagedUploadSource>,
): Boolean {
    val registry = attachmentCollections
    when {
        unread.isEmpty() -> Unit
        operation.sentEarly -> {
            releaseUnadoptedStagedSources(staged, emptySet())
            registry.update(operation.id) { it.withFailedItems(chunkId, unread, registry.now()) }
            present(reason ?: R.string.toast_couldnt_decode_image)
        }
        else -> {
            registry.update(operation.id) { it.skipItems(unread, registry.now()) }
            presentSkippedAttachments(unread.size, reason)
            retainedConversationStates.recordNativeComposerCleanup(operation.accountRef, operation.groupIdHex)
        }
    }
    return unread.isEmpty() || !operation.sentEarly
}

/**
 * The composer pick [item] came from, when a send that took photos early owns it without a draft row. A pick restored
 * from the draft has its row's own id, and hiding that row would keep the composer from removing it.
 */
internal fun AttachmentCollectionOperation.earlyPickId(item: CollectionItem): String? =
    item.id.takeIf { sentEarly && it != stagedPhotoAttachmentId(accountRef, groupIdHex, it) }

/**
 * Removes the draft rows a composer stored for photos an early send already owns. The process can end, or the chat be
 * opened again, before [ConversationStagedAttachments] removes them, and they would come back as a second copy.
 */
internal suspend fun WhiteNoiseAppState.dropEarlySendRows(
    account: String,
    group: String,
) {
    val rows =
        attachmentCollections.operations.value.values
            .filter { it.accountRef == account && it.groupIdHex == group && it.sentEarly }
            .flatMap { it.items }
            .filter { it.kind == CollectionItemKind.MEDIA && it.storedDraft == null }
            .mapTo(HashSet()) { stagedPhotoAttachmentId(account, group, it.id) }
    if (rows.isEmpty()) return
    val read = messageDraftRepository.files.revisioned(account, group, InlineBodies.None).getOrNull()
    val stored = read?.draft?.mediaAttachments.orEmpty()
    removeNativeAttachments(account, group, stored.map { it.id }.filter(rows::contains))
}

/** One pick's body on its way into the operation's private file: [bytes], or a stream over [source] when too large. */
private class HeldBody(
    val mediaType: String,
    private val bytes: ByteArray? = null,
    private val source: Uri? = null,
) {
    /**
     * Writes the copy, leaving the free space every staged file leaves, and returns its provider URI. Null means the
     * provider failed or [deadline] passed part way, so the pick itself has to be read again later.
     */
    suspend fun writeTo(
        context: Context,
        target: File,
        deadline: SharedReadDeadline,
    ): String? {
        val directory = checkNotNull(target.parentFile)
        val declared = source?.let { uri -> deadline.withTimeLeft { declaredPhotoSize(context, uri, it) } }
        val size = bytes?.size?.toLong() ?: declared ?: 0L
        val room = usableSpaceFor(directory) - FILE_BACKED_DISK_RESERVE_BYTES
        if (!prepareStagingDirectory(directory) || room < size) {
            throw IOException("Could not retain a photo that was still being prepared")
        }
        val written =
            if (bytes != null) {
                target.writeBytes(bytes)
                true
            } else {
                val copied =
                    deadline.withTimeLeft { leftMs ->
                        runBoundedProviderRead(
                            timeoutMs = leftMs,
                            maxTotalMs = leftMs,
                            authority = source?.authority,
                            // A copy that finishes after its stall limit may have created the file, so it goes too.
                            onAbandoned = { target.delete() },
                        ) { handle ->
                            runCatching { copySource(context, target, room, handle) }.getOrDefault(false)
                        }
                    }
                (copied as? ProviderReadResult.Completed)?.value == true
            }
        if (!written) target.delete()
        return target
            .takeIf { written }
            ?.let { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it).toString() }
    }

    /** Streams the pick into [target] on [handle]'s stall-watched worker, and gives up once it passes [room] bytes. */
    private fun copySource(
        context: Context,
        target: File,
        room: Long,
        handle: ProviderReadHandle,
    ): Boolean {
        val uri = source ?: return false
        return context.contentResolver.openBoundedInputStream(uri, handle)?.use { from ->
            target.outputStream().use { to ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var copied = 0L
                var read = from.read(buffer)
                while (read >= 0 && copied + read <= room) {
                    to.write(buffer, 0, read)
                    copied += read
                    read = from.read(buffer)
                }
                read < 0
            }
        } ?: false
    }
}

/** The prepared body as the composer would have sent it, edits included; null when a file already holds it. */
private fun PendingAttachment.heldBody(): HeldBody? {
    val inMemory = plaintextBytes.isNotEmpty() && draftFile == null
    return if (inMemory) HeldBody(mediaType, bytes = plaintextBytes) else null
}

/** Reads the picked photo at [uri] within [providerReadTimeoutMs], or null when its provider refuses or stalls. */
private suspend fun readPickedPhoto(
    context: Context,
    uri: Uri,
    providerReadTimeoutMs: Long,
): HeldBody? =
    readPickedPhotoBounded(context, uri, MEDIA_ALBUM_MAX_TOTAL_BYTES.toInt(), providerReadTimeoutMs)?.let { read ->
        if (read.bytes == null) HeldBody(read.mediaType, source = uri) else HeldBody(read.mediaType, bytes = read.bytes)
    }

/** A private copy's suffix: filesystem-safe, free of its display name, and enough for the provider to tell its type. */
internal fun heldSuffix(mediaType: String): String {
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mediaType)
    return sharedPlaintextSuffix(extension?.let { "body.$it" } ?: "body.bin")
}

/** How much a camera photo may grow when it is encoded again as JPEG, in tenths of its own size. */
private val REENCODE_GROWTH_TENTHS = mapOf("image/jpeg" to 15L, "image/heic" to 30L, "image/heif" to 30L)
private const val TENTHS = 10L
