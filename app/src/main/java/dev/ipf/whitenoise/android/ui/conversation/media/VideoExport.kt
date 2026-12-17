package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.attachmentLabel
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.opaqueFile
import dev.ipf.whitenoise.android.media.permitsPreview
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.media.useClosingOffMain
import dev.ipf.whitenoise.android.media.verifiedMime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Keeps the name, MIME, and message-removal check that belong to the held playback bytes together for gallery and
 * share exports. Callers invoke [assertCurrent] immediately before publishing into MediaStore or a share chooser.
 */
internal data class VideoExport(
    val file: File,
    val fileName: String,
    val mediaType: String,
    val assertCurrent: () -> Unit = {},
)

/** Combines a caller's export-owner precondition with [VideoExport.assertCurrent] for publication gates. */
internal fun VideoExport.publishGate(beforePublish: () -> Unit): () -> Unit =
    {
        beforePublish()
        assertCurrent()
    }

/**
 * A playback cache hit has lost its in-memory verdict. Request only the native metadata again, and never use
 * a sender's extension when a received video can no longer be verified. Local uploads may predate native storage.
 */
internal suspend fun File.videoExport(
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    lookup: suspend () -> AttachmentVerificationFfi?,
): VideoExport {
    val verification = documentVerification ?: if (mine && reference.sourceEpoch == 0uL) null else lookup()
    if (verification == null && mine) return VideoExport(this, reference.attachmentLabel, reference.mediaType)
    return verifiedVideoExport(verification)
}

/** Only a positive native verdict can select a video MIME. Unknown containers stay opaque. */
private fun File.verifiedVideoExport(verification: AttachmentVerificationFfi?): VideoExport =
    when {
        verification?.opaqueFile == true -> VideoExport(this, verification.fileName, GENERIC_BINARY_MIME)
        verification?.permitsPreview("video/*") == true ->
            VideoExport(this, verification.fileName, verification.verifiedMime)
        else -> throw IOException("video export lacks verified metadata")
    }

/**
 * Exports a local upload video without leaving an unowned playback copy behind: reuses an already-live playback copy
 * under an ordinary hold when one exists (never disturbing active viewers), otherwise streams a native lease directly
 * or writes an unindexed export-only temp file that is deleted unconditionally in `finally`. Enforces
 * [isMessageCurrent] before acquiring, after writing, and via [VideoExport.assertCurrent] before publication.
 */
@Suppress("LongParameterList")
internal suspend fun <T> withLocalUploadVideoExport(
    context: Context,
    cachedPlaybackFile: File?,
    reference: MediaAttachmentReferenceFfi,
    lookup: suspend () -> AttachmentVerificationFfi?,
    acquireSource: suspend () -> AttachmentPlaintext,
    isMessageCurrent: () -> Boolean = { true },
    use: suspend (VideoExport) -> T,
): T {
    val assertCurrent = removalAssertion(isMessageCurrent)
    assertCurrent()
    if (cachedPlaybackFile != null) {
        holdCacheFileInUse(cachedPlaybackFile)
        try {
            val present = withContext(Dispatchers.IO) { AttachmentPlaintextCache.isHeldFilePresent(cachedPlaybackFile) }
            if (present) {
                assertCurrent()
                return use(
                    cachedPlaybackFile
                        .videoExport(reference, mine = true, lookup = lookup)
                        .copy(assertCurrent = assertCurrent),
                )
            }
        } finally {
            releaseCacheFileInUse(cachedPlaybackFile)
        }
    }
    return acquireSource().useClosingOffMain { source ->
        assertCurrent()
        if (source is AttachmentPlaintext.Lease) {
            val file = source.verification?.let { VerifiedDocument(source.file, it) } ?: source.file
            use(file.videoExport(reference, mine = true, lookup = lookup).copy(assertCurrent = assertCurrent))
        } else {
            withExportOnlyVideoTempFile(context, source, reference, lookup, assertCurrent, use)
        }
    }
}

/** Writes in-memory upload bytes to an unindexed ephemeral export file and deletes it on exit, failure, or cancel. */
@Suppress("LongParameterList", "SuspendFunInFinallySection") // Runs under NonCancellable + Dispatchers.IO for cleanup.
private suspend fun <T> withExportOnlyVideoTempFile(
    context: Context,
    source: AttachmentPlaintext,
    reference: MediaAttachmentReferenceFfi,
    lookup: suspend () -> AttachmentVerificationFfi?,
    assertCurrent: () -> Unit,
    use: suspend (VideoExport) -> T,
): T {
    val exportFile = EphemeralPlaybackStore.allocateFile(context.cacheDir, MediaCacheDirs.VIDEO)
    holdCacheFileInUse(exportFile)
    return try {
        withContext(Dispatchers.IO) {
            exportFile.parentFile?.mkdirs()
            FileOutputStream(exportFile).use { output -> source.copyTo(output) }
        }
        assertCurrent()
        val exported = source.verification?.let { VerifiedDocument(exportFile, it) } ?: exportFile
        use(exported.videoExport(reference, mine = true, lookup = lookup).copy(assertCurrent = assertCurrent))
    } finally {
        AttachmentPlaintextCache.unprotectPublicationFile(exportFile, deleteOnLastRelease = true)
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                AttachmentPlaintextCache.deleteNowOrOnRelease(exportFile)
            }
        }
    }
}

/** Wraps [isMessageCurrent] into a throwing publication gate for video exports. */
private fun removalAssertion(isMessageCurrent: () -> Boolean): () -> Unit =
    {
        if (!isMessageCurrent()) throw IOException("video export aborted: message removed")
    }

/**
 * A playback copy can outlive its native asset. If its verdict is gone, acquire fresh verified bytes
 * under the live policy. Never attach the new verdict to the old file or retry a refused verdict.
 */
@Suppress("LongParameterList")
internal suspend fun <T> File?.withVerifiedVideoExport(
    lookup: suspend () -> AttachmentVerificationFfi?,
    canAcquire: () -> Boolean,
    acquire: suspend () -> AttachmentPlaintext,
    isMessageCurrent: () -> Boolean = { true },
    use: suspend (VideoExport) -> T,
): T {
    val assertCurrent = removalAssertion(isMessageCurrent)
    assertCurrent()
    val cached = this
    if (cached != null) {
        holdCacheFileInUse(cached)
        try {
            val present = withContext(Dispatchers.IO) { AttachmentPlaintextCache.isHeldFilePresent(cached) }
            val verification = if (present) cached.documentVerification ?: lookup() else null
            if (verification != null) {
                assertCurrent()
                return use(cached.verifiedVideoExport(verification).copy(assertCurrent = assertCurrent))
            }
        } finally {
            releaseCacheFileInUse(cached)
        }
    }
    if (!canAcquire()) throw IOException("video acquisition blocked")
    return acquire().useClosingOffMain { source ->
        assertCurrent()
        val lease = source as? AttachmentPlaintext.Lease ?: throw IOException("video export needs a verified lease")
        use(lease.file.verifiedVideoExport(lease.verification).copy(assertCurrent = assertCurrent))
    }
}
