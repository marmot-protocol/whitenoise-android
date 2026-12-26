package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.core.ConversationTranscriptExport
import java.io.File
import java.nio.file.Files

/**
 * Names of the `cacheDir` subdirectories that hold decrypted media plaintext.
 *
 * These are privacy-cleanup targets: the conversation UI creates them and the
 * sign-out wipe deletes them. Centralizing the names here keeps the create and
 * wipe sites from drifting apart — a silent rename on one side would otherwise
 * leave decrypted plaintext behind.
 */
object MediaCacheDirs {
    const val ORIGINALS = "decrypted-media"
    const val DISPLAY_THUMBNAILS = "display-thumbnails-v1"
    const val DISPLAY_AVATARS = "display-avatars-v1"
    const val VOICE = "voice_attachments"
    const val VIDEO = "video_attachments"
    const val SHARED = "shared_media"
    const val TRANSCRIPT_SAVES = "transcript_saves"
    const val NATIVE_ATTACHMENT_LEASES = "native_attachment_leases"
    const val COMPOSER_PASTE = "composer_paste"

    /** Private temporary copies of PDFs open in the in-app reader; no FileProvider path exposes them. */
    const val DOCUMENT_READER = "document_reader"

    /** Private downloads of referenced Nostr videos open in the isolated player; no FileProvider path exposes them. */
    const val NOSTR_VIDEO = "nostr_video"

    /** Private snapshots of large picks that the native runtime uploads from a path. */
    const val UPLOAD_SOURCES = "upload_sources"

    /** Composer camera captures the camera app writes through the FileProvider before they are attached. */
    const val CAMERA = "camera"
}

/**
 * Deletes session-owned plaintext directories while keeping shared-reader leases alive. Camera and paste files named
 * in [keptOriginals] belong to a surviving account's send and stay; null means ownership could not be read, so those
 * folders are left alone and reported.
 */
internal fun wipeSessionAttachmentPlaintext(
    cacheRoot: File,
    noBackupRoot: File,
    keptOriginals: Set<String>? = emptySet(),
    onFailure: (String, Throwable) -> Unit,
) {
    EphemeralPlaybackStore.forgetUnder(cacheRoot)
    listOf(
        MediaCacheDirs.VOICE,
        MediaCacheDirs.VIDEO,
        MediaCacheDirs.NATIVE_ATTACHMENT_LEASES,
        MediaCacheDirs.UPLOAD_SOURCES,
        MediaCacheDirs.DOCUMENT_READER,
        MediaCacheDirs.NOSTR_VIDEO,
    ).forEach { name ->
        runCatching {
            check(File(cacheRoot, name).deleteRecursively()) { "failed to delete session plaintext directory" }
        }.onFailure { failure -> onFailure(name, failure) }
    }
    OutgoingMediaDirs.originals(cacheRoot, noBackupRoot).forEach { (name, directory) ->
        runCatching {
            check(keptOriginals != null && deleteUnkeptOriginals(directory, keptOriginals)) {
                "failed to delete outgoing originals"
            }
        }.onFailure { failure -> onFailure(name, failure) }
    }
}

/**
 * Evicts disposable playback copies while respecting reader and publication holds. Persistent encrypted envelopes and
 * session-owned working files carry no account identifier, so a remaining file keeps an inactive wipe partial.
 * Camera and paste files named in [keptOriginals] are owned by a surviving account's send and do not count.
 */
internal fun clearInactivePlaybackAndCheckRemaining(
    cacheRoot: File,
    noBackupRoot: File,
    keptOriginals: Set<String>? = emptySet(),
): Boolean {
    listOf(MediaCacheDirs.VOICE, MediaCacheDirs.VIDEO).forEach { name ->
        AttachmentPlaintextCache.clearUnheldFiles(File(cacheRoot, name))
    }
    val exported = setOf(MediaCacheDirs.SHARED, ConversationTranscriptExport.CacheDirName)
    val privateCaches =
        listOf(
            MediaCacheDirs.ORIGINALS,
            MediaCacheDirs.DISPLAY_THUMBNAILS,
            MediaCacheDirs.VOICE,
            MediaCacheDirs.VIDEO,
            MediaCacheDirs.DOCUMENT_READER,
            MediaCacheDirs.NOSTR_VIDEO,
            MediaCacheDirs.NATIVE_ATTACHMENT_LEASES,
            MediaCacheDirs.COMPOSER_PASTE,
            MediaCacheDirs.UPLOAD_SOURCES,
            MediaCacheDirs.CAMERA,
        )
    // Captures and pastes not named by a send carry no owner either. Collection copies are prefixed for wipe.
    val owned = keptOriginals.orEmpty()
    val durable = listOf(OutgoingMediaDirs.camera(noBackupRoot), OutgoingMediaDirs.composerPaste(noBackupRoot))
    return (privateCaches + exported).any { name ->
        hasFile(File(cacheRoot, name)) { if (name in exported) isUnownedPrivateShare(it) else it !in owned }
    } ||
        durable.any { directory -> hasFile(directory) { it !in owned } }
}

/** Whether [directory] holds a regular file whose name [counts]. */
private fun hasFile(
    directory: File,
    counts: (String) -> Boolean,
): Boolean {
    val root = directory.toPath()
    return !Files.notExists(root) &&
        Files.walk(root).use { entries ->
            entries.anyMatch { Files.isRegularFile(it) && counts(it.fileName.toString()) }
        }
}
