@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.core.DiagnosticErrorMetadata
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.opaqueFile
import dev.ipf.whitenoise.android.media.requirePreview
import dev.ipf.whitenoise.android.media.verifiedMime
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private const val MEDIA_STORE_INSERT_ATTEMPTS = 2
private const val MEDIA_STORE_INSERT_RETRY_DELAY_MILLIS = 150L

internal enum class AttachmentSaveStage {
    MEDIASTORE_INSERT,
    MEDIASTORE_OPEN,
    MEDIASTORE_WRITE,
    MEDIASTORE_FINALIZE,
    DOCUMENT_DESTINATION_OPEN,
    DOCUMENT_DESTINATION_WRITE,
}

internal class AttachmentSaveException(
    val stage: AttachmentSaveStage,
    cause: Throwable? = null,
) : java.io.IOException("attachment save failed at ${stage.name}", cause),
    DiagnosticErrorMetadata {
    override val diagnosticErrorCode: String = "IO"
    override val diagnosticTechnicalDetail: String = "stage=${stage.name}"
}

/**
 * Persist [bytes] to the device gallery (Pictures/White Noise). Returns success.
 * Uses the IS_PENDING dance so other apps never see a half-written entry, and
 * sanitizes the remote-supplied [fileName] to a basename.
 */
internal fun saveImageToGallery(
    context: android.content.Context,
    bytes: ByteArray,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit = {},
): Boolean = saveImageToGallery(context, fileName, mediaType, beforePublish) { output -> output.write(bytes) }

/**
 * Streams a received image's verified plaintext into the gallery, so an explicit Save never holds the whole image
 * on the heap. The caller owns and closes [source]; [beforePublish] is its owner check at the finalize boundary.
 */
internal fun saveImageToGallery(
    context: android.content.Context,
    source: AttachmentPlaintext,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit,
): Boolean {
    val verification = source.verification
    if (verification?.opaqueFile == true) {
        val name = verification.fileName
        return publishFileToDownloads(context, name, GENERIC_BINARY_MIME, beforePublish, source::copyTo)
    }
    source.requirePreview("image/*")
    return saveImageToGallery(
        context,
        source.verification?.fileName ?: fileName,
        source.verification?.verifiedMime ?: mediaType,
        beforePublish,
        source::copyTo,
    )
}

/** Publishes one gallery image whose bytes [write] produces, with the same pending-entry and naming rules. */
@Suppress("MaxLineLength")
private fun saveImageToGallery(
    context: android.content.Context,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit = {},
    write: (java.io.OutputStream) -> Unit,
): Boolean {
    val resolver = context.contentResolver
    val values =
        android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, MediaPipeline.safeDisplayName(fileName))
            // Preserve the attachment's real MIME (a peer may send PNG/WebP/HEIC),
            // so gallery indexing matches the actual bytes.
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, mediaType.ifBlank { MediaPipeline.RECOMPRESSED_MIME })
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/White Noise")
            put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
        }
    return publishMediaStoreEntry(
        resolver = resolver,
        collection = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        values = values,
        beforePublish = beforePublish,
        write = write,
    )
}

/** Persist a decrypted video to the public Movies/White Noise folder via the
 *  Video MediaStore so it shows up in the system gallery. Mirrors the image
 *  save flow's IS_PENDING dance. */
internal fun saveVideoToGallery(
    context: android.content.Context,
    bytes: ByteArray,
    fileName: String,
    mediaType: String,
): Boolean = saveVideoToGallery(context, bytes.inputStream(), fileName, mediaType)

/**
 * A known video goes to the gallery. Opaque files selected via a video tile can only be saved as files
 * in Downloads. Neither route decodes the bytes or omits the final owner check.
 */
internal fun saveVideoToGallery(
    context: android.content.Context,
    source: java.io.File,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit,
): Boolean =
    if (mediaType == GENERIC_BINARY_MIME) {
        saveDocumentToDownloads(context, source, fileName, mediaType, beforePublish)
    } else {
        source.inputStream().use { saveVideoToGallery(context, it, fileName, mediaType, beforePublish) }
    }

/**
 * Streams a decrypted attachment into the public collection appropriate for its MIME type without reading the whole
 * file into memory. The caller owns and closes [source]; a pending own send passes its retained bytes as a source.
 * [beforePublish] is the caller's owner check at the finalize boundary.
 */
internal fun saveAttachmentToMediaStore(
    context: Context,
    source: AttachmentPlaintext,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit,
): Boolean {
    val normalizedMime = source.verification?.verifiedMime ?: normalizeDocumentMime(mediaType)
    val name = source.verification?.fileName ?: fileName
    return when {
        normalizedMime.startsWith("image/") ->
            saveImageToGallery(context, source, name, normalizedMime, beforePublish)
        normalizedMime.startsWith("video/") -> {
            source.requirePreview("video/*")
            publishVideoToGallery(context, name, normalizedMime, beforePublish, write = source::copyTo)
        }
        else -> publishFileToDownloads(context, name, normalizedMime, beforePublish, write = source::copyTo)
    }
}

/**
 * Stream a reusable general-file artifact into public Downloads. [beforePublish] runs at the finalize boundary and
 * may throw to keep the entry pending and delete it, as the gallery saves do.
 */
internal fun saveDocumentToDownloads(
    context: Context,
    source: java.io.File,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit,
): Boolean = source.inputStream().use { saveFileToDownloads(context, it, fileName, mediaType, beforePublish) }

/** Streams [source] into Download/White Noise without reading it whole. */
private fun saveFileToDownloads(
    context: Context,
    source: java.io.InputStream,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit,
): Boolean =
    publishFileToDownloads(context, fileName, mediaType, beforePublish) { output ->
        source.copyTo(output, DEFAULT_BUFFER_SIZE)
    }

/** Publishes one Downloads entry whose bytes [write] produces, with the same pending-entry and naming rules. */
private fun publishFileToDownloads(
    context: Context,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit,
    write: (java.io.OutputStream) -> Unit,
): Boolean {
    val resolver = context.contentResolver
    val values =
        android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, safeDocumentDisplayName(fileName))
            put(android.provider.MediaStore.Downloads.MIME_TYPE, normalizeDocumentMime(mediaType))
            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/White Noise")
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
    return publishMediaStoreEntry(
        resolver = resolver,
        collection = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
        values = values,
        beforePublish = beforePublish,
        write = write,
    )
}

/** Streams [source] into Movies/White Noise without reading it whole. */
private fun saveVideoToGallery(
    context: android.content.Context,
    source: java.io.InputStream,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit = {},
): Boolean =
    publishVideoToGallery(context, fileName, mediaType, beforePublish) { output ->
        source.copyTo(output, DEFAULT_BUFFER_SIZE)
    }

/** Publishes one gallery video whose bytes [write] produces, with the same pending-entry and naming rules. */
private fun publishVideoToGallery(
    context: android.content.Context,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit = {},
    write: (java.io.OutputStream) -> Unit,
): Boolean {
    val resolver = context.contentResolver
    val values =
        android.content.ContentValues().apply {
            put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, MediaPipeline.safeDisplayName(fileName))
            put(android.provider.MediaStore.Video.Media.MIME_TYPE, mediaType.ifBlank { "video/mp4" })
            put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "Movies/White Noise")
            put(android.provider.MediaStore.Video.Media.IS_PENDING, 1)
        }
    return publishMediaStoreEntry(
        resolver = resolver,
        collection = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        values = values,
        beforePublish = beforePublish,
        write = write,
    )
}

/**
 * Clears the pending MediaStore flag after the publication hook succeeds, deleting the row if any write stage
 * fails. [beforePublish] also runs between the chunks of [write], so a stopped save ends without the rest of its copy.
 */
@Suppress("TooGenericExceptionCaught")
private inline fun publishMediaStoreEntry(
    resolver: android.content.ContentResolver,
    collection: Uri,
    values: android.content.ContentValues,
    noinline beforePublish: () -> Unit = {},
    write: (java.io.OutputStream) -> Unit,
): Boolean {
    val uri =
        retryNullableMediaStoreInsert {
            resolver.insert(collection, values)
        }
    return try {
        val output =
            attachmentSaveStage(AttachmentSaveStage.MEDIASTORE_OPEN) {
                requireAttachmentOutputStream(resolver.openOutputStream(uri))
            }
        attachmentSaveStage(AttachmentSaveStage.MEDIASTORE_WRITE) {
            OwnerCheckedOutputStream(output, beforePublish).use(write)
        }
        attachmentSaveStage(AttachmentSaveStage.MEDIASTORE_FINALIZE) {
            beforePublish()
            values.clear()
            values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
            requireMediaStoreFinalized(resolver.update(uri, values, null, null))
        }
        true
    } catch (failure: Throwable) {
        runCatching { resolver.delete(uri, null, null) }
        throw failure
    }
}

/** Splits a copy into chunks and runs [checkOwner] after each one, which throws once the save must stop. */
private class OwnerCheckedOutputStream(
    output: OutputStream,
    private val checkOwner: () -> Unit,
) : FilterOutputStream(output) {
    /** Writes [length] bytes of [buffer] from [offset] in chunks of at most [DEFAULT_BUFFER_SIZE] bytes. */
    override fun write(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        var written = 0
        while (written < length) {
            val count = minOf(DEFAULT_BUFFER_SIZE, length - written)
            out.write(buffer, offset + written, count)
            written += count
            checkOwner()
        }
    }
}

private fun requireAttachmentOutputStream(output: java.io.OutputStream?): java.io.OutputStream =
    output ?: throw java.io.IOException("MediaStore returned no output stream")

private fun requireMediaStoreFinalized(updatedRows: Int) {
    if (updatedRows <= 0) throw java.io.IOException("MediaStore finalization failed")
}

@VisibleForTesting
internal fun <T : Any> retryNullableMediaStoreInsert(
    attempts: Int = MEDIA_STORE_INSERT_ATTEMPTS,
    onRetry: () -> Unit = { Thread.sleep(MEDIA_STORE_INSERT_RETRY_DELAY_MILLIS) },
    insert: () -> T?,
): T {
    require(attempts > 0)
    repeat(attempts) { attempt ->
        val value =
            attachmentSaveStage(AttachmentSaveStage.MEDIASTORE_INSERT) {
                insert()
            }
        if (value != null) return value
        if (attempt < attempts - 1) {
            attachmentSaveStage(AttachmentSaveStage.MEDIASTORE_INSERT, onRetry)
        }
    }
    throw AttachmentSaveException(AttachmentSaveStage.MEDIASTORE_INSERT)
}

@Suppress("TooGenericExceptionCaught")
private inline fun <T> attachmentSaveStage(
    stage: AttachmentSaveStage,
    block: () -> T,
): T =
    try {
        block()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (failure: AttachmentSaveException) {
        throw failure
    } catch (failure: Throwable) {
        throw AttachmentSaveException(stage, failure)
    }

/**
 * Writes a picker result, which may represent an existing document selected for replacement.
 * Restore a destination that was empty before opening to zero bytes if the write does not complete.
 */
@Suppress("TooGenericExceptionCaught")
internal fun copyDocumentToDestination(
    context: Context,
    source: java.io.File,
    destination: Uri,
    checkCancellation: () -> Unit = {},
    requireOwner: () -> Unit = {},
) {
    fun checkOwner() {
        checkCancellation()
        requireOwner()
        checkCancellation()
    }

    checkOwner()
    val resolver = context.contentResolver
    val wasEmpty = documentReportsEmpty(context, destination)
    checkOwner()
    val output =
        attachmentSaveStage(AttachmentSaveStage.DOCUMENT_DESTINATION_OPEN) {
            resolver.openOutputStream(destination, "w")
                ?: throw IOException("document provider returned no output stream")
        }
    var writeAttempted = false
    val beforeWrite = {
        checkOwner()
        writeAttempted = true
    }
    try {
        attachmentSaveStage(AttachmentSaveStage.DOCUMENT_DESTINATION_WRITE) {
            output.use { destinationStream ->
                checkOwner()
                source.inputStream().use { input ->
                    copyDocumentBytes(input, destinationStream, checkCancellation, beforeWrite)
                }
            }
        }
        checkOwner()
    } catch (failure: Throwable) {
        // The size query is only a basis for restoring bytes. The picker may have returned an existing entry.
        if (wasEmpty && writeAttempted) restoreEmptyDocument(resolver, destination, failure)
        throw failure
    }
}

private fun restoreEmptyDocument(
    resolver: ContentResolver,
    destination: Uri,
    failure: Throwable,
) {
    runCatching {
        resolver.openOutputStream(destination, "wt")?.use {
            // Opening with truncation clears the bytes without replacing the document.
        } ?: throw IOException("Could not clear the incomplete attachment")
    }.exceptionOrNull()
        ?.takeIf { it !== failure }
        ?.let(failure::addSuppressed)
}

private fun copyDocumentBytes(
    input: InputStream,
    output: OutputStream,
    checkCancellation: () -> Unit,
    beforeWrite: () -> Unit,
) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        checkCancellation()
        val count = input.read(buffer)
        if (count < 0) break
        beforeWrite()
        output.write(buffer, 0, count)
    }
}
