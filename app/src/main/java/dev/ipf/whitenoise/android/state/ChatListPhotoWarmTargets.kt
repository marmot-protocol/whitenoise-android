package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_VISIBLE_GALLERY_FRAMES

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
