package dev.ipf.whitenoise.android.media

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.parseMediaImetaTag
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

/** Deletes session-owned plaintext directories while keeping shared-reader leases alive. */
internal fun wipeSessionAttachmentPlaintext(
    cacheRoot: File,
    onFailure: (String, Throwable) -> Unit,
) {
    listOf(
        MediaCacheDirs.VOICE,
        MediaCacheDirs.VIDEO,
        MediaCacheDirs.COMPOSER_PASTE,
        MediaCacheDirs.NATIVE_ATTACHMENT_LEASES,
        MediaCacheDirs.UPLOAD_SOURCES,
        MediaCacheDirs.DOCUMENT_READER,
        MediaCacheDirs.NOSTR_VIDEO,
        MediaCacheDirs.CAMERA,
    ).forEach { name ->
        runCatching {
            check(File(cacheRoot, name).deleteRecursively()) {
                "failed to delete session plaintext directory"
            }
        }.onFailure { failure -> onFailure(name, failure) }
    }
}

/**
 * Evicts disposable playback copies while respecting reader and publication holds. Persistent encrypted envelopes and
 * session-owned working files carry no account identifier, so a remaining file keeps an inactive wipe partial.
 */
internal fun clearInactivePlaybackAndCheckRemaining(cacheRoot: File): Boolean {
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
    return (privateCaches + exported).any { name ->
        val root = File(cacheRoot, name).toPath()
        !Files.notExists(root) &&
            Files.walk(root).use { entries ->
                entries.anyMatch { file ->
                    Files.isRegularFile(file) && (name !in exported || isUnownedPrivateShare(file.fileName.toString()))
                }
            }
    }
}

/**
 * Android-only media helpers.
 *
 * MarmotKit owns the encrypted-media wire format and its validation. Android
 * only asks MarmotKit to parse tags for optimistic/legacy records that do not
 * yet have an authoritative [dev.ipf.marmotkit.TimelineMessageRecordFfi.media]
 * projection.
 */
object MediaReferenceSupport {
    private const val TAG_NAME = "imeta"

    /**
     * Parse optimistic/compatibility tags through MarmotKit. Projected timeline
     * rows must consume their typed `media` list directly, including when it is
     * empty (an empty projection is authoritative).
     */
    fun parseAllImetaTags(
        tags: List<MessageTagFfi>,
        sourceEpoch: ULong,
    ): List<MediaAttachmentReferenceFfi> =
        try {
            parseAllImetaTags(tags, sourceEpoch, ::parseMediaImetaTag)
        } catch (_: LinkageError) {
            // Local JVM callers have no Android ABI library. The instrumented
            // fuzz test invokes the native parser directly before this wrapper,
            // so this compatibility fallback cannot create false native coverage.
            emptyList()
        }

    internal fun parseAllImetaTags(
        tags: List<MessageTagFfi>,
        sourceEpoch: ULong,
        parser: (MessageTagFfi, ULong) -> MediaAttachmentReferenceFfi,
    ): List<MediaAttachmentReferenceFfi> =
        tags.mapNotNull { tag ->
            if (tag.values.firstOrNull() != TAG_NAME) return@mapNotNull null
            // Only typed parser rejection is omission. Linkage/programming
            // failures must escape so a test cannot claim native coverage when
            // MarmotKit was never loaded.
            try {
                parser(tag, sourceEpoch)
            } catch (_: MarmotKitException) {
                null
            }
        }

    fun parseImetaTag(
        tags: List<MessageTagFfi>,
        sourceEpoch: ULong,
    ): MediaAttachmentReferenceFfi? = parseAllImetaTags(tags, sourceEpoch).firstOrNull()

    fun isImageMedia(ref: MediaAttachmentReferenceFfi): Boolean =
        dev.ipf.whitenoise.android.ui.conversation.media
            .documentAttachmentKind(ref.mediaType, ref.fileName) == null &&
            ref.mediaType.startsWith("image/", ignoreCase = true)

    fun isAudioMedia(ref: MediaAttachmentReferenceFfi): Boolean =
        dev.ipf.whitenoise.android.ui.conversation.media
            .documentAttachmentKind(ref.mediaType, ref.fileName) == null &&
            ref.mediaType.startsWith("audio/", ignoreCase = true)

    fun isVideoMedia(ref: MediaAttachmentReferenceFfi): Boolean =
        dev.ipf.whitenoise.android.ui.conversation.media
            .documentAttachmentKind(ref.mediaType, ref.fileName) == null &&
            ref.mediaType.startsWith("video/", ignoreCase = true)
}
