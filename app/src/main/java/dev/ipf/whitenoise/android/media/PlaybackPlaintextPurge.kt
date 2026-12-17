package dev.ipf.whitenoise.android.media

import java.io.File

/**
 * Directories holding ephemeral decrypted playback copies. Live playback files use randomized CSPRNG names tracked
 * in memory by [EphemeralPlaybackStore]; legacy metadata-named files from older builds are still recognized by
 * [parsePlaybackPlaintextName] for upgrade cleanup and message removal (#674, #5397).
 */
internal val PlaybackPlaintextDirectories: List<String> = listOf(MediaCacheDirs.VOICE, MediaCacheDirs.VIDEO)

private val CiphertextSha256Pattern = Regex("^[0-9a-fA-F]{64}$")
private val EphemeralPlaybackFileNamePattern = Regex("""^ephemeral-[0-9a-f]{32}\.bin$""")

/** True when [fileName] is a randomized, metadata-free ephemeral playback filename from [EphemeralPlaybackStore]. */
internal fun isEphemeralPlaybackFileName(fileName: String): Boolean = EphemeralPlaybackFileNamePattern.matches(fileName)

/**
 * Legacy metadata-bearing playback filename format kept only so tests and upgrade purges can recognize files written
 * by older builds. Production writers must allocate randomized filenames through [EphemeralPlaybackStore] instead.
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
    val purgedEphemeral = EphemeralPlaybackStore.purgeMessages(cacheRoot, wantedIds, wantedHashes)
    val purgedLegacy =
        deletePlaybackPlaintext(cacheRoot) { name ->
            name.messageIdHex.lowercase() in wantedIds || name.ciphertextSha256 in wantedHashes
        }
    return purgedEphemeral + purgedLegacy
}

/**
 * Updates the app-backgrounded playback publication gate. Entering background fences pending publications so late
 * foreground materializations cannot write plaintext while backgrounded; returning to foreground re-enables them.
 */
internal fun setEphemeralPlaybackAppBackgrounded(
    backgrounded: Boolean,
    cacheRoot: File? = null,
) {
    if (backgrounded) AttachmentCachePublication.fencePlaybackBackgroundPublications()
    EphemeralPlaybackStore.setAppBackgrounded(backgrounded, cacheRoot)
}

/**
 * Fences in-flight ephemeral playback publications across [AttachmentCachePublication] and [EphemeralPlaybackStore] so
 * no publication waiting on source bytes or temp-file rename can commit after app backgrounding. Returns the fenced
 * store generation so an async IO sweep can skip entries created after a quick return to foreground. Safe on Main.
 */
internal fun fenceEphemeralPlaybackBackgroundPublications(cacheRoot: File? = null): Long {
    AttachmentCachePublication.fencePlaybackBackgroundPublications()
    return EphemeralPlaybackStore.fencePendingPublications(cacheRoot)
}

/**
 * Sweeps every regular file inside `voice_attachments/` and `video_attachments/` under [cacheRoot] regardless of age —
 * removing ephemeral playback copies, abandoned publication temps, voice-draft playback temps, and any legacy
 * metadata-named copies from older builds — while respecting active holds and collection draft sources. When
 * [retireHeld] is true (as on app backgrounding), held files are retired from reusable lookup while retaining their
 * purge identity until their last hold releases. Pass [maxGeneration] and [fencePending] = false from an async sweep
 * whose caller already fenced synchronously on Main so a quick foreground return is never disturbed. Call off Main.
 */
internal fun sweepEphemeralPlaybackPlaintext(
    cacheRoot: File,
    retireHeld: Boolean = false,
    maxGeneration: Long? = null,
    fencePending: Boolean = retireHeld,
    skipUntrackedModifiedAtOrAfterMs: Long? = null,
) {
    if (fencePending) fenceEphemeralPlaybackBackgroundPublications(cacheRoot)
    PlaybackPlaintextDirectories.forEach { name ->
        runCatching {
            AttachmentPlaintextCache.clearUnheldFiles(
                directory = File(cacheRoot, name),
                retireHeld = retireHeld,
                preserveDrafts = true,
                removeEmptyDirectory = false,
                shouldSkip = { file ->
                    val newerTracked =
                        maxGeneration != null && EphemeralPlaybackStore.isFromNewerGeneration(file, maxGeneration)
                    val newerUntracked =
                        skipUntrackedModifiedAtOrAfterMs != null &&
                            !EphemeralPlaybackStore.isKnownFile(file) &&
                            file.lastModified() >= skipUntrackedModifiedAtOrAfterMs
                    newerTracked || newerUntracked
                },
            )
        }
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
