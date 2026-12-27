@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.media.PlaybackPlaintextName
import dev.ipf.whitenoise.android.media.SharedAttachmentLinks
import dev.ipf.whitenoise.android.media.fenceEphemeralPlaybackBackgroundPublications
import dev.ipf.whitenoise.android.media.purgeMessagePlaybackPlaintext
import dev.ipf.whitenoise.android.media.purgeMessageSharedPlaintext
import dev.ipf.whitenoise.android.media.rebindSharedMediaMessageId
import dev.ipf.whitenoise.android.media.recordPendingSharedMediaRebind
import dev.ipf.whitenoise.android.media.sweepEphemeralPlaybackPlaintext
import dev.ipf.whitenoise.android.ui.conversation.media.SHARED_MEDIA_MAX_AGE_MS
import dev.ipf.whitenoise.android.ui.conversation.media.sweepAgedSharedMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Whether the voice clip playing from [source] is one of [messageIdsHex] in this account and group. */
internal fun shouldStopVoicePlaybackOnRemoval(
    source: VoicePlaybackSource?,
    accountRef: String,
    groupIdHex: String,
    messageIdsHex: Set<String>,
): Boolean {
    if (source == null || source.accountRef != accountRef || !source.groupIdHex.equals(groupIdHex, ignoreCase = true)) {
        return false
    }
    return messageIdsHex.any { it.equals(source.messageIdHex, ignoreCase = true) }
}

/**
 * Deletes the decrypted playback copies of removed messages, so a disappearing or deleted message leaves no
 * recoverable plaintext behind (#674), and stops the voice clip playing from one of them. Copies are matched
 * exactly: by [messageIdsHex], or by [ciphertextSha256] when only the expired attachment is known (retention
 * sweeps). A clip stops only when its own message is among [messageIdsHex] or owned one of the deleted copies, so
 * other messages keep playing. Copies still held by a player or reader go when released. Returns the copies found,
 * and gives them to [onPurged] first, because a failed step is thrown once the others have run. The messages'
 * handoff links have ended on return; their native releases settle on their own.
 */
internal suspend fun WhiteNoiseAppState.purgeRemovedMessagePlayback(
    accountRef: String,
    groupIdHex: String,
    messageIdsHex: Set<String>,
    ciphertextSha256: Set<String> = emptySet(),
    onPurged: (Set<PlaybackPlaintextName>) -> Unit = {},
): Set<PlaybackPlaintextName> {
    if (messageIdsHex.isEmpty() && ciphertextSha256.isEmpty()) return emptySet()
    return withContext(NonCancellable) {
        val playback =
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    purgeMessagePlaybackPlaintext(appContext.cacheDir, messageIdsHex, ciphertextSha256)
                }
            }
        val purged = playback.getOrDefault(emptySet()).also(onPurged)
        val removed = messageIdsHex + purged.map { it.messageIdHex }
        val removedHashes = ciphertextSha256 + purged.mapNotNull { it.ciphertextSha256 }
        val shared =
            runCatchingCancellable { purgeMessageSharedPlaintext(appContext, removed, removedHashes) }
                // Without the ownership index nothing says which copies are these messages', so none may come back.
                .onFailure { SharedAttachmentLinks.closeUntilRestart() }
        attachmentHandoffs.retireMessages(accountRef, removed, removedHashes, awaitSettlement = false)
        withContext(Dispatchers.Main.immediate) {
            val source = VoicePlaybackController.state.value.source
            if (shouldStopVoicePlaybackOnRemoval(source, accountRef, groupIdHex, removed)) {
                VoicePlaybackController.stop()
            }
        }
        playback.getOrThrow()
        shared.getOrThrow()
        purged
    }
}

/** The loaded messages among [records] that carry an attachment with one of [expiredCiphertextSha256]. */
internal fun expiredPlaybackMessageIds(
    records: Collection<TimelineMessageRecordFfi>,
    expiredCiphertextSha256: Set<String>,
): Set<String> =
    records
        .filter { record ->
            MessageAttachments.acceptedReferences(record.media).any { it.ciphertextSha256 in expiredCiphertextSha256 }
        }.mapTo(HashSet()) { it.messageIdHex }

/**
 * Purges the playback copies of this conversation's expired attachments. Copies are matched by ciphertext hash, so
 * an expired attachment outside the loaded [records] is still found; the loaded rows only add their message ids,
 * which also reach copies written before names carried the hash.
 */
internal suspend fun ConversationController.purgeExpiredMessagePlayback(
    account: String,
    expiredCiphertextSha256: Set<String>,
    records: Collection<TimelineMessageRecordFfi> = timelineRecords.values.toList(),
) {
    if (expiredCiphertextSha256.isEmpty()) return
    appState.purgeRemovedMessagePlayback(
        account,
        group.groupIdHex,
        expiredPlaybackMessageIds(records, expiredCiphertextSha256),
        expiredCiphertextSha256,
    )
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
 * a playback copy), then its display thumbnails. An unfinished answer to it as an agent's question goes first.
 * [residentKeys] carries memory keys read before an earlier fence.
 */
internal suspend fun WhiteNoiseAppState.removeDeletedMessageMedia(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
    residentKeys: Set<String> = emptySet(),
) {
    retainedConversationStates.questionDrafts.forgetQuestion(account, groupIdHex, messageIdHex)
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
        // The purged copies may be all that names their originals, so keep them when a later step fails.
        var purged = emptySet<PlaybackPlaintextName>()
        runCatchingCancellable {
            purgeRemovedMessagePlayback(account, groupIdHex, setOf(messageIdHex), onPurged = { purged = it })
        }.onFailure { android.util.Log.w("RemovedMessageMedia", "copy_cleanup_failed") }
        val played = purged.map { mediaCacheKey(account, groupIdHex, it.messageIdHex, it.attachmentIndex) }
        withContext(Dispatchers.IO) {
            (resident + thumbnailed + played).forEach { key ->
                runCatching { removeMediaDiskCacheEntry(key) }
                    .onFailure { android.util.Log.w("RemovedMessageMedia", "original_cleanup_failed") }
            }
        }
        removeMessageDisplayThumbnails(account, groupIdHex, messageIdHex)
    }
}

/**
 * Runs the [cleanup] a deleted message owes and refuses attachments shared back until it ends. Call it on a scope
 * that lives as long as the app: an account wipe stops the event listener, and another account's removal still has
 * to finish.
 */
internal fun CoroutineScope.launchDeletedMessageCleanup(cleanup: suspend () -> Unit) {
    DeletedMessageCleanups.begin()
    launch { cleanup() }.invokeOnCompletion { DeletedMessageCleanups.end() }
}

/** Refuses attachments shared back while [cleanup] removes the copies of expired or discarded messages. */
internal suspend fun <T> withShareBacksRefused(cleanup: suspend () -> T): T {
    DeletedMessageCleanups.begin()
    return try {
        cleanup()
    } finally {
        DeletedMessageCleanups.end()
    }
}

/** Releases any user-paused voice player so its ephemeral plaintext does not linger in the background. */
internal fun stopPausedVoicePlayback() {
    VoicePlaybackController.stopIfPaused()
}

/** Flushes drafts, reaps aged `shared_media/` copies, and sweeps ephemeral playback files on app background. */
internal fun WhiteNoiseAppState.scheduleBackgroundDraftFlushAndSharedMediaSweep() {
    // Fence in-flight playback publications and stop paused players synchronously before the async IO sweep runs.
    val sweepGeneration = fenceEphemeralPlaybackBackgroundPublications(appContext.cacheDir)
    stopPausedVoicePlayback()
    mutationsScope.launch {
        draftWriter.flush()
        withContext(Dispatchers.IO) {
            sweepAgedSharedMedia(appContext, SHARED_MEDIA_MAX_AGE_MS)
            sweepEphemeralPlaybackPlaintext(
                cacheRoot = appContext.cacheDir,
                retireHeld = true,
                maxGeneration = sweepGeneration,
                fencePending = false,
            )
        }
    }
}

/**
 * Carries `shared_media/` copies staged while an optimistic send was still pending onto the confirmed canonical
 * message ID and uploaded attachment hashes so later expiry or delete-for-everyone finds and purges them.
 */
internal fun ConversationController.rebindPendingSharedMedia(
    tempMessageIdHex: String,
    confirmedMessageIdHex: String,
    references: List<MediaAttachmentReferenceFfi> = emptyList(),
) {
    if (tempMessageIdHex.isBlank() || confirmedMessageIdHex.isBlank()) return
    if (tempMessageIdHex.equals(confirmedMessageIdHex, ignoreCase = true) && references.isEmpty()) return
    val hashes = references.map { it.ciphertextSha256 }
    recordPendingSharedMediaRebind(tempMessageIdHex, confirmedMessageIdHex, hashes)
    appState.attachmentHandoffs.rebindMessageId(tempMessageIdHex, confirmedMessageIdHex, hashes)
    appState.mutationsScope.launch {
        rebindSharedMediaMessageId(appState.appContext, tempMessageIdHex, confirmedMessageIdHex, hashes)
    }
}

/**
 * Synchronously aliases and durably persists the rebind of `shared_media/` copies staged under [tempMessageIdHex]
 * onto [confirmedMessageIdHex] and [references] before returning, so a process restart between local acceptance and
 * timeline projection cannot leave a staged share orphaned under its temporary ID.
 */
internal suspend fun ConversationController.rebindPendingSharedMediaNow(
    tempMessageIdHex: String,
    confirmedMessageIdHex: String,
    references: List<MediaAttachmentReferenceFfi> = emptyList(),
) {
    if (tempMessageIdHex.isBlank() || confirmedMessageIdHex.isBlank()) return
    if (tempMessageIdHex.equals(confirmedMessageIdHex, ignoreCase = true) && references.isEmpty()) return
    val hashes = references.map { it.ciphertextSha256 }
    recordPendingSharedMediaRebind(tempMessageIdHex, confirmedMessageIdHex, hashes)
    appState.attachmentHandoffs.rebindMessageId(tempMessageIdHex, confirmedMessageIdHex, hashes)
    withContext(NonCancellable) {
        rebindSharedMediaMessageId(appState.appContext, tempMessageIdHex, confirmedMessageIdHex, hashes)
    }
}

/** Hands off own-sent media caches and pending shared-media copies onto [record]'s confirmed ID and hashes. */
internal fun ConversationController.handoffOwnMediaCacheOnReconcile(
    optimisticKey: String,
    record: TimelineMessageRecordFfi,
) = handoffOwnMediaCacheOnReconcile(
    optimisticKey,
    record.messageIdHex,
    MessageAttachments.acceptedReferences(record.media),
)

/** The shared prefix of every attachment key of [messageIdHex], ending at the index separator. */
private fun messageMediaKeyPrefix(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): String = mediaCacheKey(account, groupIdHex, messageIdHex, 0).dropLast(1)
