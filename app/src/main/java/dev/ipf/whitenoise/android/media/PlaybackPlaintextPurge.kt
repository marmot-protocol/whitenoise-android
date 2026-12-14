package dev.ipf.whitenoise.android.media

import java.io.File

/**
 * Directories holding decrypted per-message playback copies, each named by [playbackPlaintextFileName]. A message
 * that disappears or is deleted for everyone must not leave its copy here (#674).
 */
internal val PlaybackPlaintextDirectories: List<String> = listOf(MediaCacheDirs.VOICE, MediaCacheDirs.VIDEO)

private val CiphertextSha256Pattern = Regex("^[0-9a-fA-F]{64}$")

/**
 * Only v2 playback copies passed the native preview checks. Purge also recognizes legacy copies by message id or, when
 * it knows only an expired attachment, by [ciphertextSha256] (written lowercase; ignored unless 64 hex digits).
 */
internal fun playbackPlaintextFileName(
    messageIdHex: String,
    attachmentIndex: Int,
    sourceEpoch: ULong,
    extension: String,
    ciphertextSha256: String? = null,
): String {
    val hash = ciphertextSha256?.takeIf(CiphertextSha256Pattern::matches)?.lowercase()
    return "$messageIdHex-$attachmentIndex-$sourceEpoch${hash?.let { "-$it" }.orEmpty()}.v2.$extension"
}

/** One playback copy, or a publication's temp file for it, identified from its name. */
internal data class PlaybackPlaintextName(
    val messageIdHex: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
    /** Lowercase ciphertext hash; null for a copy written before names carried it. */
    val ciphertextSha256: String? = null,
)

// The message id stops at the first dot, so a publication temp suffix (`.cache-<n>-<nanos>.tmp`, nanos may be
// negative) can never be read back as part of the id. The id is the shortest that fits, so a hash made only of
// decimal digits is read as the hash, not as an epoch with the real index and epoch pulled into the id.
private val PlaybackPlaintextNamePattern =
    Regex("""^([^.]+?)-(\d+)-(\d+)(?:-([0-9a-fA-F]{64}))?(?:\.v2)?\.[A-Za-z0-9]+(?:\.cache-[0-9-]+\.tmp)?$""")

/** Parses a [playbackPlaintextFileName] or its publication temp file; anything else is not a playback copy. */
internal fun parsePlaybackPlaintextName(fileName: String): PlaybackPlaintextName? {
    val match = PlaybackPlaintextNamePattern.matchEntire(fileName) ?: return null
    val groups = match.groupValues
    val messageIdHex = groups[1]
    val hash = groups[4]
    val attachmentIndex = groups[2].toIntOrNull()
    val sourceEpoch = groups[3].toULongOrNull()
    return if (attachmentIndex != null && sourceEpoch != null) {
        PlaybackPlaintextName(messageIdHex, attachmentIndex, sourceEpoch, hash.lowercase().ifEmpty { null })
    } else {
        null
    }
}

/**
 * Deletes exactly the playback copies of [messageIdsHex] (compared case-insensitively) and of attachments with one
 * of [ciphertextSha256]. Another message whose id merely starts with one of them (`abc` and `abcd`) keeps its
 * copies. Publications captured before the purge are fenced first, even ones with no file yet, so none can land
 * after it. Returns the copies found.
 */
internal fun purgeMessagePlaybackPlaintext(
    cacheRoot: File,
    messageIdsHex: Set<String>,
    ciphertextSha256: Set<String> = emptySet(),
): Set<PlaybackPlaintextName> {
    if (messageIdsHex.isEmpty() && ciphertextSha256.isEmpty()) return emptySet()
    val wantedIds = messageIdsHex.mapTo(HashSet()) { it.lowercase() }
    val wantedHashes = ciphertextSha256.mapTo(HashSet()) { it.lowercase() }
    AttachmentCachePublication.fenceMessagePublications(wantedIds, wantedHashes)
    return deletePlaybackPlaintext(cacheRoot) { name ->
        name.messageIdHex.lowercase() in wantedIds || name.ciphertextSha256 in wantedHashes
    }
}

/**
 * Deletes the playback copies under [cacheRoot] that [matches]; callers fence publications first. A copy
 * a player or reader holds goes when its last hold is released. Returns the copies found. Call it off the main thread.
 */
private fun deletePlaybackPlaintext(
    cacheRoot: File,
    matches: (PlaybackPlaintextName) -> Boolean,
): Set<PlaybackPlaintextName> {
    val purged = HashSet<PlaybackPlaintextName>()
    PlaybackPlaintextDirectories.forEach { name ->
        File(cacheRoot, name).listFiles()?.forEach { file ->
            val parsed = parsePlaybackPlaintextName(file.name)?.takeIf(matches)
            if (parsed != null && file.isFile) {
                runCatching { AttachmentPlaintextCache.deleteNowOrOnRelease(file) }
                purged += parsed
            }
        }
    }
    return purged
}
