package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.StoredDisplayThumbnail
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_VISIBLE_GALLERY_FRAMES
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tracks the active chat-list L2 photo-thumbnail warm job and deduplicates repeated recomputes. */
internal class ChatListPhotoThumbnailWarmState {
    var job: Job? = null
    var lastSignature: List<String> = emptyList()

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
    if (!presentationLifetime.isHostStarted) return
    val account = accountRef ?: return
    val targets = appState.selectChatListPhotoWarmTargets(account, visible)
    val signature = targets.map { it.attachmentKey }
    if (signature.isEmpty() || signature == photoThumbnailWarm.lastSignature) return
    photoThumbnailWarm.lastSignature = signature
    photoThumbnailWarm.job?.cancel()
    photoThumbnailWarm.job =
        recomputeScope.launch {
            runCatchingCancellable {
                appState.warmChatListPhotoPreviewThumbnails(account, visible)
            }
        }
}

/**
 * Reads already-persisted L2 display thumbnails for the top visible photo-preview chats into L1 memory after
 * verifying MDK retention in one batched native snapshot per group. Never opens originals or starts downloads.
 */
internal suspend fun WhiteNoiseAppState.warmChatListPhotoPreviewThumbnails(
    accountRef: String,
    visibleItems: List<ChatListItem>,
    nowSeconds: ULong = (System.currentTimeMillis() / 1_000L).coerceAtLeast(0L).toULong(),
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
        val resolved =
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
                if (nativeTarget == null) {
                    stored.thumbnail.bitmap.recycle()
                    null
                } else {
                    Triple(target, stored, nativeTarget)
                }
            }
        if (resolved.isEmpty()) {
            settled = true
            return emptyMap()
        }
        val snapshot =
            runCatchingCancellable {
                marmotIo {
                    attachmentTransferSnapshot(accountRef, groupIdHex, resolved.map { it.third.toFfi() })
                }
            }.getOrNull()
        if (snapshot == null || snapshot.items.size != resolved.size) {
            resolved.forEach {
                it.second.thumbnail.bitmap
                    .recycle()
            }
            settled = true
            return emptyMap()
        }
        val retainedFlags =
            withContext(Dispatchers.IO) {
                resolved.mapIndexed { index, (target, _, _) ->
                    val state = snapshot.items[index].state
                    !state.removesDisplayThumbnail() &&
                        state.keepsDisplayThumbnail { hostHoldsOriginal(target.attachmentKey) }
                }
            }
        return withContext(Dispatchers.Main.immediate) {
            val sessionCurrent = activeAccountRef == accountRef && mediaUploadSessionEpoch() == sessionEpoch
            val published = linkedMapOf<String, MediaThumbnail>()
            resolved.forEachIndexed { index, (target, stored, _) ->
                val existing = cachedMediaThumbnailEntry(target.attachmentKey, requestedMaxEdgePx = 0)
                val publishable =
                    sessionCurrent &&
                        retainedFlags[index] &&
                        displayThumbnails.isCurrent(stored.token) &&
                        existing == null
                if (publishable) {
                    cacheMediaThumbnail(target.attachmentKey, stored.thumbnail.bitmap, stored.thumbnail.maxEdgePx)
                    published[target.attachmentKey] = stored.thumbnail
                } else {
                    if (existing != null) published[target.attachmentKey] = existing
                    stored.thumbnail.bitmap.recycle()
                }
            }
            settled = true
            published
        }
    } finally {
        if (!settled) {
            entries.forEach { (_, stored) ->
                if (!stored.thumbnail.bitmap.isRecycled) stored.thumbnail.bitmap.recycle()
            }
        }
    }
}

internal fun WhiteNoiseAppState.selectChatListPhotoWarmTargets(
    accountRef: String,
    visibleItems: List<ChatListItem>,
    nowSeconds: ULong = (System.currentTimeMillis() / 1_000L).coerceAtLeast(0L).toULong(),
): List<ChatListPhotoWarmTarget> {
    if (activeAccountRef != accountRef) return emptyList()
    val targets = ArrayList<ChatListPhotoWarmTarget>(CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT)
    var warmedChats = 0
    for (item in visibleItems) {
        if (warmedChats >= CHAT_LIST_PHOTO_WARM_CHAT_LIMIT || targets.size >= CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT) break
        if (item.group.pendingConfirmation || item.inviteConfirmationUnresolved) continue
        val preview = item.projection?.lastMessage ?: continue
        val groupIdHex = item.group.groupIdHex
        if (
            preview.deleted ||
            preview.previewExpired(nowSeconds) ||
            preview.attachmentKind != ChatListAttachmentKindFfi.PHOTO ||
            preview.attachmentCount < 1u ||
            !ConversationController.HEX_MESSAGE_ID.matches(preview.messageIdHex) ||
            !isValidMlsGroupIdHex(groupIdHex) ||
            !ConversationController.HEX_MESSAGE_ID.matches(preview.sender) ||
            runtimeMirrors.blocks.isBlocked(preview.sender)
        ) {
            continue
        }
        val visibleFrames = preview.attachmentCount.toInt().coerceIn(1, MAX_VISIBLE_GALLERY_FRAMES)
        var addedForChat = false
        for (index in 0 until visibleFrames) {
            if (targets.size >= CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT) break
            val key = mediaCacheKey(accountRef, groupIdHex, preview.messageIdHex, index)
            if (cachedMediaThumbnailEntry(key, requestedMaxEdgePx = 0) != null) continue
            targets += ChatListPhotoWarmTarget(groupIdHex, preview.messageIdHex, index, key)
            addedForChat = true
        }
        if (addedForChat) warmedChats++
    }
    return targets
}

internal data class ChatListPhotoWarmTarget(
    val groupIdHex: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val attachmentKey: String,
)

private const val CHAT_LIST_PHOTO_WARM_CHAT_LIMIT = 6
private const val CHAT_LIST_PHOTO_WARM_TOTAL_LIMIT = 12
