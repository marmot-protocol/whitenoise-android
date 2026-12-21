@file:Suppress(
    "MatchingDeclarationName", // The sealed source model and its materialization boundary are one contract.
    "TooGenericExceptionCaught", // Cleanup must cover every failure, including cancellation and provider errors.
)

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.exportFileName
import dev.ipf.whitenoise.android.media.exportMime
import dev.ipf.whitenoise.android.media.forgetSharedMediaMessageFiles
import dev.ipf.whitenoise.android.media.recordSharedMediaMessageFile
import dev.ipf.whitenoise.android.media.retainUnlinkedSharedMediaFile
import dev.ipf.whitenoise.android.media.scheduleSharedFileCleanup
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.sharedPlaintextSuffix
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.share.OutboundShareStream
import dev.ipf.whitenoise.android.share.launchOutboundShare
import dev.ipf.whitenoise.android.share.outboundShareChooser
import dev.ipf.whitenoise.android.share.outboundShareIntent
import dev.ipf.whitenoise.android.share.requireOutboundShareHostStarted
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.OwnedAttachmentHandoff
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.downloadAttachmentSource
import dev.ipf.whitenoise.android.state.enqueueInteractiveAttachmentDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

internal sealed interface MessageShareAttachmentSource {
    val attachmentIndex: Int
    val fileName: String
    val mediaType: String
    val messageIdHex: String?
        get() = null
    val ownership: SharedMediaOwnership?
        get() = null
    val sourceAttachmentIndex: Int
        get() = attachmentIndex
    val ciphertextSha256: String?
        get() = null

    data class Confirmed(
        override val attachmentIndex: Int,
        val reference: MediaAttachmentReferenceFfi,
        override val messageIdHex: String? = null,
        override val ownership: SharedMediaOwnership? = null,
        override val sourceAttachmentIndex: Int = attachmentIndex,
    ) : MessageShareAttachmentSource {
        override val fileName: String = reference.fileName
        override val mediaType: String = reference.mediaType
        override val ciphertextSha256: String = reference.ciphertextSha256
    }

    data class Retained(
        override val attachmentIndex: Int,
        val attachment: PendingAttachment,
        override val messageIdHex: String? = null,
        override val ownership: SharedMediaOwnership? = null,
        override val sourceAttachmentIndex: Int = attachmentIndex,
    ) : MessageShareAttachmentSource {
        override val fileName: String = attachment.fileName
        override val mediaType: String = attachment.mediaType
    }
}

/** Confirmed protocol identities win; retained optimistic plaintext is used only until projection arrives. */
internal fun messageShareAttachmentSources(
    references: List<MediaAttachmentReferenceFfi>,
    retained: List<PendingAttachment>,
    messageIdHex: String? = null,
    ownership: SharedMediaOwnership? = null,
): List<MessageShareAttachmentSource> =
    if (references.isNotEmpty()) {
        references.mapIndexed { index, reference ->
            MessageShareAttachmentSource.Confirmed(index, reference, messageIdHex, ownership)
        }
    } else {
        retained.mapIndexed { index, attachment ->
            MessageShareAttachmentSource.Retained(index, attachment, messageIdHex, ownership)
        }
    }

/**
 * Whether Share can stage this message: a complete attachment set and some content, where a pending
 * attachment counts only while its bytes are in memory (a file-backed one becomes shareable once confirmed).
 */
internal fun messageHasShareablePayload(
    text: String?,
    references: List<MediaAttachmentReferenceFfi>,
    retained: List<PendingAttachment>,
    protocolAttachmentCount: Int = references.size,
): Boolean =
    messageShareAttachmentSetIsComplete(protocolAttachmentCount, references.size) &&
        (references.isNotEmpty() || retained.all { it.inMemoryBytes != null }) &&
        (!text.isNullOrBlank() || references.isNotEmpty() || retained.isNotEmpty())

/** Whether every protocol attachment of the message has a projected reference, or it has none at all. */
internal fun messageShareAttachmentSetIsComplete(
    protocolAttachmentCount: Int,
    projectedAttachmentCount: Int,
): Boolean = protocolAttachmentCount == 0 || protocolAttachmentCount == projectedAttachmentCount

/** Stages a message's text and attachments for Android's share sheet, re-reading retained state at tap time. */
internal suspend fun shareMessageExternally(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    references: List<MediaAttachmentReferenceFfi>,
    protocolAttachmentCount: Int,
    mine: Boolean,
    text: String?,
    chooserTitle: String,
) {
    check(messageShareAttachmentSetIsComplete(protocolAttachmentCount, references.size)) {
        "Message attachment projection is incomplete"
    }
    // Re-read retained state at activation time. A stale optimistic row must
    // fail closed instead of sharing bytes captured before its ownership ended.
    val sources =
        messageShareAttachmentSources(
            references,
            controller.pendingAttachmentsList(messageIdHex),
            messageIdHex,
            controller.sharedAttachmentOwnership(messageIdHex),
        )
    check(!text.isNullOrBlank() || sources.isNotEmpty()) { "Message no longer has shareable content" }
    // Resolve handler availability before decrypting or retaining any new
    // plaintext. Intent resolution depends on action + MIME, not real streams.
    val shareProbe =
        outboundShareIntent(
            text,
            sources.map { source ->
                OutboundShareStream(
                    uri = Uri.parse("content://${context.packageName}.fileprovider/outbound-share-probe"),
                    mediaType = source.mediaType,
                )
            },
        )
    outboundShareChooser(context, shareProbe, chooserTitle)
    val staged =
        stageMessageShareStreams(
            context = context,
            accountRef = controller.requireShareAccountRef(),
            sources = sources,
            acquireHandoff = { source ->
                when (source) {
                    is MessageShareAttachmentSource.Confirmed ->
                        acquireAttachmentHandoffForShare(
                            controller = controller,
                            messageIdHex = messageIdHex,
                            attachmentIndex = source.attachmentIndex,
                            reference = source.reference,
                            mine = mine,
                        )
                    is MessageShareAttachmentSource.Retained -> null
                }
            },
        ) { source ->
            when (source) {
                is MessageShareAttachmentSource.Confirmed ->
                    // Fallback when MDK has no retained body yet (e.g., optimistic local bytes).
                    attachmentSource(
                        controller = controller,
                        messageIdHex = messageIdHex,
                        attachmentIndex = source.attachmentIndex,
                        reference = source.reference,
                        mine = mine,
                    )
                // A file-backed item has no in-memory copy; its message becomes shareable once confirmed.
                is MessageShareAttachmentSource.Retained ->
                    AttachmentPlaintext.Bytes(
                        checkNotNull(source.attachment.inMemoryBytes) { "Attachment is still uploading" },
                    )
            }
        }
    launchStagedMessageShare(staged, context) { streams ->
        if (!controller.ownsRetainedForegroundPresentation) throw CancellationException("shared message owner changed")
        launchOutboundShare(context, outboundShareIntent(text, streams), chooserTitle)
    }
}

/**
 * The attachment's verified plaintext as a source that may be a private file, so a large attachment is never read
 * whole into memory: an own pending item's retained bytes, otherwise MDK's download of the authoritative reference.
 * The caller closes it.
 */
internal suspend fun attachmentSource(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Interactive,
): AttachmentPlaintext {
    if (mine) {
        controller
            .pendingAttachmentsList(messageIdHex)
            .getOrNull(attachmentIndex)
            ?.inMemoryBytes
            ?.let { return AttachmentPlaintext.Bytes(it) }
    }
    val resolvedReference =
        authoritativeVisualMediaReference(reference, mine) {
            controller.authoritativeAttachmentReference(messageIdHex, attachmentIndex, reference)
        }
    // Durable work backs the foreground stream, as it does for a streaming Open or Save, and coalesces with any
    // earlier request for the same attachment.
    controller.enqueueInteractiveAttachmentDownload(messageIdHex, attachmentIndex, resolvedReference)
    return controller.downloadAttachmentSource(messageIdHex, attachmentIndex, resolvedReference, priority)
}

internal class StagedMessageShareStreams(
    val streams: List<OutboundShareStream>,
    private val plaintextFiles: List<File>,
    private val handoffs: List<OwnedAttachmentHandoff> = emptyList(),
    private val onDeletePlaintext: () -> Unit = {},
) {
    /** Transfers every acquired MDK handoff lease in this share set to dispatched coordinator ownership. */
    fun markDispatched() {
        handoffs.firstOrNull()?.markDispatchedWith(handoffs)
    }

    suspend fun deletePlaintext() {
        withContext(NonCancellable + Dispatchers.IO) {
            handoffs.forEach { handoff -> runCatching { handoff.releaseIfUndispatched() } }
            plaintextFiles.forEach { file -> runCatching { file.delete() } }
            runCatching { onDeletePlaintext() }
        }
    }
}

/**
 * Delete the staged set (and release any undispatched handoff leases) if [beforeLaunch], cancellation, a [host]
 * that is no longer started, or the chooser launch interrupts publication. On launch success, transfers handoff
 * leases to dispatched coordinator ownership instead of releasing them on return.
 */
internal suspend fun launchStagedMessageShare(
    staged: StagedMessageShareStreams,
    host: Context,
    beforeLaunch: suspend () -> Unit = {},
    launch: (List<OutboundShareStream>) -> Result<Unit>,
) {
    try {
        beforeLaunch()
        currentCoroutineContext().ensureActive()
        requireOutboundShareHostStarted(host)
        launch(staged.streams).getOrThrow()
        staged.markDispatched()
    } catch (failure: Throwable) {
        staged.deletePlaintext()
        throw failure
    }
}

/**
 * Acquires MDK handoff leases for confirmed attachments (falling back to the bounded shared-media cache only when
 * MDK lacks a retained body, such as optimistic in-memory sends). The complete set is bounded before one chooser
 * launch; partial failure or cancellation releases every acquired lease and deletes every staged file.
 */
@Suppress("LongMethod")
internal suspend fun stageMessageShareStreams(
    context: Context,
    accountRef: String,
    sources: List<MessageShareAttachmentSource>,
    acquireHandoff: (suspend (MessageShareAttachmentSource) -> OwnedAttachmentHandoff?)? = null,
    resolveSource: suspend (MessageShareAttachmentSource) -> AttachmentPlaintext,
): StagedMessageShareStreams {
    if (sources.isEmpty()) return StagedMessageShareStreams(emptyList(), emptyList())
    val bodyToken =
        AttachmentBodyFence.capture(accountRef)
            ?: cancelStagedShare("shared attachment cleanup is in progress")
    val writePermit = captureSharedPlaintextWrite(accountRef)
    val messageFence = AttachmentCachePublication.captureMessageFence()
    val protectedFiles = mutableListOf<File>()
    val acquiredHandoffs = mutableListOf<OwnedAttachmentHandoff>()
    var totalBytes = 0L
    try {
        val streams =
            sources.map { source ->
                currentCoroutineContext().ensureActive()
                val handoff = acquireHandoff?.invoke(source)
                if (handoff != null) {
                    acquiredHandoffs += handoff
                    if (!AttachmentCachePublication.isMessageFenceCurrent(
                            messageFence,
                            source.messageIdHex,
                            source.ciphertextSha256,
                        )
                    ) {
                        throw CancellationException("shared message was removed")
                    }
                    if (!AttachmentBodyFence.isCurrent(bodyToken)) {
                        cancelStagedShare("shared attachment was removed")
                    }
                    totalBytes = boundedShareTotal(totalBytes, handoff.byteCount)
                    OutboundShareStream(handoff.uri, handoff.verifiedMime)
                } else {
                    val plaintext = resolveSource(source)
                    // Cleanup is owned from the moment the source is acquired, so a cancellation before the IO switch
                    // still closes it. A file lease stats its size and deletes itself on close, so both stay off the
                    // main thread, and the close runs exactly once even when the share is cancelled.
                    try {
                        withSharedPlaintextWrite(writePermit) {
                            currentCoroutineContext().ensureActive()
                            if (!AttachmentCachePublication.isMessageFenceCurrent(
                                    messageFence,
                                    source.messageIdHex,
                                    source.ciphertextSha256,
                                )
                            ) {
                                throw CancellationException("shared message was removed")
                            }
                            totalBytes = boundedShareTotal(totalBytes, plaintext.size)
                            if (!AttachmentBodyFence.isCurrent(bodyToken)) {
                                cancelStagedShare("shared attachment was removed")
                            }
                            stageShareFile(context, accountRef, source, plaintext, messageFence, protectedFiles, bodyToken)
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { plaintext.close() }
                    }
                }
            }
        if (protectedFiles.isNotEmpty()) scheduleSharedFileCleanup(context)
        val stagedFiles = protectedFiles.toList()
        val readyHandoffs = acquiredHandoffs.toList()
        if (protectedFiles.isNotEmpty()) {
            withContext(NonCancellable + Dispatchers.IO) {
                protectedFiles.forEach(AttachmentPlaintextCache::finishPublication)
            }
        }
        currentCoroutineContext().ensureActive()
        protectedFiles.clear()
        acquiredHandoffs.clear()
        return StagedMessageShareStreams(streams, stagedFiles, readyHandoffs) {
            forgetSharedMediaMessageFiles(context, stagedFiles)
        }
    } finally {
        if (protectedFiles.isNotEmpty() || acquiredHandoffs.isNotEmpty()) {
            withContext(NonCancellable + Dispatchers.IO) {
                acquiredHandoffs.forEach { handoff -> runCatching { handoff.releaseIfUndispatched() } }
                acquiredHandoffs.clear()
                protectedFiles.forEach { file ->
                    AttachmentPlaintextCache.unprotectPublicationFile(file)
                    runCatching { file.delete() }
                }
                forgetSharedMediaMessageFiles(context, protectedFiles)
                protectedFiles.clear()
            }
        }
    }
}

/**
 * Writes one share source into a new file of the shared cache and returns its FileProvider stream. The file joins
 * [protectedFiles] before anything is written, so a failure anywhere leaves it to the caller's cleanup. A private
 * file lease is moved into place when it can be, so a large attachment is not copied twice. A failure reading the
 * source while it is copied, rather than writing the staged file, is raised as [ShareSourceReadException].
 */
@Suppress("LongParameterList")
private suspend fun stageShareFile(
    context: Context,
    accountRef: String,
    source: MessageShareAttachmentSource,
    plaintext: AttachmentPlaintext,
    messageFence: Long,
    protectedFiles: MutableList<File>,
    bodyToken: AttachmentBodyFence.Token,
): OutboundShareStream {
    val job = currentCoroutineContext()[Job]
    return withContext(Dispatchers.IO) {
        val directory = File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
        check(directory.isDirectory) { "Unable to create outbound share cache" }
        val safeName = safeOutboundFileName(plaintext.verification?.exportFileName ?: source.fileName)
        val expectedBytes = plaintext.size
        val file =
            File.createTempFile(
                "${sharedPlaintextPrefix(context, accountRef)}message_",
                sharedPlaintextSuffix(safeName),
                directory,
            )
        try {
            AttachmentPlaintextCache.requireEntryWithinLimit(file, expectedBytes)
            AttachmentPlaintextCache.protectPublicationFile(file)
            protectedFiles += file
            if (!(plaintext is AttachmentPlaintext.Lease && plaintext.file.renameTo(file))) {
                // A cancelled Share stops copying at the next chunk instead of finishing a large file.
                CancellableOutputStream(file.outputStream(), job).use { target ->
                    copySource(source, plaintext, target)
                }
            }
            if (file.length() != expectedBytes) throw IOException("share source length changed while staging")
            recordSharedMediaMessageFile(
                context = context,
                file = file,
                messageIdHex = source.messageIdHex,
                ciphertextSha256 = source.ciphertextSha256,
                attachmentIndex = source.sourceAttachmentIndex,
                messageFenceGeneration = messageFence,
                ownership = source.ownership,
                bodyToken = bodyToken,
            )
            // The cache file keeps its collision-safe generated name, while the
            // receiving app is told the attachment's own sanitized name, so
            // `story.pdf` arrives as `story.pdf` rather than `message_…_story.pdf`.
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, file, safeName)
            OutboundShareStream(uri, plaintext.verification?.exportMime ?: source.mediaType)
        } catch (failure: Throwable) {
            if (protectedFiles.remove(file)) AttachmentPlaintextCache.unprotectPublicationFile(file)
            runCatching { file.delete() }
            if (file.exists()) {
                retainUnlinkedSharedMediaFile(
                    context,
                    file,
                    source.messageIdHex,
                    source.ciphertextSha256,
                    source.sourceAttachmentIndex,
                    messageFence,
                    source.ownership,
                )
            } else {
                forgetSharedMediaMessageFiles(context, listOf(file))
            }
            throw failure
        }
    }
}

/** Copies [plaintext] into [target], raising a failure to read it, not to write [target], as [source]'s. */
private fun copySource(
    source: MessageShareAttachmentSource,
    plaintext: AttachmentPlaintext,
    target: CancellableOutputStream,
) {
    try {
        plaintext.copyTo(target)
    } catch (failure: IOException) {
        if (target.writeFailed) throw failure
        throw ShareSourceReadException(source, failure)
    }
}

/** Reading [source]'s plaintext failed with [cause] while it was copied into the share cache. */
internal class ShareSourceReadException(
    val source: MessageShareAttachmentSource,
    cause: IOException,
) : IOException("share source could not be read", cause)

/**
 * Writes through to [delegate], refusing every write once [job] is cancelled, so a copy stops at its next chunk.
 * [writeFailed] tells a failed write of the staged file apart from a failed read of its source.
 */
private class CancellableOutputStream(
    private val delegate: OutputStream,
    private val job: Job?,
) : FilterOutputStream(delegate) {
    var writeFailed = false
        private set

    /** Writes one byte unless the share was cancelled. */
    override fun write(b: Int) {
        job?.ensureActive()
        tracked { delegate.write(b) }
    }

    /** Writes [len] bytes of [b] from [off] in one call unless the share was cancelled. */
    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        job?.ensureActive()
        tracked { delegate.write(b, off, len) }
    }

    /** Runs [write], recording that the staged file could not be written when it throws. */
    private inline fun tracked(write: () -> Unit) {
        try {
            write()
        } catch (failure: IOException) {
            writeFailed = true
            throw failure
        }
    }
}

internal fun safeOutboundFileName(untrustedName: String): String = MediaPipeline.safeDisplayName(untrustedName)

// A staged set must fit the shared cache's budget, so its trim never evicts a stream the receiving app has yet to
// read. That is also MarmotKit's attachment ceiling, so one large sent or received file can be shared.
internal const val OUTBOUND_SHARE_MAX_BYTES: Long = AttachmentPlaintextCache.SHARED_MAX_DIRECTORY_BYTES

internal fun boundedShareTotal(
    currentBytes: Long,
    nextBytes: Long,
): Long {
    val total = if (nextBytes > Long.MAX_VALUE - currentBytes) Long.MAX_VALUE else currentBytes + nextBytes
    if (total > OUTBOUND_SHARE_MAX_BYTES) {
        throw OutboundShareTooLargeException()
    }
    return total
}

/** The staged set would exceed the bounded share cache, so nothing is shared. */
internal class OutboundShareTooLargeException : IOException("outbound share exceeds bounded cache limit")
