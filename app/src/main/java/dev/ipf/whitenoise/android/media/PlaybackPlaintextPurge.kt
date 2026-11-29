package dev.ipf.whitenoise.android.media

import java.io.File

/**
 * Directories holding decrypted per-message playback copies, each named by [playbackPlaintextFileName]. A message
 * that disappears or is deleted for everyone must not leave its copy here (#674).
 */
internal val PlaybackPlaintextDirectories: List<String> = listOf(MediaCacheDirs.VOICE, MediaCacheDirs.VIDEO)

/** The one name format every voice and video playback copy uses, so a purge can find a message's copies by id. */
internal fun playbackPlaintextFileName(
    messageIdHex: String,
    attachmentIndex: Int,
    sourceEpoch: ULong,
    extension: String,
): String = "$messageIdHex-$attachmentIndex-$sourceEpoch.$extension"

/** One playback copy, or a publication's temp file for it, identified from its name. */
internal data class PlaybackPlaintextName(
    val messageIdHex: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
)

// The message id stops at the first dot, so a publication temp suffix (`.cache-<n>-<nanos>.tmp`, nanos may be
// negative) can never be read back as part of the id.
private val PlaybackPlaintextNamePattern = Regex("""^([^.]+)-(\d+)-(\d+)\.[A-Za-z0-9]+(?:\.cache-[0-9-]+\.tmp)?$""")

/** Parses a [playbackPlaintextFileName] or its publication temp file; anything else is not a playback copy. */
internal fun parsePlaybackPlaintextName(fileName: String): PlaybackPlaintextName? {
    val (messageIdHex, index, epoch) = PlaybackPlaintextNamePattern.matchEntire(fileName)?.destructured ?: return null
    val attachmentIndex = index.toIntOrNull()
    val sourceEpoch = epoch.toULongOrNull()
    return if (attachmentIndex != null && sourceEpoch != null) {
        PlaybackPlaintextName(messageIdHex, attachmentIndex, sourceEpoch)
    } else {
        null
    }
}

/**
 * Deletes exactly the playback copies of [messageIdsHex], compared case-insensitively. Another message whose id
 * merely starts with one of them (`abc` and `abcd`) keeps its copies. Publications of these messages captured
 * before the purge are fenced first, even ones with no file yet, so none can land after it. Returns the copies found.
 */
internal fun purgeMessagePlaybackPlaintext(
    cacheRoot: File,
    messageIdsHex: Set<String>,
): Set<PlaybackPlaintextName> {
    if (messageIdsHex.isEmpty()) return emptySet()
    val wanted = messageIdsHex.mapTo(HashSet()) { it.lowercase() }
    AttachmentCachePublication.fenceMessagePublications(wanted)
    return deletePlaybackPlaintext(cacheRoot) { it.lowercase() in wanted }
}

/** Deletes every playback copy after fencing every earlier publication, for a purge that cannot name its messages. */
internal fun purgeAllPlaybackPlaintext(cacheRoot: File): Set<PlaybackPlaintextName> {
    AttachmentCachePublication.fenceAllPublications()
    return deletePlaybackPlaintext(cacheRoot) { true }
}

/**
 * Deletes the playback copies under [cacheRoot] whose message id [matches]; callers fence publications first. A copy
 * a player or reader holds goes when its last hold is released. Returns the copies found. Call it off the main thread.
 */
private fun deletePlaybackPlaintext(
    cacheRoot: File,
    matches: (messageIdHex: String) -> Boolean,
): Set<PlaybackPlaintextName> {
    val purged = HashSet<PlaybackPlaintextName>()
    PlaybackPlaintextDirectories.forEach { name ->
        File(cacheRoot, name).listFiles()?.forEach { file ->
            val parsed = parsePlaybackPlaintextName(file.name)?.takeIf { matches(it.messageIdHex) }
            if (parsed != null && file.isFile) {
                runCatching { AttachmentPlaintextCache.deleteNowOrOnRelease(file) }
                purged += parsed
            }
        }
    }
    return purged
}
