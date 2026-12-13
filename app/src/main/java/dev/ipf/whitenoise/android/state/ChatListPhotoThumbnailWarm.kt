package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.StoredDisplayThumbnail
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_VISIBLE_GALLERY_FRAMES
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

    /** Cancels the active warm job and forgets its dedupe signature. */
    fun clear() {
        job?.cancel()
        job = null
        lastSignature = emptyList()
    }
}

/** Warms visible chat-list notification avatars and top photo-preview L2 display thumbnails. */
internal fun ChatsController.warmVisibleChatListMedia(
    visible: List<ChatListItem>,
    avatarWarmLimit: Int,
) {
    val warmCount = minOf(visible.size, avatarWarmLimit)
    for (index in 0 until warmCount) {
        preWarmNotificationAvatars(visible[index])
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
    val candidates =
        withContext(Dispatchers.IO) {
            targets.mapNotNull { target ->
                runCatchingCancellable {
                    displayThumbnails.readStoredByAttachmentKey(target.attachmentKey)?.let { target to it }
                }.getOrNull()
            }
        }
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
        resolved.forEach { it.stored.thumbnail.bitmap.recycle() }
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
            if (existing == null) recordDisplayThumbnailReadOutcome(hit = publishable)
            if (publishable) {
                cacheMediaThumbnail(key, warm.stored.thumbnail.bitmap, warm.stored.thumbnail.maxEdgePx)
                published[key] = warm.stored.thumbnail
            } else {
                if (existing != null) published[key] = existing
                warm.stored.thumbnail.bitmap.recycle()
            }
        }
        onSettled()
        published
    }

/**
 * Up to [CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT] uncached photo attachments of the first [CHAT_LIST_PHOTO_WARM_CHAT_LIMIT]
 * warmable photo-preview chats in [visibleItems] order, for the active [accountRef] only.
 */
internal fun WhiteNoiseAppState.selectChatListPhotoWarmTargets(
    accountRef: String,
    visibleItems: List<ChatListItem>,
    nowSeconds: ULong = currentUnixSeconds(),
): List<ChatListPhotoWarmTarget> {
    if (activeAccountRef != accountRef) return emptyList()
    val targets = ArrayList<ChatListPhotoWarmTarget>(CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT)
    var warmedChats = 0
    for (item in visibleItems) {
        val hasRoom = warmedChats < CHAT_LIST_PHOTO_WARM_CHAT_LIMIT && targets.size < CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT
        val preview = if (hasRoom) warmablePhotoPreviewOf(item, accountRef, nowSeconds) else null
        if (preview != null && appendUncachedPhotoWarmTargets(accountRef, item.group.groupIdHex, preview, targets)) {
            warmedChats++
        }
    }
    return targets
}

/** The photo preview of a confirmed chat [item] when it may be warmed, otherwise null. */
private fun WhiteNoiseAppState.warmablePhotoPreviewOf(
    item: ChatListItem,
    accountRef: String,
    nowSeconds: ULong,
): ChatListMessagePreviewFfi? =
    item.projection
        ?.lastMessage
        ?.takeUnless { item.group.pendingConfirmation || item.inviteConfirmationUnresolved }
        ?.takeIf { isWarmablePhotoPreview(accountRef, item.group.groupIdHex, it, nowSeconds) }

/** Appends [preview]'s uncached visible frames to [targets] up to the total limit; true when any was added. */
private fun WhiteNoiseAppState.appendUncachedPhotoWarmTargets(
    accountRef: String,
    groupIdHex: String,
    preview: ChatListMessagePreviewFfi,
    targets: MutableList<ChatListPhotoWarmTarget>,
): Boolean {
    val visibleFrames = preview.attachmentCount.toInt().coerceIn(1, MAX_VISIBLE_GALLERY_FRAMES)
    var added = false
    for (index in 0 until visibleFrames) {
        val key = mediaCacheKey(accountRef, groupIdHex, preview.messageIdHex, index)
        val hasRoom = targets.size < CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT
        if (hasRoom && cachedMediaThumbnailEntry(key, requestedMaxEdgePx = 0) == null) {
            targets += ChatListPhotoWarmTarget(groupIdHex, preview.messageIdHex, index, key)
            added = true
        }
    }
    return added
}

/** True for an undeleted, unexpired, unhidden photo preview from an unblocked sender in a valid group. */
private fun WhiteNoiseAppState.isWarmablePhotoPreview(
    accountRef: String,
    groupIdHex: String,
    preview: ChatListMessagePreviewFfi,
    nowSeconds: ULong,
): Boolean {
    val photo = preview.attachmentKind == ChatListAttachmentKindFfi.PHOTO && preview.attachmentCount >= 1u
    val wellFormed =
        ConversationController.HEX_MESSAGE_ID.matches(preview.messageIdHex) &&
            ConversationController.HEX_MESSAGE_ID.matches(preview.sender) &&
            isValidMlsGroupIdHex(groupIdHex)
    val visible = !preview.deleted && !preview.previewExpired(nowSeconds)
    return photo &&
        wellFormed &&
        visible &&
        !runtimeMirrors.blocks.isBlocked(preview.sender) &&
        !hiddenMessageIdsInGroup(accountRef, groupIdHex).containsMessageId(preview.messageIdHex)
}

/** The current wall-clock time in whole Unix seconds, never negative. */
internal fun currentUnixSeconds(): ULong = (System.currentTimeMillis() / MILLIS_PER_SECOND).coerceAtLeast(0L).toULong()

/** One chat-list photo attachment to warm: its group, message, frame index and L1 cache key. */
internal data class ChatListPhotoWarmTarget(
    val groupIdHex: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val attachmentKey: String,
)

/** Milliseconds per second for wall-clock conversion. */
private const val MILLIS_PER_SECOND = 1_000L
/** Most chats whose latest photos are warmed per pass. */
private const val CHAT_LIST_PHOTO_WARM_CHAT_LIMIT = 6
/** Most photo attachments warmed per pass across all chats. */
private const val CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT = 12
