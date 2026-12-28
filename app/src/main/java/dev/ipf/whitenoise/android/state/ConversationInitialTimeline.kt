package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_VISIBLE_GALLERY_FRAMES
import dev.ipf.whitenoise.android.ui.conversation.nostr.mayNameNostrEventCard

/** Builds this controller's construction-time timeline seed using already-warm L1 thumbnail dimensions. */
internal fun ConversationController.buildInitialTimeline(
    preview: ChatListMessagePreviewFfi?,
    initialGroup: AppGroupRecordFfi,
    initialInviteConfirmationUnresolved: Boolean,
): List<TimelineMessage> =
    initialConversationTimeline(
        preview = preview,
        accountIdHex = conversationAccountIdHex,
        groupIdHex = initialGroup.groupIdHex,
        pendingConfirmation = group.pendingConfirmation || initialInviteConfirmationUnresolved,
        optimisticMessages = optimisticMessages.values,
        hiddenMessageIds = appState.hiddenMessageIdsInGroupOrNull(conversationAccountRef, initialGroup.groupIdHex),
        cachedThumbnailDimensions = { messageIdHex, attachmentIndex ->
            conversationAccountRef?.let { account ->
                appState
                    .cachedMediaThumbnailEntry(
                        mediaCacheKey(account, initialGroup.groupIdHex, messageIdHex, attachmentIndex),
                        requestedMaxEdgePx = 0,
                    )?.bitmap
                    ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
                    ?.let { it.width to it.height }
            }
        },
    )

/**
 * Builds the short-lived timeline shown while the authoritative MDK page opens.
 *
 * The chat-list projection carries less data than a full timeline row, so only
 * undeleted, non-expired kind-9 plain-text or photo previews are seeded. Photo
 * seeds reuse already-cached L1 thumbnail dimensions when present and never
 * start network transfers or open the viewer before MDK's authoritative page
 * replaces them. A preview naming an event card stays out so its card never
 * paints unwarmed (#2238). A preview this device hid with "Delete for me"
 * stays out, matching the authoritative page, and so does every preview while
 * [hiddenMessageIds] is null because that list cannot be read (#5909). Full optimistic rows take
 * precedence when the chat-list preview points at the same message.
 */
@Suppress("LongParameterList")
internal fun initialConversationTimeline(
    preview: ChatListMessagePreviewFfi?,
    groupIdHex: String,
    pendingConfirmation: Boolean,
    optimisticMessages: Collection<TimelineMessage>,
    accountIdHex: String? = null,
    hiddenMessageIds: Set<String>? = emptySet(),
    nowSeconds: ULong = currentUnixSeconds(),
    cachedThumbnailDimensions: (messageIdHex: String, attachmentIndex: Int) -> Pair<Int, Int>? = { _, _ -> null },
): List<TimelineMessage> {
    if (pendingConfirmation) return emptyList()
    val byMessageId = linkedMapOf<String, TimelineMessage>()
    optimisticMessages.forEach { message ->
        val messageId = message.record.messageIdHex.lowercase()
        if (messageId.isNotBlank()) byMessageId[messageId] = message
    }
    preview
        ?.takeUnless { hiddenMessageIds?.containsMessageId(it.messageIdHex) != false }
        ?.toInitialTimelineMessage(groupIdHex, accountIdHex, nowSeconds, cachedThumbnailDimensions)
        ?.let { seed -> byMessageId.putIfAbsent(seed.record.messageIdHex.lowercase(), seed) }
    return byMessageId.values.sortedWith(::compareTimelineMessages)
}

/** True when [messageIdHex] is in this device's "Delete for me" set, whose IDs may differ in hex case. */
internal fun Set<String>.containsMessageId(messageIdHex: String): Boolean = any { messageIdHex.equals(it, true) }

/** True when a failed first-page load must discard the seed because no authoritative page was published. */
internal fun shouldDiscardInitialTimelineSeedForFailure(published: Boolean): Boolean = !published

/** Real OpenMLS group IDs are typically 16 bytes (32 hex chars), up to MDK's 1024-byte ceiling. */
internal fun isValidMlsGroupIdHex(groupIdHex: String): Boolean =
    groupIdHex.length in 2..MAX_MLS_GROUP_ID_HEX_CHARS &&
        groupIdHex.length % 2 == 0 &&
        groupIdHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/** True for a preview of one or more photos. */
private fun ChatListMessagePreviewFfi.isRenderablePhotoPreview(): Boolean {
    val photo = attachmentKind == ChatListAttachmentKindFfi.PHOTO
    return photo && attachmentCount >= 1u
}

/** True for a non-blank preview without attachments. */
private fun ChatListMessagePreviewFfi.isRenderablePlainTextPreview(): Boolean {
    val noAttachments = attachmentKind == null && attachmentCount == 0u
    return noAttachments && plaintext.isNotBlank()
}

/** True when this preview is a well-formed, live kind-9 text or photo message safe to show before MDK answers. */
private fun ChatListMessagePreviewFfi.isRenderableInitialSeed(
    groupIdHex: String,
    nowSeconds: ULong,
): Boolean =
    ConversationController.HEX_MESSAGE_ID.matches(messageIdHex) &&
        isValidMlsGroupIdHex(groupIdHex) &&
        ConversationController.HEX_MESSAGE_ID.matches(sender) &&
        !deleted &&
        !previewExpired(nowSeconds) &&
        kind == CHAT_MESSAGE_KIND &&
        // A seeded card would start as Loading before the first page warms it, so such a preview waits for the page.
        !mayNameNostrEventCard(plaintext) &&
        !contentTokens.truncated &&
        (isRenderablePlainTextPreview() || isRenderablePhotoPreview())

/** Maps a chat-list delivery state to the seed's display status, or null when the row must wait for MDK. */
private fun initialSeedStatus(deliveryState: ChatListMessageDeliveryStateFfi): MessageStatus? =
    when (deliveryState) {
        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE -> MessageStatus.Received
        ChatListMessageDeliveryStateFfi.DELIVERED -> MessageStatus.Sent
        // Pending has a truthful display-only state and needs no retry
        // metadata. Keeping it eligible matters for offline conversations,
        // where it is often the only safe first-frame preview.
        ChatListMessageDeliveryStateFfi.PENDING -> MessageStatus.Pending
        // Failed rows expose a retry action which requires the complete
        // optimistic/projected record, not this display-shaped preview.
        ChatListMessageDeliveryStateFfi.FAILED -> null
    }

/** Seeds a first-frame timeline message from a chat-list preview, or returns null when it cannot be rendered. */
private fun ChatListMessagePreviewFfi.toInitialTimelineMessage(
    groupIdHex: String,
    accountIdHex: String?,
    nowSeconds: ULong,
    cachedThumbnailDimensions: (messageIdHex: String, attachmentIndex: Int) -> Pair<Int, Int>?,
): TimelineMessage? {
    val status = initialSeedStatus(deliveryState)
    if (status == null || !isRenderableInitialSeed(groupIdHex, nowSeconds)) return null
    val record =
        AppMessageRecordFfi(
            invalidated = false,
            messageIdHex = messageIdHex,
            direction = if (deliveryState == ChatListMessageDeliveryStateFfi.NOT_APPLICABLE) "received" else "sent",
            groupIdHex = groupIdHex,
            sender = sender,
            plaintext = plaintext,
            contentTokens = contentTokens,
            kind = kind,
            tags = emptyList(),
            sourceEpoch = null,
            retentionSeconds = retentionSeconds,
            retentionExpiresAt = retentionExpiresAt,
            recordedAt = timelineAt,
            receivedAt = timelineAt,
            sticker = sticker,
        )
    val seedVisualMedia =
        if (isRenderablePhotoPreview()) {
            val count = attachmentCount.toInt().coerceIn(1, MAX_SEEDED_PHOTO_ATTACHMENTS)
            List(count) { index ->
                val dims =
                    if (index < MAX_VISIBLE_GALLERY_FRAMES) {
                        cachedThumbnailDimensions(messageIdHex, index)
                    } else {
                        null
                    }
                MediaAttachmentReferenceFfi(
                    locators = emptyList(),
                    ciphertextSha256 = "",
                    plaintextSha256 = "",
                    nonceHex = "",
                    fileName = "",
                    mediaType = SEED_PHOTO_MEDIA_TYPE,
                    version = EncryptedMediaVersionFfi.V1,
                    sourceEpoch = 0uL,
                    dim = dims?.let { "${it.first}x${it.second}" },
                    thumbhash = null,
                )
            }
        } else {
            emptyList()
        }
    val sibling = status == MessageStatus.Received && sender.equals(accountIdHex, ignoreCase = true)
    return TimelineMessage(
        id = "msg:$messageIdHex",
        record = record,
        status = if (sibling) MessageStatus.Sent else status,
        fromOtherOwnDevice = sibling,
        isInitialSeed = true,
        seedVisualMedia = seedVisualMedia,
    )
}

/** Nostr kind of a chat message. */
private const val CHAT_MESSAGE_KIND = 9uL

/** Upper bound on a hex-encoded MLS group id (MDK allows 1024 bytes). */
private const val MAX_MLS_GROUP_ID_HEX_CHARS = 2048

/** Most photo frames a seed row carries. */
private const val MAX_SEEDED_PHOTO_ATTACHMENTS = 64

/** Placeholder media type for seeded photo references. */
private const val SEED_PHOTO_MEDIA_TYPE = "image/jpeg"
