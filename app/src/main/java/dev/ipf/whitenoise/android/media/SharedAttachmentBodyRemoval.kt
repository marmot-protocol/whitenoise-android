package dev.ipf.whitenoise.android.media

import android.content.Context
import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Computes the durable account ownership tag without putting account identifiers in shared filenames. */
internal fun sharedAccountTag(
    context: Context,
    accountRef: String,
): String = requireNotNull(sharedPlaintextIdentifierTag(context, "account", accountRef))

/** Computes the durable group ownership tag used to isolate equal message identifiers in different groups. */
internal fun sharedGroupTag(
    context: Context,
    groupIdHex: String,
): String = requireNotNull(sharedPlaintextIdentifierTag(context, "group", groupIdHex))

/**
 * Unlinks a staged body immediately, including files held by an in-process reader. A reader's open descriptor may
 * finish, but no new reader can open the path. Grant revocation has its own durable retry; only its persistence
 * failure or an unlink failure prevents the journal from acknowledging this body.
 */
internal fun unlinkSharedMediaChecked(
    context: Context,
    file: File,
) {
    var persistenceFailure: Throwable? = null
    revokeSharedPlaintextGrant(context, file, MediaCacheDirs.SHARED) { area, failure ->
        if (area == WIPE_PREFERENCES) persistenceFailure = failure
    }
    if (!AttachmentPlaintextCache.unlinkRetired(file)) throw IOException("could not unlink staged attachment")
    persistenceFailure?.let { throw IOException("could not persist staged grant cleanup", it) }
}

/** Evicts every staged epoch of the requested source slots, acknowledging only checked unlink and index commits. */
internal suspend fun removeSharedAttachmentBodies(
    context: Context,
    accountRef: String,
    removals: List<AttachmentBodyRemovalFfi>,
    extraAliases: (AttachmentBodyRemovalFfi) -> Set<String> = { emptySet() },
) = withContext(Dispatchers.IO) {
    sharedPlaintextMutex.withLock {
        val accountTag = sharedAccountTag(context, accountRef)
        val targets =
            removals.map { removal ->
                if (removal.attachmentIndex > Int.MAX_VALUE.toUInt()) {
                    throw IOException("unrepresentable attachment slot")
                }
                val messageIds = setOf(removal.messageIdHex, removal.sourceMessageIdHex) + extraAliases(removal)
                SharedRemovalTarget(
                    sharedGroupTag(context, removal.groupIdHex),
                    messageIds.mapTo(HashSet()) {
                        requireNotNull(sharedPlaintextIdentifierTag(context, MESSAGE_TAG_DOMAIN, it))
                    },
                    removal.attachmentIndex.toInt(),
                )
            }
        val prefixes = sharedOwnerPrefixes(context, accountRef)
        removeSharedEntriesChecked(context) { entry ->
            val owned =
                entry.accountTag == accountTag ||
                    (entry.accountTag.isEmpty() && prefixes.any(entry.fileName::startsWith))
            owned && targets.any { it.matches(entry) }
        }
    }
}

/** Reconciles account-owned attachment copies, including files left unindexed by an interrupted staging write. */
internal suspend fun resetSharedAttachmentBodies(
    context: Context,
    accountRef: String,
) = withContext(Dispatchers.IO) {
    sharedPlaintextMutex.withLock {
        val accountTag = sharedAccountTag(context, accountRef)
        val prefixes = sharedOwnerPrefixes(context, accountRef)
        var failure =
            runCatching {
                removeSharedEntriesChecked(context) { entry ->
                    entry.accountTag == accountTag || prefixes.any(entry.fileName::startsWith)
                }
            }.exceptionOrNull()
        val directory = File(context.cacheDir, MediaCacheDirs.SHARED)
        val files =
            if (directory.exists()) {
                directory.listFiles() ?: run {
                    val listError = IOException("could not list staged bodies")
                    failure?.addSuppressed(listError) ?: run { failure = listError }
                    emptyArray()
                }
            } else {
                emptyArray()
            }
        files
            .filter { file ->
                prefixes.any(file.name::startsWith) && isLegacyAttachmentSharedMediaFile(file.name)
            }.forEach { file ->
                runCatching { unlinkSharedMediaChecked(context, file) }.onFailure { error ->
                    failure?.addSuppressed(error) ?: run { failure = error }
                }
            }
        failure?.let { throw (it as? IOException) ?: IOException("could not reset shared attachments", it) }
    }
}

/** A removal matches either display/source alias at the original slot, never a compacted share-list position. */
private data class SharedRemovalTarget(
    val groupTag: String,
    val messageTags: Set<String>,
    val index: Int,
) {
    /** Legacy entries lack a group/slot and are conservatively retired only within their owning account. */
    fun matches(entry: TrackedSharedMediaEntry): Boolean =
        (entry.groupTag.isEmpty() || entry.groupTag == groupTag) &&
            (entry.attachmentIndex < 0 || entry.attachmentIndex == index) &&
            (entry.messageTag in messageTags || entry.sourceMessageTag in messageTags)
}

/** Includes both existing account filename generations, preserving other owners and unrelated exported files. */
private fun sharedOwnerPrefixes(
    context: Context,
    accountRef: String,
): Set<String> = setOf(sharedPlaintextPrefix(context, accountRef), legacySharedPlaintextPrefix(accountRef))

/** Keeps failed unlink records durable and retries persistence even when an earlier attempt already removed bytes. */
private fun removeSharedEntriesChecked(
    context: Context,
    matches: (TrackedSharedMediaEntry) -> Boolean,
) {
    synchronized(sharedMediaIndexLock) {
        val existing = readTrackedEntries(context)
        val remaining = mutableListOf<TrackedSharedMediaEntry>()
        var failure: Throwable? = null
        existing.forEach { entry ->
            if (!matches(entry)) {
                remaining += entry
            } else {
                val target = File(File(context.cacheDir, MediaCacheDirs.SHARED), entry.fileName)
                runCatching { unlinkSharedMediaChecked(context, target) }
                    .onSuccess {
                        stagedMessageFenceGenerations.remove(entry.fileName)
                        stagedBodyTokens.remove(entry.fileName)
                    }.onFailure {
                        remaining += entry
                        failure = it
                    }
            }
        }
        if (remaining != existing && !writeTrackedEntries(context, remaining)) {
            throw IOException("could not persist shared attachment eviction")
        }
        failure?.let { throw IOException("could not evict shared attachment", it) }
    }
}
