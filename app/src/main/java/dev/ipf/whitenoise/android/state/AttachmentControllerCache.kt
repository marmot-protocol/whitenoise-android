package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.isSentFromThisDevice
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One slot identity shared by the attachment presentation and its facade adapters. */
internal fun attachmentTransferSlotKey(
    messageIdHex: String,
    attachmentIndex: Int,
): String = "$messageIdHex#$attachmentIndex"

/** Returns the conversation-local coordinator key for one attachment slot. */
internal fun ConversationController.attachmentTransferKey(
    messageIdHex: String,
    attachmentIndex: Int,
): String = attachmentTransferSlotKey(messageIdHex, attachmentIndex)

/**
 * Drops decrypted bytes after a decoder or playback failure so the next open
 * retries the network path instead of repeatedly materializing corrupt media.
 */
internal suspend fun ConversationController.evictCachedAttachment(
    messageIdHex: String,
    attachmentIndex: Int,
) {
    val account = boundAccountRef ?: return
    val cacheKey =
        dev.ipf.whitenoise.android.state.mediaCacheKey(
            account,
            group.groupIdHex,
            messageIdHex,
            attachmentIndex,
        )
    withContext(Dispatchers.Main.immediate) {
        appState.removeMediaMemoryCacheEntry(cacheKey)
    }
    withContext(Dispatchers.IO) { appState.removeMediaDiskCacheEntry(cacheKey) }
}

/**
 * Whether automatic media, custom-emoji, reaction-artwork, sticker, GIPHY, JPEG preview, event-card, or remote
 * avatar fetches are blocked in this conversation because the invite still awaits local acceptance, its
 * confirmation state is unresolved, or an optimistic Join has not yet received positive native confirmation.
 */
internal val ConversationController.automaticMediaBlockedByPendingInvite: Boolean
    get() =
        group.pendingConfirmation ||
            inviteAcceptanceResolutionPending ||
            inviteConfirmationAuthority.hasUnconfirmedOptimisticAcceptance(group)

/**
 * Resolves an attachment as either bounded in-memory bytes or a private file
 * lease, preserving single-flight transfer behavior on cache misses.
 */
@Suppress("MissingUseCall") // Caller owns and closes the returned AttachmentPlaintext lease.
internal suspend fun ConversationController.downloadAttachmentSource(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    priority: AttachmentDownloadPriority,
    senderPubkeyHex: String? = null,
    requireVerification: Boolean = false,
): AttachmentPlaintext {
    val account = boundAccountRef ?: error("no active account")
    return appState.downloadAttachmentPlaintextSource(
        request = attachmentSourceRequest(account, messageIdHex, attachmentIndex),
        reference = reference,
        priority = priority,
        automaticNetworkHold = { automaticAttachmentHoldForMessage(messageIdHex, senderPubkeyHex) },
        requireVerification = requireVerification,
    )
}

/**
 * Enqueues the durable interactive download for a confirmed attachment, as the byte-transfer path does,
 * so a streaming Open or Save that fails in the foreground still has durable work to wait for. A repeat
 * request coalesces onto the same transfer.
 */
internal fun ConversationController.enqueueInteractiveAttachmentDownload(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
) {
    val account = boundAccountRef ?: return
    if (reference.sourceEpoch == 0uL) return
    appState.enqueueAttachmentDownload(
        attachmentSourceRequest(account, messageIdHex, attachmentIndex),
        AttachmentDownloadPriority.Interactive,
    )
}

/** Reacquires only the MDK metadata for a playback file after the original lease has closed. */
internal suspend fun ConversationController.retainedAttachmentVerification(
    messageIdHex: String,
    attachmentIndex: Int,
): AttachmentVerificationFfi? {
    val account = checkNotNull(boundAccountRef)
    val request = attachmentSourceRequest(account, messageIdHex, attachmentIndex)
    return appState.retainedAsset(request)?.verification
}

/** Read only the current asset descriptor, rejecting a controller replaced during the native call. */
internal suspend fun ConversationController.retainedDocumentAsset(
    messageIdHex: String,
    attachmentIndex: Int,
): dev.ipf.marmotkit.AttachmentLocalAssetFfi? {
    val account = boundAccountRef ?: throw CancellationException("Document owner retired")
    if (!ownsRetainedForegroundPresentation) throw CancellationException("Document owner retired")
    val request = attachmentSourceRequest(account, messageIdHex, attachmentIndex)
    val asset = appState.retainedAsset(request)
    if (!ownsRetainedForegroundPresentation ||
        request != attachmentSourceRequest(account, messageIdHex, attachmentIndex)
    ) {
        throw CancellationException("Document owner or source changed")
    }
    return asset
}

/** Checks only Android's memory and hydrated disk upload caches without consulting MDK retention. */
internal suspend fun ConversationController.hasHostCachedAttachmentAfterHydration(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean {
    val account = boundAccountRef ?: return false
    return appState.hasHostCachedAttachmentAfterHydration(
        attachmentSourceRequest(account, messageIdHex, attachmentIndex),
    )
}

/** The durable identity of one attachment slot, keyed by its native source message when the projection has one. */
private fun ConversationController.attachmentSourceRequest(
    account: String,
    messageIdHex: String,
    attachmentIndex: Int,
): AttachmentTransferRequest =
    AttachmentTransferRequest(
        account,
        group.groupIdHex,
        messageIdHex,
        attachmentIndex,
        sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex),
    )

/** Returns the authoritative source id for a loaded projection, never the display id as a fallback. */
internal fun ConversationController.nativeAttachmentSourceId(messageIdHex: String): String? =
    timeline.firstOrNull { it.record.messageIdHex == messageIdHex }?.projected?.sourceMessageIdHex
        ?: timelineRecords[messageIdHex]?.sourceMessageIdHex

/**
 * Whether [item]'s send is committed but not yet delivered, read from the row in hand so a bubble need not observe the
 * whole timeline. A peer reaction can confirm delivery without a known source event; that must stop the pending
 * presentation too. Native attachment lookups still require their own authoritative target. Only a row this
 * installation sent can be awaiting delivery; the account's rows from another device or imported history cannot.
 */
internal fun ConversationController.awaitingDelivery(item: TimelineMessage): Boolean =
    item.record.isSentFromThisDevice() &&
        item.projected?.sourceMessageIdHex == null &&
        item.projected?.recipientConfirmed != true &&
        timelineRecords[item.record.messageIdHex]?.sourceMessageIdHex == null &&
        timelineRecords[item.record.messageIdHex]?.recipientConfirmed != true
