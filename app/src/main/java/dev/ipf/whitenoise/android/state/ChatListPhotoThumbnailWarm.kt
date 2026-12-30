package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.StoredDisplayThumbnail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tracks the active chat-list L2 photo-thumbnail warm job and deduplicates repeated recomputes. */
internal class ChatListPhotoThumbnailWarmState {
    /** The active warm job, or null before the first launch. */
    var job: Job? = null

    /** Attachment keys of the active warm, cleared by identity when that job ends. */
    var lastSignature: List<String> = emptyList()

    /** The stored contact pictures warmed for the next notifications, cleared together with the thumbnails. */
    val storedPictures = ChatListStoredPictureWarm()

    /**
     * Cancels any active warm and launches [warm] on [scope] for [signature], unless that signature is already
     * active or empty. The signature only suppresses duplicates of the active job: once the job ends it is
     * forgotten, so L1 trims can re-warm from L2. Returns true when a warm was launched.
     */
    fun launchIfChanged(
        scope: CoroutineScope,
        signature: List<String>,
        warm: suspend () -> Unit,
    ): Boolean {
        if (signature.isEmpty() || signature == lastSignature) return false
        lastSignature = signature
        job?.cancel()
        job =
            scope.launch {
                try {
                    runCatchingCancellable { warm() }
                } finally {
                    // Identity, not equality: a newer schedule installs its own list and owns the dedupe from then on.
                    if (lastSignature === signature) lastSignature = emptyList()
                }
            }
        return true
    }

    /** Cancels the active warm jobs and forgets their dedupe state. */
    fun clear() {
        job?.cancel()
        job = null
        lastSignature = emptyList()
        storedPictures.clear()
    }
}

/** Warms visible chat-list notification avatars (checking device/App Lock once per pass) and photo thumbnails. */
internal fun ChatsController.warmVisibleChatListMedia(
    visible: List<ChatListItem>,
    avatarWarmLimit: Int,
) {
    val warmCount = minOf(visible.size, avatarWarmLimit)
    if (warmCount > 0 && appState.notificationRemoteAvatarFetchAllowed()) {
        for (index in 0 until warmCount) {
            preWarmNotificationAvatars(visible[index], lockChecked = true)
        }
        warmStoredNotificationPictures(visible.take(warmCount))
    }
    schedulePhotoPreviewThumbnailWarm(visible)
}

/**
 * Schedules a bounded off-main warm of persisted L2 display thumbnails for the top visible photo-preview chats
 * while the chat list host is started, so tapping a photo chat after a cold start paints real image pixels on frame 0.
 */
internal fun ChatsController.schedulePhotoPreviewThumbnailWarm(visible: List<ChatListItem>) {
    val account = accountRef.takeIf { presentationLifetime.isHostStarted } ?: return
    val targets = appState.selectChatListPhotoWarmTargets(account, visible)
    photoThumbnailWarm.launchIfChanged(recomputeScope, targets.map { it.attachmentKey }) {
        appState.warmChatListPhotoPreviewThumbnails(account, visible)
    }
}

/**
 * Reads already-persisted L2 display thumbnails for the top visible photo-preview chats into L1 memory after
 * verifying MDK retention in one batched native snapshot per group. Never opens originals or starts downloads.
 */
internal suspend fun WhiteNoiseAppState.warmChatListPhotoPreviewThumbnails(
    accountRef: String,
    visibleItems: List<ChatListItem>,
    nowSeconds: ULong = currentUnixSeconds(),
) {
    val sessionEpoch = mediaUploadSessionEpoch()
    val targets = selectChatListPhotoWarmTargets(accountRef, visibleItems, nowSeconds)
    if (targets.isEmpty()) return
    val candidates = readStoredWarmThumbnails(targets) { it.attachmentKey }
    if (candidates.isEmpty()) return
    val byGroup = candidates.groupBy { it.first.groupIdHex }.entries.toList()
    var processedGroups = 0
    try {
        for ((groupIdHex, groupEntries) in byGroup) {
            processedGroups++
            if (activeAccountRef != accountRef || mediaUploadSessionEpoch() != sessionEpoch) {
                groupEntries.forEach {
                    it.second.thumbnail.bitmap
                        .recycle()
                }
                continue
            }
            warmPhotoPreviewGroupBatch(accountRef, groupIdHex, sessionEpoch, groupEntries)
        }
    } finally {
        for (index in processedGroups until byGroup.size) {
            byGroup[index].value.forEach {
                it.second.thumbnail.bitmap
                    .recycle()
            }
        }
    }
}

/**
 * Reads the persisted display thumbnail of each of [targets] off the main thread. The caller owns every returned
 * bitmap. A cancellation or failure that lands after some reads decoded, including during the hop back from IO,
 * recycles those bitmaps instead of leaving them to GC.
 */
internal suspend fun <T> WhiteNoiseAppState.readStoredWarmThumbnails(
    targets: List<T>,
    read: (String) -> StoredDisplayThumbnail? = displayThumbnails::readStoredByAttachmentKey,
    attachmentKeyOf: (T) -> String,
): List<Pair<T, StoredDisplayThumbnail>> {
    val decoded = ArrayList<Pair<T, StoredDisplayThumbnail>>(targets.size)
    var handedOff = false
    try {
        withContext(Dispatchers.IO) {
            targets.forEach { target ->
                runCatchingCancellable { read(attachmentKeyOf(target)) }
                    .getOrNull()
                    ?.let { decoded += target to it }
            }
        }
        handedOff = true
    } finally {
        if (!handedOff) {
            decoded.forEach {
                it.second.thumbnail.bitmap
                    .recycle()
            }
        }
    }
    return decoded
}

/**
 * Verifies MDK retention for [entries] in one batched snapshot call and publishes retained thumbnails to L1 memory.
 * Ownership of every bitmap in [entries] transfers to this function: published bitmaps enter L1 and rejected or
 * cancelled ones are recycled.
 */
internal suspend fun WhiteNoiseAppState.warmPhotoPreviewGroupBatch(
    accountRef: String,
    groupIdHex: String,
    sessionEpoch: Long,
    entries: List<Pair<ChatListPhotoWarmTarget, StoredDisplayThumbnail>>,
): Map<String, MediaThumbnail> {
    var settled = false
    try {
        val resolved = resolveWarmNativeTargets(accountRef, groupIdHex, entries)
        val retainedFlags = retainedWarmFlags(accountRef, groupIdHex, resolved)
        if (retainedFlags == null) {
            // Nothing was resolved or the snapshot was unusable; every bitmap is already recycled.
            settled = true
            return emptyMap()
        }
        return publishRetainedWarmThumbnails(accountRef, sessionEpoch, resolved, retainedFlags) { settled = true }
    } finally {
        if (!settled) {
            entries.forEach { (_, stored) ->
                if (!stored.thumbnail.bitmap.isRecycled) stored.thumbnail.bitmap.recycle()
            }
        }
    }
}

/** A warm candidate paired with the native attachment target MDK resolved for it. */
private class ResolvedPhotoWarm(
    val target: ChatListPhotoWarmTarget,
    val stored: StoredDisplayThumbnail,
    val native: NativeAttachmentTarget,
)

/** Resolves each entry to its native attachment target, recycling the bitmap of any entry MDK no longer knows. */
private suspend fun WhiteNoiseAppState.resolveWarmNativeTargets(
    accountRef: String,
    groupIdHex: String,
    entries: List<Pair<ChatListPhotoWarmTarget, StoredDisplayThumbnail>>,
): List<ResolvedPhotoWarm> =
    entries.mapNotNull { (target, stored) ->
        val transfer =
            AttachmentTransferRequest(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                messageIdHex = target.messageIdHex,
                attachmentIndex = target.attachmentIndex,
                sourceMessageIdHex = stored.source.sourceMessageIdHex,
            )
        val nativeTarget = resolveNativeAttachmentTarget(transfer)
        if (nativeTarget == null) stored.thumbnail.bitmap.recycle()
        nativeTarget?.let { ResolvedPhotoWarm(target, stored, it) }
    }

/**
 * Whether MDK still retains the display thumbnail of each [resolved] entry, from one batched snapshot. Returns null
 * after recycling every bitmap when there is nothing to check or the snapshot is unusable.
 */
private suspend fun WhiteNoiseAppState.retainedWarmFlags(
    accountRef: String,
    groupIdHex: String,
    resolved: List<ResolvedPhotoWarm>,
): List<Boolean>? {
    val snapshot =
        if (resolved.isEmpty()) {
            null
        } else {
            runCatchingCancellable {
                marmotIo {
                    attachmentTransferSnapshot(accountRef, groupIdHex, resolved.map { it.native.toFfi() })
                }
            }.getOrNull()
        }
    if (snapshot == null || snapshot.items.size != resolved.size) {
        resolved.forEach {
            it.stored.thumbnail.bitmap
                .recycle()
        }
        return null
    }
    return withContext(Dispatchers.IO) {
        resolved.mapIndexed { index, warm ->
            val state = snapshot.items[index].state
            !state.removesDisplayThumbnail() &&
                state.keepsDisplayThumbnail { hostHoldsOriginal(warm.target.attachmentKey) }
        }
    }
}

/**
 * Publishes the retained, still-current [resolved] thumbnails to L1 on the main thread and recycles the rest.
 * [onSettled] runs inside that main-thread block, so bitmap ownership is settled atomically with publication.
 */
private suspend fun WhiteNoiseAppState.publishRetainedWarmThumbnails(
    accountRef: String,
    sessionEpoch: Long,
    resolved: List<ResolvedPhotoWarm>,
    retainedFlags: List<Boolean>,
    onSettled: () -> Unit,
): Map<String, MediaThumbnail> =
    withContext(Dispatchers.Main.immediate) {
        val sessionCurrent = activeAccountRef == accountRef && mediaUploadSessionEpoch() == sessionEpoch
        val published = linkedMapOf<String, MediaThumbnail>()
        resolved.forEachIndexed { index, warm ->
            val key = warm.target.attachmentKey
            val existing = cachedMediaThumbnailEntry(key, requestedMaxEdgePx = 0)
            val publishable =
                sessionCurrent &&
                    retainedFlags[index] &&
                    displayThumbnails.isCurrent(warm.stored.token) &&
                    existing == null
            val cached =
                publishable &&
                    cacheMediaThumbnail(
                        key,
                        warm.stored.thumbnail.bitmap,
                        warm.stored.thumbnail.maxEdgePx,
                        warm.stored.token.bodyToken,
                        warm.stored.thumbnail.durationMs,
                    )
            if (existing == null) recordDisplayThumbnailReadOutcome(hit = cached)
            if (cached) {
                published[key] = warm.stored.thumbnail
            } else {
                if (existing != null) published[key] = existing
                warm.stored.thumbnail.bitmap
                    .recycle()
            }
        }
        onSettled()
        published
    }

/** One chat-list photo attachment to warm: its group, message, frame index and L1 cache key. */
internal data class ChatListPhotoWarmTarget(
    val groupIdHex: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val attachmentKey: String,
)
