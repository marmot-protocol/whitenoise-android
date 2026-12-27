@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.media

import android.content.Context
import dev.ipf.whitenoise.android.state.isCollectionDraftSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val SHARED_MEDIA_INDEX_MIGRATED = "shared_media_message_index_migrated_v1"
private const val MAX_TRACKED_SHARED_MEDIA = 512
private const val MAX_PENDING_REBINDS = 256
private val ACCOUNT_SCOPE_PREFIX_REGEX = Regex("^account_[0-9a-fA-F]+_")
private val LEGACY_ATTACHMENT_STEM_PREFIXES = listOf("document_", "message_", "share_")
internal val sharedMediaIndexLock = Any()
internal val stagedBodyTokens = ConcurrentHashMap<String, AttachmentBodyFence.Token>()
private val pendingMessageRebinds = ConcurrentHashMap<String, ReboundMessageTarget>()
internal val stagedMessageFenceGenerations = ConcurrentHashMap<String, Long>()

private data class ReboundMessageTarget(
    val confirmedMessageIdHex: String,
    val ciphertextSha256ByIndex: List<String>,
    val recordedAtMillis: Long,
)

/**
 * Records an in-memory alias from [tempMessageIdHex] to [confirmedMessageIdHex] and its uploaded attachment hashes
 * synchronously at send confirmation so an in-flight share staged under the temporary ID immediately binds to the
 * canonical identity.
 */
internal fun recordPendingSharedMediaRebind(
    tempMessageIdHex: String,
    confirmedMessageIdHex: String,
    ciphertextSha256ByIndex: List<String> = emptyList(),
) {
    val tempKey = tempMessageIdHex.trim().lowercase(Locale.ROOT)
    val confirmed = confirmedMessageIdHex.trim()
    if (tempKey.isEmpty() || confirmed.isEmpty() || tempKey.equals(confirmed, ignoreCase = true)) return
    if (pendingMessageRebinds.size >= MAX_PENDING_REBINDS) {
        val oldest = pendingMessageRebinds.entries.minByOrNull { it.value.recordedAtMillis }?.key
        oldest?.let(pendingMessageRebinds::remove)
    }
    pendingMessageRebinds[tempKey] =
        ReboundMessageTarget(confirmed, ciphertextSha256ByIndex, System.currentTimeMillis())
}

/**
 * Records a staged `shared_media/` copy under install-local HMAC tags for [messageIdHex] and [ciphertextSha256] so
 * message expiry or delete-for-everyone can revoke its FileProvider grant and delete it, including across restarts.
 * Throws [IOException] (and deletes [file]) if durable persistence fails so an untracked URI is never handed off.
 * Call from disk IO while holding the shared-plaintext write lock.
 */
@Suppress("LongParameterList", "ThrowsCount")
@Throws(IOException::class)
internal fun recordSharedMediaMessageFile(
    context: Context,
    file: File,
    messageIdHex: String? = null,
    ciphertextSha256: String? = null,
    attachmentIndex: Int = UNKNOWN_ATTACHMENT_INDEX,
    messageFenceGeneration: Long = AttachmentCachePublication.captureMessageFence(),
    ownership: SharedMediaOwnership? = null,
    bodyToken: AttachmentBodyFence.Token? = null,
) {
    if (file.parentFile?.name != MediaCacheDirs.SHARED) return
    if (!isSafeSharedFileName(file.name)) {
        runCatching { file.delete() }
        throw IOException("unsafe shared media filename")
    }
    val resolved = resolveReboundIdentity(messageIdHex, ciphertextSha256, attachmentIndex)
    if (resolved.first != messageIdHex &&
        !AttachmentCachePublication.isMessageFenceCurrent(messageFenceGeneration, resolved.first, resolved.second)
    ) {
        runCatching { file.delete() }
        throw IOException("shared message was removed during rebind")
    }
    val messageTag = resolved.first?.let { sharedPlaintextIdentifierTag(context, MESSAGE_TAG_DOMAIN, it) }.orEmpty()
    val ciphertextTag =
        resolved.second?.let { sharedPlaintextIdentifierTag(context, CIPHERTEXT_TAG_DOMAIN, it) }.orEmpty()
    if (messageTag.isEmpty() && ciphertextTag.isEmpty()) return
    val entry =
        buildTrackedSharedMediaEntry(
            context = context,
            fileName = file.name,
            messageIdHex = messageIdHex,
            resolved = resolved,
            messageTag = messageTag,
            ciphertextTag = ciphertextTag,
            attachmentIndex = attachmentIndex,
            ownership = ownership,
        )
    val publish: () -> Unit = {
        commitTrackedSharedMediaEntry(context, file, entry, messageFenceGeneration, bodyToken)
    }
    val published =
        if (ownership == null) {
            publish()
            true
        } else {
            AttachmentBodyFence.publishFor(bodyToken, ownership.accountRef, publish)
        }
    if (!published) {
        rejectStagedSharedMedia(context, file, entry, messageFenceGeneration)
        throw AttachmentBodyRetiredException("shared attachment body was removed")
    }
}

/** Records an undeletable interrupted staging file durably so journal replay evicts it before advancing. */
@Suppress("LongParameterList")
internal fun retainUnlinkedSharedMediaFile(
    context: Context,
    file: File,
    messageIdHex: String?,
    ciphertextSha256: String?,
    attachmentIndex: Int,
    messageFenceGeneration: Long,
    ownership: SharedMediaOwnership?,
) {
    if (file.parentFile?.name != MediaCacheDirs.SHARED || !file.exists() || !isSafeSharedFileName(file.name)) return
    val resolved = resolveReboundIdentity(messageIdHex, ciphertextSha256, attachmentIndex)
    val messageTag = resolved.first?.let { sharedPlaintextIdentifierTag(context, MESSAGE_TAG_DOMAIN, it) }.orEmpty()
    val ciphertextTag =
        resolved.second?.let { sharedPlaintextIdentifierTag(context, CIPHERTEXT_TAG_DOMAIN, it) }.orEmpty()
    if (messageTag.isEmpty() && ciphertextTag.isEmpty()) return
    val entry =
        buildTrackedSharedMediaEntry(
            context,
            file.name,
            messageIdHex,
            resolved,
            messageTag,
            ciphertextTag,
            attachmentIndex,
            ownership,
        )
    retainRejectedSharedMediaEntry(context, entry, messageFenceGeneration)
}

/** Unlinks a rejected staged copy, keeping its durable entry if unlink or grant persistence fails. */
private fun rejectStagedSharedMedia(
    context: Context,
    file: File,
    entry: TrackedSharedMediaEntry,
    messageFenceGeneration: Long,
) {
    val failure = runCatching { unlinkSharedMediaChecked(context, file) }.exceptionOrNull() ?: return
    val retained = retainRejectedSharedMediaEntry(context, entry, messageFenceGeneration)
    val detail =
        if (retained) {
            "shared attachment rejection cleanup failed"
        } else {
            "shared attachment rejection could not be recorded"
        }
    throw IOException(detail, failure)
}

/** Persists a rejected entry without overwriting an unreadable index, failing closed on read or write failure. */
private fun retainRejectedSharedMediaEntry(
    context: Context,
    entry: TrackedSharedMediaEntry,
    messageFenceGeneration: Long,
): Boolean =
    synchronized(sharedMediaIndexLock) {
        val existing = runCatching { readTrackedEntries(context) }.getOrNull() ?: return@synchronized false
        val updated = existing.filterNot { it.fileName == entry.fileName } + entry
        if (!writeTrackedEntries(context, updated)) return@synchronized false
        stagedMessageFenceGenerations[entry.fileName] = messageFenceGeneration
        true
    }

/** Builds a durable shared-media index record including installation-local account, group, and source tags. */
@Suppress("LongParameterList")
private fun buildTrackedSharedMediaEntry(
    context: Context,
    fileName: String,
    messageIdHex: String?,
    resolved: Pair<String?, String?>,
    messageTag: String,
    ciphertextTag: String,
    attachmentIndex: Int,
    ownership: SharedMediaOwnership?,
): TrackedSharedMediaEntry {
    val sourceId =
        ownership?.let {
            if (it.sourceMessageIdHex == messageIdHex) resolved.first else it.sourceMessageIdHex
        }
    return TrackedSharedMediaEntry(
        fileName = fileName,
        messageTag = messageTag,
        ciphertextTag = ciphertextTag,
        attachmentIndex = attachmentIndex,
        accountTag = ownership?.let { sharedAccountTag(context, it.accountRef) }.orEmpty(),
        groupTag = ownership?.let { sharedGroupTag(context, it.groupIdHex) }.orEmpty(),
        sourceMessageTag = sourceId?.let { sharedPlaintextIdentifierTag(context, MESSAGE_TAG_DOMAIN, it) }.orEmpty(),
    )
}

/** Persists [entry] under [sharedMediaIndexLock], evicting overflow files with checked unlinks first. */
private fun commitTrackedSharedMediaEntry(
    context: Context,
    file: File,
    entry: TrackedSharedMediaEntry,
    messageFenceGeneration: Long,
    bodyToken: AttachmentBodyFence.Token?,
) {
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        val live =
            existing.filter { item ->
                item.fileName != file.name && !canPruneMissingSharedEntry(context, File(sharedDir, item.fileName))
            }
        val retained = evictOverflowEntries(context, sharedDir, live, MAX_TRACKED_SHARED_MEDIA - 1)
        if (retained.size >= MAX_TRACKED_SHARED_MEDIA) {
            rejectStagedSharedMedia(context, file, entry, messageFenceGeneration)
            throw IOException("could not evict staged attachment at index capacity")
        }
        val updated = retained + entry
        if (!writeTrackedEntries(context, updated)) {
            stagedMessageFenceGenerations.remove(file.name)
            stagedBodyTokens.remove(file.name)
            runCatching { file.delete() }
            throw IOException("could not persist shared media message index")
        }
        stagedMessageFenceGenerations[file.name] = messageFenceGeneration
        bodyToken?.let { stagedBodyTokens[file.name] = it }
    }
}

/**
 * Rebinds persisted `shared_media/` entries staged under [tempMessageIdHex] to [confirmedMessageIdHex] and its
 * uploaded [ciphertextSha256ByIndex] hashes after send confirmation, purging immediately if the confirmed message
 * was already fenced for removal.
 */
internal suspend fun rebindSharedMediaMessageId(
    context: Context,
    tempMessageIdHex: String,
    confirmedMessageIdHex: String,
    ciphertextSha256ByIndex: List<String> = emptyList(),
) {
    val tempTrimmed = tempMessageIdHex.trim()
    val confirmedTrimmed = confirmedMessageIdHex.trim()
    val sameOrBlank =
        tempTrimmed.isEmpty() ||
            confirmedTrimmed.isEmpty() ||
            tempTrimmed.equals(confirmedTrimmed, ignoreCase = true)
    if (sameOrBlank) return
    recordPendingSharedMediaRebind(tempTrimmed, confirmedTrimmed, ciphertextSha256ByIndex)
    withContext(Dispatchers.IO) {
        sharedPlaintextMutex.withLock {
            rebindTrackedEntriesLocked(context, tempTrimmed, confirmedTrimmed, ciphertextSha256ByIndex)
        }
    }
}

private fun rebindTrackedEntriesLocked(
    context: Context,
    tempMessageIdHex: String,
    confirmedMessageIdHex: String,
    ciphertextSha256ByIndex: List<String>,
) {
    val tempTag =
        sharedPlaintextIdentifierTag(context, MESSAGE_TAG_DOMAIN, tempMessageIdHex, createKeyIfMissing = false)
            ?: return
    val confirmedTag = sharedPlaintextIdentifierTag(context, MESSAGE_TAG_DOMAIN, confirmedMessageIdHex) ?: return
    val hashTags =
        ciphertextSha256ByIndex.map {
            sharedPlaintextIdentifierTag(context, CIPHERTEXT_TAG_DOMAIN, it).orEmpty()
        }
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        var changed = false
        val reboundFiles = mutableListOf<File>()
        val updated =
            existing.mapNotNull { entry ->
                val file = File(sharedDir, entry.fileName)
                if (canPruneMissingSharedEntry(context, file)) {
                    changed = true
                    null
                } else if (entry.messageTag == tempTag) {
                    changed = true
                    val boundHashTag = reboundCiphertextTag(entry, hashTags)
                    val boundHash =
                        ciphertextSha256ByIndex.getOrNull(entry.attachmentIndex)
                            ?: ciphertextSha256ByIndex.singleOrNull()
                    if (isReboundEntryRemoved(entry.fileName, confirmedMessageIdHex, boundHash)) {
                        if (retireSharedMediaFile(context, file)) {
                            null
                        } else {
                            val reboundSource =
                                confirmedTag.takeIf { entry.sourceMessageTag == tempTag } ?: entry.sourceMessageTag
                            entry.copy(
                                messageTag = confirmedTag,
                                ciphertextTag = boundHashTag,
                                sourceMessageTag = reboundSource,
                            )
                        }
                    } else {
                        reboundFiles += file
                        val reboundSource =
                            confirmedTag.takeIf { entry.sourceMessageTag == tempTag } ?: entry.sourceMessageTag
                        entry.copy(
                            messageTag = confirmedTag,
                            ciphertextTag = boundHashTag,
                            sourceMessageTag = reboundSource,
                        )
                    }
                } else {
                    entry
                }
            }
        if (changed && !writeTrackedEntries(context, updated)) {
            reboundFiles.forEach { file -> retireSharedMediaFile(context, file) }
        }
    }
}

private fun isReboundEntryRemoved(
    fileName: String,
    confirmedMessageIdHex: String,
    boundHash: String?,
): Boolean {
    if (stagedBodyTokens[fileName]?.let { !AttachmentBodyFence.isCurrent(it) } == true) return true
    val capturedGeneration = stagedMessageFenceGenerations[fileName]
    return if (capturedGeneration != null) {
        !AttachmentCachePublication.isMessageFenceCurrent(capturedGeneration, confirmedMessageIdHex, boundHash)
    } else {
        AttachmentCachePublication.hasExactMessageRemoval(confirmedMessageIdHex, boundHash)
    }
}

private fun retireSharedMediaFile(
    context: Context,
    file: File,
): Boolean {
    val retired = runCatching { unlinkSharedMediaChecked(context, file) }.isSuccess
    if (retired) {
        stagedMessageFenceGenerations.remove(file.name)
        stagedBodyTokens.remove(file.name)
    }
    return retired
}

/** Confirms a missing file has no pending grant-cleanup persistence before pruning its index record. */
private fun canPruneMissingSharedEntry(
    context: Context,
    file: File,
): Boolean {
    if (file.exists()) return false
    var persistenceFailed = false
    revokeSharedPlaintextGrant(context, file, MediaCacheDirs.SHARED) { area, _ ->
        if (area == WIPE_PREFERENCES) persistenceFailed = true
    }
    if (persistenceFailed) return false
    stagedMessageFenceGenerations.remove(file.name)
    stagedBodyTokens.remove(file.name)
    return true
}

private fun reboundCiphertextTag(
    entry: TrackedSharedMediaEntry,
    hashTags: List<String>,
): String =
    when {
        entry.ciphertextTag.isNotEmpty() -> entry.ciphertextTag
        entry.attachmentIndex in hashTags.indices -> hashTags[entry.attachmentIndex]
        hashTags.size == 1 -> hashTags[0]
        else -> ""
    }

private fun resolveReboundIdentity(
    messageIdHex: String?,
    ciphertextSha256: String?,
    attachmentIndex: Int,
): Pair<String?, String?> {
    val rebound = messageIdHex?.trim()?.lowercase(Locale.ROOT)?.let(pendingMessageRebinds::get)
    return if (rebound == null) {
        messageIdHex to ciphertextSha256
    } else {
        val resolvedHash =
            ciphertextSha256
                ?: rebound.ciphertextSha256ByIndex.getOrNull(attachmentIndex)
                ?: rebound.ciphertextSha256ByIndex.singleOrNull()
        rebound.confirmedMessageIdHex to resolvedHash
    }
}

/**
 * Keeps every live file indexed: when the tracked set reaches capacity, evicts oldest copies by revoking their
 * FileProvider grants and deleting their files, retaining any entry whose backing file could not yet be deleted.
 */
private fun evictOverflowEntries(
    context: Context,
    sharedDir: File,
    live: List<TrackedSharedMediaEntry>,
    maxRetained: Int,
): List<TrackedSharedMediaEntry> {
    if (live.size <= maxRetained) return live
    val ordered =
        live.sortedWith(
            compareBy<TrackedSharedMediaEntry> { File(sharedDir, it.fileName).lastModified() }
                .thenBy { it.fileName },
        )
    val overflowCount = ordered.size - maxRetained
    val evicted = ordered.take(overflowCount)
    val kept = ordered.drop(overflowCount).toMutableList()
    evicted.forEach { entry ->
        val file = File(sharedDir, entry.fileName)
        if (!retireSharedMediaFile(context, file)) kept.add(0, entry)
    }
    return kept
}

/** Drops index entries for staged `shared_media/` files that were cancelled or deleted before handoff. */
internal fun forgetSharedMediaMessageFiles(
    context: Context,
    files: Collection<File>,
) {
    if (files.isEmpty()) return
    synchronized(sharedMediaIndexLock) {
        val prunable = files.filter { canPruneMissingSharedEntry(context, it) }.mapTo(HashSet()) { it.name }
        if (prunable.isEmpty()) return
        val existing = readTrackedEntries(context)
        val remaining = existing.filterNot { it.fileName in prunable }
        if (remaining.size != existing.size) writeTrackedEntries(context, remaining)
    }
}

/** Removes index entries whose backing file in `shared_media/` has already been evicted or wiped. */
internal fun pruneMissingSharedMediaIndexEntries(context: Context) {
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        val live = existing.filterNot { entry -> canPruneMissingSharedEntry(context, File(sharedDir, entry.fileName)) }
        if (live.size != existing.size) writeTrackedEntries(context, live)
    }
}

/**
 * One-time upgrade migration: revokes FileProvider grants and deletes pre-upgrade unindexed attachment copies in
 * `shared_media/` while preserving collection drafts, profile QR cards, already-indexed copies, and unrelated files.
 * Retries on subsequent startups if any legacy attachment copy could not be removed yet.
 */
internal fun retireUnindexedLegacySharedAttachments(context: Context) {
    val preferences = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
    if (preferences.getBoolean(SHARED_MEDIA_INDEX_MIGRATED, false)) return
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    synchronized(sharedMediaIndexLock) {
        if (preferences.getBoolean(SHARED_MEDIA_INDEX_MIGRATED, false)) return
        val indexedNames = readTrackedEntries(context).mapTo(HashSet()) { it.fileName }
        val entries = if (sharedDir.isDirectory) sharedDir.listFiles() else emptyArray()
        val allRemoved =
            entries != null &&
                entries.all { entry ->
                    entry.name in indexedNames ||
                        !entry.isFile ||
                        !isLegacyAttachmentSharedMediaFile(entry.name) ||
                        retireLegacySharedEntry(context, entry)
                }
        if (allRemoved) {
            preferences.edit().putBoolean(SHARED_MEDIA_INDEX_MIGRATED, true).commit()
        }
    }
}

private fun retireLegacySharedEntry(
    context: Context,
    entry: File,
): Boolean {
    var revocationFailed = false
    revokeSharedPlaintextGrant(context, entry, MediaCacheDirs.SHARED) { _, _ ->
        revocationFailed = true
    }
    runCatching { unlinkSharedMediaChecked(context, entry) }
    return !revocationFailed && !entry.exists()
}

/** True for attachment copies staged in `shared_media/` (`document_*`, `message_*`, `share_*`), never drafts/cards. */
internal fun isLegacyAttachmentSharedMediaFile(name: String): Boolean {
    if (isCollectionDraftSource(name) || name.startsWith("profile_card_")) return false
    val stem = ACCOUNT_SCOPE_PREFIX_REGEX.replaceFirst(name, "")
    return LEGACY_ATTACHMENT_STEM_PREFIXES.any { stem.startsWith(it) }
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

/**
 * The temporary ids of the just-sent messages among [messageIdsHex] or [ciphertextSha256]. The index is rewritten
 * after the send is confirmed, so until then it lists a copy shared while sending under its temporary id only.
 */
private fun pendingIdsOf(
    messageIdsHex: Set<String>,
    ciphertextSha256: Set<String>,
): Set<String> {
    val ids = messageIdsHex.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
    val hashes = ciphertextSha256.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
    return pendingMessageRebinds
        .filterValues { target ->
            target.confirmedMessageIdHex.lowercase(Locale.ROOT) in ids ||
                target.ciphertextSha256ByIndex.any { it.trim().lowercase(Locale.ROOT) in hashes }
        }.keys
}

private fun purgeTrackedSharedMediaLocked(
    context: Context,
    messageIdsHex: Set<String>,
    ciphertextSha256: Set<String>,
    onFailure: (String, Throwable) -> Unit,
): Set<String> {
    val messageIds = messageIdsHex + pendingIdsOf(messageIdsHex, ciphertextSha256)
    val wantedMessageTags = computeTags(context, MESSAGE_TAG_DOMAIN, messageIds)
    val wantedCiphertextTags = computeTags(context, CIPHERTEXT_TAG_DOMAIN, ciphertextSha256)
    val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
    val purged = HashSet<String>()
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        if (wantedMessageTags.isEmpty() && wantedCiphertextTags.isEmpty()) {
            if (existing.isEmpty()) return emptySet()
            // Tags need the installation key, so a damaged key hides which copies are these messages'.
            throw IOException("staged attachment copies cannot be matched to their messages")
        }
        if (existing.isNotEmpty()) {
            val remaining = mutableListOf<TrackedSharedMediaEntry>()
            for (entry in existing) {
                val file = File(sharedDir, entry.fileName)
                if (entry.matchesTags(wantedMessageTags, wantedCiphertextTags)) {
                    revokeSharedPlaintextGrant(context, file, MediaCacheDirs.SHARED, onFailure)
                    runCatching { unlinkSharedMediaChecked(context, file) }
                        .onSuccess {
                            stagedMessageFenceGenerations.remove(entry.fileName)
                            stagedBodyTokens.remove(entry.fileName)
                            purged += entry.fileName
                        }.onFailure {
                            remaining += entry
                            onFailure(MediaCacheDirs.SHARED, it)
                        }
                } else if (!canPruneMissingSharedEntry(context, file)) {
                    remaining += entry
                }
            }
            if (remaining.size != existing.size && !writeTrackedEntries(context, remaining)) {
                onFailure(WIPE_PREFERENCES, IOException("could not persist staged attachment cleanup"))
            }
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
