package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import dev.ipf.whitenoise.android.media.DocumentImageSniff
import dev.ipf.whitenoise.android.media.ImageAnimationStatus
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.OutgoingMediaNames
import dev.ipf.whitenoise.android.media.VideoScrubResult
import dev.ipf.whitenoise.android.media.dropKeptOversizedCacheEntries
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.BoundedDocumentRead
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickBudget
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickFailure
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadHandle
import dev.ipf.whitenoise.android.ui.conversation.media.nativeFileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.normalizeDocumentMime
import dev.ipf.whitenoise.android.ui.conversation.media.openBoundedInputStream
import dev.ipf.whitenoise.android.ui.conversation.media.queryBoundedContentSize
import dev.ipf.whitenoise.android.ui.conversation.media.queryDisplayName
import dev.ipf.whitenoise.android.ui.conversation.media.readBoundedDocument
import dev.ipf.whitenoise.android.ui.conversation.media.removeDocumentMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.removeDocumentMetadataInPlace
import dev.ipf.whitenoise.android.ui.conversation.media.safeDocumentDisplayName
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import dev.ipf.whitenoise.android.ui.conversation.media.scrubVideoMetadata
import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
import dev.ipf.whitenoise.android.ui.conversation.media.usableSpaceFor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Keep picker limits aligned with the retained-upload LRU. A larger value
// could evict an attachment during its own insert and make retries impossible.
private const val MEDIA_ATTACHMENT_MAX_BYTES = ConversationController.MEDIA_RETAINED_MAX_BYTES

/**
 * Reads picks for a send. [fileBackedLimits] and [usableSpace] are the native file-upload bounds and the
 * free space of a staging directory, both replaceable so tests can script them.
 */
@Suppress("TooManyFunctions") // MIME-specific readers share one byte-budget and sanitization policy.
internal class ConversationAttachmentReader(
    private val appState: WhiteNoiseAppState,
    private val context: Context,
    private val fileBackedLimits: () -> FileBackedSendLimits? = ::nativeFileBackedSendLimits,
    private val usableSpace: (java.io.File) -> Long = ::usableSpaceFor,
    /** The worker domain of one pick, a slot id or a document URI, read at each image read, single-use when unset. */
    private val domain: (String?) -> dev.ipf.whitenoise.android.media.MediaTrustDomain = {
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique
    },
    private val providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    /** How long a composer draft read waits for its open and first byte; a send gives its own to [readPickedImages]. */
    private val draftFirstByteTimeoutMs: Long = providerReadTimeoutMs,
) {
    /**
     * The file-backed budget of one outgoing message, staging under the private upload directory and
     * reserving disk through its send's [staging], or null when native limits are unavailable and every
     * pick must fit in memory.
     */
    fun fileBackedBudget(staging: FileBackedSendStaging = FileBackedSendStaging()): FileBackedPickBudget? =
        fileBackedLimits()?.let { limits ->
            val directory = uploadSourcesDirectory(context.cacheDir)
            FileBackedPickBudget(
                directory,
                limits,
                usableBytes = { usableSpace(directory) },
                staging = staging,
                reclaimCache = { dropKeptOversizedCacheEntries(context.cacheDir) },
            )
        }

    /**
     * Reads one image pick at the chosen quality, inspecting and decoding it in [pick]'s draft's outgoing worker.
     * Gallery and share-in photos get a random neutral name; a Files document ([keepProviderName]) keeps its own.
     */
    fun readImageAttachment(
        uri: android.net.Uri,
        remainingBytes: Long,
        pick: String?,
        keepProviderName: Boolean = false,
    ): ImageAttachmentReadOutcome =
        dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
            .within(domain(pick)) { readImageAttachmentInScope(uri, remainingBytes, keepProviderName) }

    private fun readImageAttachmentInScope(
        uri: android.net.Uri,
        remainingBytes: Long,
        keepProviderName: Boolean,
    ): ImageAttachmentReadOutcome {
        val quality = appState.mediaQuality
        // Animated images cannot survive JPEG recompression. Preserve their
        // original bytes at every quality setting rather than flattening them.
        val animationStatus = MediaPipeline.imageAnimationStatus(context.contentResolver, uri)
        val preserveOriginalSource = animationStatus != ImageAnimationStatus.STATIC
        val original =
            if (quality.preservesOriginalImageBytes || preserveOriginalSource) {
                readOriginalImageAttachment(uri, remainingBytes, animationStatus, keepProviderName)
            } else {
                null
            }
        return original ?: readRecompressedImageAttachment(uri, remainingBytes, keepProviderName)
    }

    private fun readOriginalImageAttachment(
        uri: android.net.Uri,
        remainingBytes: Long,
        animationStatus: ImageAnimationStatus,
        keepProviderName: Boolean,
    ): ImageAttachmentReadOutcome? {
        val mustPreserveSource = animationStatus != ImageAnimationStatus.STATIC
        val cap = remainingBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val result =
            MediaPipeline.readOriginalImageForUpload(
                context.contentResolver,
                uri,
                cap,
                keepProviderName = keepProviderName,
            )
        return when (val original = result) {
            is MediaPipeline.OriginalImageReadResult.Success ->
                ImageAttachmentReadOutcome(
                    PendingAttachment(
                        plaintextBytes = original.image.bytes,
                        mediaType = original.image.mediaType,
                        fileName = original.image.fileName,
                        dim = original.image.dim,
                        thumbhash = original.image.thumbhash,
                    ),
                )
            MediaPipeline.OriginalImageReadResult.TooLarge ->
                ImageAttachmentReadOutcome(null, overflowed = true)
            MediaPipeline.OriginalImageReadResult.Unsupported ->
                if (animationStatus == ImageAnimationStatus.ANIMATED) {
                    readRawAnimatedImageAttachment(uri, cap, keepProviderName)
                } else if (mustPreserveSource) {
                    ImageAttachmentReadOutcome(null)
                } else {
                    null
                }
            MediaPipeline.OriginalImageReadResult.Failed ->
                if (mustPreserveSource) ImageAttachmentReadOutcome(null) else null
        }
    }

    /** Preserve animation only after a lossless metadata rewrite succeeds. */
    @Suppress("ReturnCount") // Provider and size failures must stop before allocating or flattening animation.
    private fun readRawAnimatedImageAttachment(
        uri: android.net.Uri,
        maxBytes: Int,
        keepProviderName: Boolean,
    ): ImageAttachmentReadOutcome {
        val mediaType = safeGetType(context.contentResolver, uri)
        if (!mediaType.startsWith("image/", ignoreCase = true)) return ImageAttachmentReadOutcome(null)
        val bytes =
            runCatching {
                context.contentResolver.openBoundedInputStream(uri)?.use { stream ->
                    MediaPipeline.readBoundedBytes(stream, maxBytes)
                }
            }.getOrNull() ?: return ImageAttachmentReadOutcome(null)
        val sanitized = MediaPipeline.sanitizeAnimatedImageMetadata(bytes) ?: return ImageAttachmentReadOutcome(null)
        val sanitizedMediaType = MediaPipeline.sniffImageMediaType(sanitized) ?: return ImageAttachmentReadOutcome(null)
        return ImageAttachmentReadOutcome(
            PendingAttachment(
                plaintextBytes = sanitized,
                mediaType = sanitizedMediaType,
                fileName =
                    if (keepProviderName) {
                        MediaPipeline.safeDisplayName(
                            queryDisplayName(context.contentResolver, uri) ?: "animated-image",
                        )
                    } else {
                        OutgoingMediaNames.defaultImageFileName(sanitizedMediaType)
                    },
                dim = MediaPipeline.imageDimOrNull(sanitized),
            ),
        )
    }

    /**
     * Re-encodes a picked image as a bounded JPEG at the chosen media quality, within [remainingBytes]. Original has no
     * edge of its own, so it gets the photo editor's: the decoder refuses to be asked for more.
     */
    private fun readRecompressedImageAttachment(
        uri: android.net.Uri,
        remainingBytes: Long,
        keepProviderName: Boolean,
    ): ImageAttachmentReadOutcome {
        val quality = appState.mediaQuality
        val jpeg =
            MediaPipeline.readDownscaledJpeg(
                context.contentResolver,
                uri,
                maxEdgePx = minOf(quality.imageMaxEdgePx, MediaPipeline.EDITED_MAX_EDGE_PX),
                quality = quality.imageJpegQuality,
            )
        return when {
            jpeg == null -> ImageAttachmentReadOutcome(null)
            jpeg.bytes.size.toLong() > remainingBytes -> ImageAttachmentReadOutcome(null, overflowed = true)
            else -> {
                val fileName =
                    if (keepProviderName) {
                        OutgoingMediaNames.safeRecompressedJpegFileName(queryDisplayName(context.contentResolver, uri))
                    } else {
                        OutgoingMediaNames.defaultImageFileName(MediaPipeline.RECOMPRESSED_MIME)
                    }
                ImageAttachmentReadOutcome(
                    PendingAttachment(
                        plaintextBytes = jpeg.bytes,
                        mediaType = MediaPipeline.RECOMPRESSED_MIME,
                        fileName = fileName,
                        dim = "${jpeg.width}x${jpeg.height}",
                        thumbhash = jpeg.thumbhash,
                    ),
                )
            }
        }
    }

    /**
     * Reads document picks against [bytesBudget] behind a stall watchdog per URI. With [allowFileBacked], a non-image
     * document that does not fit in memory is staged to a private file; [staging] hears about adopted snapshots.
     * Passing a shared [fileBacked] budget enforces cumulative ciphertext and disk bounds across one message.
     */
    @Suppress("LongParameterList") // Owned MIME is supplied only by the collection journal.
    suspend fun readPickedDocuments(
        uris: List<android.net.Uri>,
        bytesBudget: Long = MEDIA_ALBUM_MAX_TOTAL_BYTES,
        allowFileBacked: Boolean = false,
        staging: FileBackedSendStaging = FileBackedSendStaging(),
        pickKey: (String) -> String = { it },
        ownedMime: Map<android.net.Uri, String> = emptyMap(),
        keepPdfMetadata: Set<android.net.Uri> = emptySet(),
        fileBacked: FileBackedPickBudget? = null,
    ): DocumentReadOutcome {
        val state = DocumentReadAccumulator(staging = staging, fileBacked = fileBacked)
        for (uri in uris) {
            currentCoroutineContext().ensureActive()
            if (!allowFileBacked && state.totalBytes >= bytesBudget) {
                state.albumOverflowed = true
                break
            }
            val remaining = (bytesBudget - state.totalBytes).coerceAtLeast(0L)
            readGuardedDocumentInto(providerReadTimeoutMs, uri.authority, staging, state) { single ->
                readPickedDocument(
                    uri,
                    remaining,
                    single,
                    allowFileBacked,
                    pickKey(uri.toString()),
                    ownedMime[uri],
                    uri in keepPdfMetadata,
                )
            }
        }
        return state.outcome()
    }

    /** Routes one document pick, [pick], to the image sanitizer or the raw-file reader. */
    @Suppress("LongParameterList") // Combines one pick, its budget and the result of the current read pass.
    private fun readPickedDocument(
        uri: android.net.Uri,
        bytesBudget: Long,
        state: DocumentReadAccumulator,
        allowFileBacked: Boolean,
        pick: String,
        ownedMime: String?,
        keepPdfMetadata: Boolean,
    ) {
        val resolvedMime = normalizeDocumentMime(ownedMime ?: safeGetType(context.contentResolver, uri))
        val remainingBytes = (bytesBudget - state.totalBytes).coerceAtLeast(0L)
        when (DocumentImageSniff.route(resolvedMime, context.contentResolver, uri)) {
            DocumentImageSniff.Route.IMAGE -> readSanitizedImageDocument(uri, remainingBytes, state, pick)
            DocumentImageSniff.Route.UNREADABLE -> state.failures += DocumentReadFailure.UNREADABLE
            DocumentImageSniff.Route.RAW ->
                readRawDocument(uri, resolvedMime, remainingBytes, state, allowFileBacked, keepPdfMetadata)
        }
    }

    /**
     * Reads an image picked as a document through the in-memory image sanitizer, in [pick]'s draft's worker. Images
     * are never staged to files.
     */
    private fun readSanitizedImageDocument(
        uri: android.net.Uri,
        remainingBytes: Long,
        state: DocumentReadAccumulator,
        pick: String,
    ) {
        val outcome = readImageAttachment(uri, remainingBytes, pick, keepProviderName = true)
        val attachment = outcome.attachment
        when {
            outcome.overflowed && remainingBytes < MEDIA_ATTACHMENT_MAX_BYTES -> state.albumOverflowed = true
            outcome.overflowed -> state.failures += DocumentReadFailure.TOO_LARGE
            attachment == null -> state.failures += DocumentReadFailure.UNPROCESSABLE_IMAGE
            else -> {
                state.totalBytes += attachment.plaintextBytes.size
                state.attachments += attachment
            }
        }
    }

    /**
     * Reads a raw document in memory when it fits the remaining budget. With [allowFileBacked], one
     * that is declared or found larger is staged to a private file rather than refused.
     */
    @Suppress("MissingUseCall") // Opener lambda returns a stream closed immediately by readBoundedDocument's use block.
    private fun readRawDocument(
        uri: android.net.Uri,
        mediaType: String,
        remainingBytes: Long,
        state: DocumentReadAccumulator,
        allowFileBacked: Boolean,
        keepPdfMetadata: Boolean,
    ) {
        val declaredSize = context.contentResolver.queryBoundedContentSize(uri, state.providerHandle)
        val inMemoryCap = minOf(MEDIA_ATTACHMENT_MAX_BYTES, remainingBytes)
        val smallBudgetRefusal = state.preReadSmallDocRefusal(declaredSize, inMemoryCap)
        if (allowFileBacked && (inMemoryCap <= 0L || declaredSize > inMemoryCap)) {
            readFileBackedDocument(uri, mediaType, declaredSize, state, keepPdfMetadata)
        } else if (smallBudgetRefusal != null) {
            state.failures += smallBudgetRefusal.toDocumentReadFailure()
        } else if (declaredSize > MEDIA_ATTACHMENT_MAX_BYTES) {
            state.failures += DocumentReadFailure.TOO_LARGE
        } else {
            val perFileCap = inMemoryCap.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val open = { context.contentResolver.openBoundedInputStream(uri, state.providerHandle) }
            when (val read = readBoundedDocument(perFileCap, open)) {
                BoundedDocumentRead.TooLarge -> {
                    if (allowFileBacked) {
                        readFileBackedDocument(uri, mediaType, declaredSize = -1L, state, keepPdfMetadata)
                    } else if (remainingBytes < MEDIA_ATTACHMENT_MAX_BYTES) {
                        state.albumOverflowed = true
                    } else {
                        state.failures += DocumentReadFailure.TOO_LARGE
                    }
                }
                BoundedDocumentRead.Empty -> state.failures += DocumentReadFailure.EMPTY
                BoundedDocumentRead.Unreadable -> state.failures += DocumentReadFailure.UNREADABLE
                // Content decides: a video container or a PDF loses its private metadata in place first, an
                // uncleanable video reported as video is refused, and every other document stays byte-for-byte.
                is BoundedDocumentRead.Success ->
                    if (!removeDocumentMetadataInPlace(mediaType, read.bytes, keepPdfMetadata)) {
                        state.failures += DocumentReadFailure.VIDEO_METADATA
                    } else {
                        state.totalBytes += read.bytes.size
                        state.attachments +=
                            PendingAttachment(
                                plaintextBytes = read.bytes,
                                mediaType = mediaType,
                                fileName = safeDocumentDisplayName(queryDisplayName(context.contentResolver, uri)),
                                dim = null,
                            )
                    }
            }
        }
    }

    /**
     * Stages one document into a private file under [DocumentReadAccumulator.fileBacked] (or a fresh message budget),
     * removing private metadata inside staging before reserving disk.
     */
    @Suppress("MissingUseCall") // Opener lambda returns a stream closed immediately by FileBackedPickBudget.stage.
    private fun readFileBackedDocument(
        uri: android.net.Uri,
        mediaType: String,
        declaredSize: Long,
        state: DocumentReadAccumulator,
        keepPdfMetadata: Boolean,
    ) {
        val budget = state.fileBacked ?: fileBackedBudget(state.staging)
        var metadataRemoved = true
        val pick =
            budget?.stage(
                declaredSize,
                state.checkCancellation,
                accept = { source ->
                    state.checkCancellation()
                    source.removeDocumentMetadata(mediaType, keepPdfMetadata).also { metadataRemoved = it }
                },
            ) { context.contentResolver.openBoundedInputStream(uri, state.providerHandle) }
        val source = pick?.source
        if (source == null) {
            state.failures +=
                if (metadataRemoved) pick?.failure.toDocumentReadFailure() else DocumentReadFailure.VIDEO_METADATA
            return
        }
        state.attachments +=
            PendingAttachment(
                plaintextBytes = ByteArray(0),
                mediaType = mediaType,
                fileName = safeDocumentDisplayName(queryDisplayName(context.contentResolver, uri)),
                dim = null,
                sourceFile = source,
            )
    }

    /**
     * Reads visual picks in order behind a stall watchdog per URI, staging large videos when [fileBacked] is set.
     * Only a send that no longer holds the composer passes a [firstByteTimeoutMs] longer than the idle limit.
     */
    @Suppress("LongParameterList") // The picks, their budgets, the draft and type of a single one, and its patience.
    suspend fun readPickedImages(
        uris: List<android.net.Uri>,
        fileBacked: FileBackedPickBudget? = null,
        inMemoryBytesBudget: Long = MEDIA_ALBUM_MAX_TOTAL_BYTES,
        pick: String? = null,
        ownedMime: String? = null,
        firstByteTimeoutMs: Long = providerReadTimeoutMs,
    ): VisualReadOutcome {
        require(pick == null || uris.size <= 1) { "One pick names one picked file" }
        val acc = VisualReadAccumulator()
        for (uri in uris) {
            currentCoroutineContext().ensureActive()
            val remainingBytes = (inMemoryBytesBudget - acc.consumedBytes).coerceAtLeast(0L)
            if (remainingBytes == 0L && fileBacked == null) {
                acc.overflowed = true
                break
            }
            val outcome =
                readGuardedVisualOutcome(
                    providerReadTimeoutMs,
                    uri.authority,
                    fileBacked,
                    firstByteTimeoutMs,
                ) { handle, workerBudget ->
                    readVisualAttachment(uri, remainingBytes, workerBudget, handle, pick, ownedMime)
                }
            acc.merge(outcome, fileBacked)
        }
        return acc.outcome()
    }

    /** Reads one visual [pick] behind a stall watchdog and distinguishes timeouts from unreadable sources. */
    suspend fun readVisualDraftOutcome(
        uri: android.net.Uri,
        pick: String? = null,
        toFile: Boolean = false,
    ): DraftProviderReadOutcome =
        runGuardedDraftRead(providerReadTimeoutMs, uri.authority, draftFirstByteTimeoutMs) { handle, staging ->
            val fileBacked = if (toFile) fileBackedBudget(staging) else null
            readVisualAttachment(uri, MEDIA_ALBUM_MAX_TOTAL_BYTES, fileBacked, handle, pick).attachment
        }

    /** Reads one visual [pick] through the send-time pipeline; returns null on failure or provider timeout. */
    suspend fun readVisualDraft(
        uri: android.net.Uri,
        pick: String? = null,
        toFile: Boolean = false,
    ): PendingAttachment? = (readVisualDraftOutcome(uri, pick, toFile) as? DraftProviderReadOutcome.Ready)?.attachment

    /** Reads one document pick behind a stall watchdog and distinguishes timeouts from unreadable sources. */
    suspend fun readDocumentDraftOutcome(
        uri: android.net.Uri,
        toFile: Boolean = false,
    ): DraftProviderReadOutcome =
        runGuardedDraftRead(providerReadTimeoutMs, uri.authority, draftFirstByteTimeoutMs) { handle, staging ->
            val state =
                DocumentReadAccumulator(
                    checkCancellation = handle.progressCheck(),
                    staging = staging,
                    providerHandle = handle,
                )
            readPickedDocument(
                uri,
                MEDIA_ALBUM_MAX_TOTAL_BYTES,
                state,
                toFile,
                uri.toString(),
                ownedMime = null,
                keepPdfMetadata = true,
            )
            state.attachments.singleOrNull()
        }

    /** Reads one document pick through the same MIME and byte limits used at send time, [toFile] as above. */
    suspend fun readDocumentDraft(
        uri: android.net.Uri,
        toFile: Boolean = false,
    ): PendingAttachment? = (readDocumentDraftOutcome(uri, toFile) as? DraftProviderReadOutcome.Ready)?.attachment

    /** Reads one image or video pick; only a video may be staged to a file, and only with [fileBacked]. */
    @Suppress("LongParameterList") // Combines one pick's metadata and read budget with its decoder domain.
    private fun readVisualAttachment(
        uri: android.net.Uri,
        remainingBytes: Long,
        fileBacked: FileBackedPickBudget?,
        handle: ProviderReadHandle? = null,
        pick: String? = null,
        ownedMime: String? = null,
    ): ImageAttachmentReadOutcome {
        val mime = ownedMime ?: safeGetType(context.contentResolver, uri)
        val isVideo = mime.startsWith("video/", ignoreCase = true)
        val declaredSize = if (isVideo) context.contentResolver.queryBoundedContentSize(uri, handle) else -1L
        val inMemoryCap = minOf(MediaPipeline.VIDEO_MAX_BYTES, remainingBytes)
        return when {
            // Images stay in memory; with no budget left there is nothing to decode for.
            !isVideo && remainingBytes <= 0L -> ImageAttachmentReadOutcome(null, overflowed = true)
            !isVideo -> readImageAttachment(uri, remainingBytes, pick)
            fileBacked != null && (inMemoryCap <= 0L || declaredSize > inMemoryCap) ->
                readFileBackedVideo(uri, mime, declaredSize, fileBacked, handle)
            else -> readInMemoryVideo(uri, mime, remainingBytes, fileBacked, handle)
        }
    }

    /** Reads a video into memory; one found too large is staged to a file instead when [fileBacked] allows. */
    private fun readInMemoryVideo(
        uri: android.net.Uri,
        mediaType: String,
        remainingBytes: Long,
        fileBacked: FileBackedPickBudget?,
        handle: ProviderReadHandle?,
    ): ImageAttachmentReadOutcome =
        when (val result = MediaPipeline.readVideoForUpload(context, uri, remainingBytes, mediaType)) {
            is MediaPipeline.VideoReadResult.Success ->
                ImageAttachmentReadOutcome(
                    PendingAttachment(
                        plaintextBytes = result.video.bytes,
                        mediaType = result.video.mediaType,
                        fileName = result.video.fileName,
                        dim = "${result.video.width}x${result.video.height}",
                        thumbhash = result.video.thumbhash,
                    ),
                )
            MediaPipeline.VideoReadResult.TooLarge ->
                if (fileBacked != null) {
                    readFileBackedVideo(uri, mediaType, declaredSize = -1L, fileBacked, handle)
                } else {
                    ImageAttachmentReadOutcome(null, overflowed = true)
                }
            MediaPipeline.VideoReadResult.Failed -> ImageAttachmentReadOutcome(null)
            MediaPipeline.VideoReadResult.MetadataNotRemovable ->
                ImageAttachmentReadOutcome(null, videoMetadataRefused = true)
        }

    /**
     * Stages a large video into a private file, removes its private metadata in place and reads its poster
     * metadata from that snapshot. A snapshot whose private metadata cannot be removed, or whose poster metadata
     * cannot be read, is refused inside staging, before the budget reserves any disk for it.
     */
    @Suppress("MissingUseCall") // Opener lambda returns a stream closed immediately by FileBackedPickBudget.stage.
    private fun readFileBackedVideo(
        uri: android.net.Uri,
        mediaType: String,
        declaredSize: Long,
        fileBacked: FileBackedPickBudget,
        handle: ProviderReadHandle?,
    ): ImageAttachmentReadOutcome {
        var metadata: MediaPipeline.VideoFileMetadata? = null
        var metadataRemoved = true
        val pick =
            fileBacked.stage(
                declaredSize,
                handle?.progressCheck() ?: {},
                accept = { source ->
                    metadataRemoved = source.scrubVideoMetadata() is VideoScrubResult.Scrubbed
                    metadataRemoved &&
                        MediaPipeline.readVideoFileMetadata(source.file).also { metadata = it } != null &&
                        handle?.isAborted != true
                },
            ) { context.contentResolver.openBoundedInputStream(uri, handle) }
        val source = pick.source
        val poster = metadata
        return when {
            source == null || poster == null ->
                when {
                    !metadataRemoved -> ImageAttachmentReadOutcome(null, videoMetadataRefused = true)
                    pick.failure == FileBackedPickFailure.TOO_LARGE ->
                        ImageAttachmentReadOutcome(null, overflowed = true)
                    pick.failure == FileBackedPickFailure.STORAGE ->
                        ImageAttachmentReadOutcome(null, storageUnavailable = true)
                    else -> ImageAttachmentReadOutcome(null)
                }
            else ->
                ImageAttachmentReadOutcome(
                    PendingAttachment(
                        plaintextBytes = ByteArray(0),
                        mediaType = mediaType,
                        fileName = OutgoingMediaNames.defaultVideoFileName(mediaType),
                        dim = "${poster.width}x${poster.height}",
                        thumbhash = poster.thumbhash,
                        sourceFile = source,
                    ),
                )
        }
    }
}
