package dev.ipf.whitenoise.android.media

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private const val SHARED_MEDIA_MESSAGE_INDEX = "shared_media_message_index"
private const val MESSAGE_TAG_DOMAIN = "msg"
private const val CIPHERTEXT_TAG_DOMAIN = "sha256"
private const val MAX_TRACKED_SHARED_MEDIA = 512
private const val ENTRY_DELIMITER = "|"
private const val ENTRY_FIELD_COUNT = 3
private val sharedMediaIndexLock = Any()

private data class TrackedSharedMediaEntry(
    val fileName: String,
    val messageTag: String,
    val ciphertextTag: String,
) {
    fun encode(): String = "$fileName$ENTRY_DELIMITER$messageTag$ENTRY_DELIMITER$ciphertextTag"
}

/**
 * Records a staged `shared_media/` copy under install-local HMAC tags for [messageIdHex] and [ciphertextSha256] so
 * message expiry or delete-for-everyone can revoke its FileProvider grant and delete it, including across restarts.
 * Call from disk IO while holding the shared-plaintext write lock.
 */
internal fun recordSharedMediaMessageFile(
    context: Context,
    file: File,
    messageIdHex: String? = null,
    ciphertextSha256: String? = null,
) {
    if (file.parentFile?.name != MediaCacheDirs.SHARED) return
    val messageTag = messageIdHex?.let { sharedPlaintextIdentifierTag(context, MESSAGE_TAG_DOMAIN, it) }.orEmpty()
    val ciphertextTag =
        ciphertextSha256?.let { sharedPlaintextIdentifierTag(context, CIPHERTEXT_TAG_DOMAIN, it) }.orEmpty()
    if (messageTag.isEmpty() && ciphertextTag.isEmpty()) return
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        val live =
            existing
                .filter { entry -> entry.fileName != file.name && File(sharedDir, entry.fileName).isFile }
                .takeLast(MAX_TRACKED_SHARED_MEDIA - 1)
        val updated = live + TrackedSharedMediaEntry(file.name, messageTag, ciphertextTag)
        writeTrackedEntries(context, updated)
    }
}

/** Drops index entries for staged `shared_media/` files that were cancelled or deleted before handoff. */
internal fun forgetSharedMediaMessageFiles(
    context: Context,
    files: Collection<File>,
) {
    val names = files.mapTo(HashSet()) { it.name }
    if (names.isEmpty()) return
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        val remaining = existing.filterNot { it.fileName in names }
        if (remaining.size != existing.size) writeTrackedEntries(context, remaining)
    }
}

/** Removes index entries whose backing file in `shared_media/` has already been evicted or wiped. */
internal fun pruneMissingSharedMediaIndexEntries(context: Context) {
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        val live = existing.filter { entry -> File(sharedDir, entry.fileName).isFile }
        if (live.size != existing.size) writeTrackedEntries(context, live)
    }
}

/**
 * Fences in-flight publications and then revokes FileProvider grants and deletes every tracked `shared_media/` file
 * belonging to [messageIdsHex] or [ciphertextSha256]. Serializes with writers via [sharedPlaintextMutex].
 */
internal suspend fun purgeMessageSharedPlaintext(
    context: Context,
    messageIdsHex: Set<String>,
    ciphertextSha256: Set<String> = emptySet(),
    onFailure: (String, Throwable) -> Unit = { _, _ -> },
): Set<String> {
    if (messageIdsHex.isEmpty() && ciphertextSha256.isEmpty()) return emptySet()
    AttachmentCachePublication.fenceMessagePublications(messageIdsHex, ciphertextSha256)
    return withContext(Dispatchers.IO) {
        sharedPlaintextMutex.withLock {
            purgeTrackedSharedMediaLocked(context, messageIdsHex, ciphertextSha256, onFailure)
        }
    }
}

private fun purgeTrackedSharedMediaLocked(
    context: Context,
    messageIdsHex: Set<String>,
    ciphertextSha256: Set<String>,
    onFailure: (String, Throwable) -> Unit,
): Set<String> {
    val wantedMessageTags = computeTags(context, MESSAGE_TAG_DOMAIN, messageIdsHex)
    val wantedCiphertextTags = computeTags(context, CIPHERTEXT_TAG_DOMAIN, ciphertextSha256)
    if (wantedMessageTags.isEmpty() && wantedCiphertextTags.isEmpty()) return emptySet()
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    val purged = HashSet<String>()
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        if (existing.isNotEmpty()) {
            val remaining = mutableListOf<TrackedSharedMediaEntry>()
            for (entry in existing) {
                val file = File(sharedDir, entry.fileName)
                if (entry.matchesTags(wantedMessageTags, wantedCiphertextTags)) {
                    revokeSharedPlaintextGrant(context, file, MediaCacheDirs.SHARED, onFailure)
                    runCatching { AttachmentPlaintextCache.deleteNowOrOnRelease(file) }
                        .onFailure { onFailure(MediaCacheDirs.SHARED, it) }
                    purged += entry.fileName
                } else if (file.isFile) {
                    remaining += entry
                }
            }
            if (remaining.size != existing.size) writeTrackedEntries(context, remaining)
        }
    }
    return purged
}

private fun TrackedSharedMediaEntry.matchesTags(
    messageTags: Set<String>,
    ciphertextTags: Set<String>,
): Boolean = messageTag in messageTags || ciphertextTag in ciphertextTags

private fun computeTags(
    context: Context,
    domain: String,
    values: Set<String>,
): Set<String> =
    values.mapNotNullTo(HashSet()) { value ->
        sharedPlaintextIdentifierTag(context, domain, value, createKeyIfMissing = false)
    }

private fun readTrackedEntries(context: Context): List<TrackedSharedMediaEntry> {
    val preferences = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
    val raw = preferences.getStringSet(SHARED_MEDIA_MESSAGE_INDEX, emptySet()).orEmpty()
    return raw.mapNotNull(::decodeEntry)
}

private fun writeTrackedEntries(
    context: Context,
    entries: List<TrackedSharedMediaEntry>,
) {
    val preferences = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
    val encoded = entries.mapTo(HashSet()) { it.encode() }
    preferences.edit().putStringSet(SHARED_MEDIA_MESSAGE_INDEX, encoded).commit()
}

private fun decodeEntry(raw: String): TrackedSharedMediaEntry? {
    val parts = raw.split(ENTRY_DELIMITER)
    if (parts.size != ENTRY_FIELD_COUNT || parts[0].isEmpty()) return null
    return TrackedSharedMediaEntry(parts[0], parts[1], parts[2])
}
