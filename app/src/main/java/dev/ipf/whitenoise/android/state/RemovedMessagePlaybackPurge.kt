package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.PlaybackPlaintextName
import dev.ipf.whitenoise.android.media.purgeMessagePlaybackPlaintext
import dev.ipf.whitenoise.android.media.purgePlaybackPlaintext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Whether the voice clip playing from [source] belongs to a removed message: one of [messageIdsHex] in this account
 * and group, or any of the group's clips when [includeUnnamed] says a removed message could not be named.
 */
internal fun shouldStopVoicePlaybackOnRemoval(
    source: VoicePlaybackSource?,
    accountRef: String,
    groupIdHex: String,
    messageIdsHex: Set<String>,
    includeUnnamed: Boolean,
): Boolean {
    if (source == null || source.accountRef != accountRef || !source.groupIdHex.equals(groupIdHex, ignoreCase = true)) {
        return false
    }
    return includeUnnamed || messageIdsHex.any { it.equals(source.messageIdHex, ignoreCase = true) }
}

/**
 * Stops a removed message's voice playback and deletes its decrypted playback copies, so a disappearing or
 * deleted message leaves no recoverable plaintext behind (#674). Playback copies carry only a message id, so when
 * [includeUnnamed] says some removed message could not be named, every playback copy goes: each is a disposable
 * copy of an encrypted original. Copies still held by a player or reader go when released. Returns the copies found.
 */
internal suspend fun WhiteNoiseAppState.purgeRemovedMessagePlayback(
    accountRef: String,
    groupIdHex: String,
    messageIdsHex: Set<String>,
    includeUnnamed: Boolean = false,
): Set<PlaybackPlaintextName> {
    if (messageIdsHex.isEmpty() && !includeUnnamed) return emptySet()
    return withContext(NonCancellable) {
        withContext(Dispatchers.Main.immediate) {
            val source = VoicePlaybackController.state.value.source
            if (shouldStopVoicePlaybackOnRemoval(source, accountRef, groupIdHex, messageIdsHex, includeUnnamed)) {
                VoicePlaybackController.stop()
            }
        }
        withContext(Dispatchers.IO) {
            val cacheRoot = appContext.cacheDir
            if (includeUnnamed) {
                purgePlaybackPlaintext(cacheRoot) { true }
            } else {
                purgeMessagePlaybackPlaintext(cacheRoot, messageIdsHex)
            }
        }
    }
}

/** The loaded messages carrying an expired attachment, and whether every expired attachment was found among them. */
internal data class ExpiredPlaybackMessages(
    val messageIdsHex: Set<String>,
    val allResolved: Boolean,
)

/** Maps [expiredCiphertextSha256] to the loaded [records] that carry them. */
internal fun expiredPlaybackMessages(
    records: Collection<TimelineMessageRecordFfi>,
    expiredCiphertextSha256: Set<String>,
): ExpiredPlaybackMessages {
    val resolved = HashSet<String>()
    val messageIds = HashSet<String>()
    records.forEach { record ->
        MessageAttachments.acceptedReferences(record.media).forEach { reference ->
            if (reference.ciphertextSha256 in expiredCiphertextSha256) {
                resolved += reference.ciphertextSha256
                messageIds += record.messageIdHex
            }
        }
    }
    return ExpiredPlaybackMessages(messageIds, allResolved = resolved.containsAll(expiredCiphertextSha256))
}

/** Purges the playback copies of this conversation's expired attachments, every copy when one is not loaded. */
internal suspend fun ConversationController.purgeExpiredMessagePlayback(
    account: String,
    expiredCiphertextSha256: Set<String>,
) {
    if (expiredCiphertextSha256.isEmpty()) return
    val expired = expiredPlaybackMessages(timelineRecords.values.toList(), expiredCiphertextSha256)
    appState.purgeRemovedMessagePlayback(account, group.groupIdHex, expired.messageIdsHex, !expired.allResolved)
}

/** The in-memory original keys of [messageIdHex]; read them before a fence drops them. */
internal suspend fun WhiteNoiseAppState.residentMessageMediaKeys(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): Set<String> {
    val prefix = messageMediaKeyPrefix(account, groupIdHex, messageIdHex)
    return withContext(Dispatchers.Main.immediate) {
        mediaMemoryCacheKeysSnapshot().filterTo(HashSet()) { it.startsWith(prefix, ignoreCase = true) }
    }
}

/**
 * Removes a message deleted for everyone from every local media tier: its voice playback and playback copies, the
 * encrypted originals this device can still name (resident in memory, behind a stored display thumbnail, or behind
 * a playback copy), then its display thumbnails. [residentKeys] carries memory keys read before an earlier fence.
 */
internal suspend fun WhiteNoiseAppState.removeDeletedMessageMedia(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
    residentKeys: Set<String> = emptySet(),
) {
    withContext(NonCancellable) {
        val prefix = messageMediaKeyPrefix(account, groupIdHex, messageIdHex)
        val resident = residentKeys + residentMessageMediaKeys(account, groupIdHex, messageIdHex)
        val thumbnailed =
            withContext(Dispatchers.IO) {
                runCatching { displayThumbnails.storedSources() }
                    .getOrDefault(emptySet())
                    .map { it.attachmentKey }
                    .filter { it.startsWith(prefix, ignoreCase = true) }
            }
        val played =
            purgeRemovedMessagePlayback(account, groupIdHex, setOf(messageIdHex)).map {
                mediaCacheKey(account, groupIdHex, it.messageIdHex, it.attachmentIndex)
            }
        withContext(Dispatchers.IO) {
            (resident + thumbnailed + played).forEach { key ->
                runCatching { removeMediaDiskCacheEntry(key) }
                    .onFailure { android.util.Log.w("RemovedMessageMedia", "original_cleanup_failed") }
            }
        }
        removeMessageDisplayThumbnails(account, groupIdHex, messageIdHex)
    }
}

/** The shared prefix of every attachment key of [messageIdHex], ending at the index separator. */
private fun messageMediaKeyPrefix(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): String = mediaCacheKey(account, groupIdHex, messageIdHex, 0).dropLast(1)
