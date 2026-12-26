package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.withholdsPictures

/**
 * Whether [userAccountIdHex] is blocked (or block state is unresolved/unavailable) for this conversation's bound
 * account according to the live block-list mirror.
 */
internal fun ConversationController.isSenderBlockedInMirror(userAccountIdHex: String?): Boolean =
    appState.runtimeMirrors.blocks.isBlockedOrUnresolved(boundAccountRef, userAccountIdHex)

/**
 * Whether [senderPubkeyHex] currently has an active automatic-download trust hold for this conversation's bound
 * account — either because restricted mode blocks [senderPubkeyHex] or because the bound trust mirror is loading,
 * failed, or bound to another account.
 */
internal fun ConversationController.hasAutomaticTrustHoldFor(senderPubkeyHex: String?): Boolean =
    appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(
        accountRef = boundAccountRef,
        selfAccountIdHex = boundAccountIdHex,
        senderPubkeyHex = senderPubkeyHex,
    ) != null

/**
 * Whether [senderPubkeyHex] is currently blocked from automatic attachment downloads for this conversation's bound
 * account because the account restricts automatic downloads to trusted people and [senderPubkeyHex] is not trusted.
 */
internal fun ConversationController.isSenderUntrustedForAutoDownload(senderPubkeyHex: String?): Boolean =
    appState.runtimeMirrors.trustedFetch.isSenderUntrustedForAutoDownload(
        accountRef = boundAccountRef,
        selfAccountIdHex = boundAccountIdHex,
        senderPubkeyHex = senderPubkeyHex,
    )

/**
 * Whether this conversation is a direct message whose peer is currently blocked (or whose block list is
 * unavailable or unresolved in the bound mirror).
 */
internal val ConversationController.dmPeerBlocked: Boolean
    get() = dmPeerAccount?.let(::isSenderBlockedInMirror) == true

/** Keeps local actions restricted while a DM peer is blocked or invite acceptance is unresolved. */
internal val ConversationController.restrictsLocalMessageActions: Boolean
    get() = dmPeerBlocked || automaticMediaBlockedByPendingInvite

/** Whether outbound mutations must be refused because the DM peer is blocked or the invite is pending (#5131). */
internal val ConversationController.outboundBlockedByBlockOrInvite: Boolean
    get() = dmPeerBlocked || group.pendingConfirmation

/**
 * Whether automatic remote fetches (attachments, remote GIPHY, stickers, custom emoji, reaction artwork, JPEG
 * previews, or Nostr event cards) are blocked for [senderPubkeyHex] in this conversation because the
 * invite is pending/unresolved, the DM peer is blocked, or [senderPubkeyHex] is blocked. People's pictures ask
 * [remotePictureBlockedFor].
 */
internal fun ConversationController.automaticMediaBlockedFor(senderPubkeyHex: String? = null): Boolean =
    automaticMediaBlockedByPendingInvite ||
        dmPeerBlocked ||
        (senderPubkeyHex != null && isSenderBlockedInMirror(senderPubkeyHex))

/**
 * Whether no picture of this conversation or its people may be requested (#6279): the invite is pending or
 * unresolved, the user has left, is leaving or was removed, or the chat was deleted. MDK can refuse an open chat after
 * a removal before it sends the record of it. Attachments and other media keep [automaticMediaBlockedByPendingInvite].
 */
internal val ConversationController.withholdsPictures: Boolean
    get() =
        automaticMediaBlockedByPendingInvite ||
            selfMembership.chatDeleted ||
            (terminalConversationUnavailable && selfMembership.selfLeft && !group.isDeviceRemovedCopy()) ||
            (group.withholdsPictures && !selfMembership.stays)

/** Whether [personHex]'s picture may not be requested here, because pictures are withheld or a person is blocked. */
internal fun ConversationController.remotePictureBlockedFor(personHex: String?): Boolean =
    withholdsPictures ||
        automaticMediaBlockedFor(personHex)

/**
 * Whether header/details remote avatar fetches must fail closed for this conversation: while its pictures are
 * withheld, while a DM peer is blocked, or while [peerAccount] is blocked.
 */
internal fun ConversationController.headerRemoteAvatarFetchBlocked(peerAccount: String? = avatarAccount): Boolean =
    withholdsPictures ||
        dmPeerBlocked ||
        (peerAccount != null && isSenderBlockedInMirror(peerAccount))

/**
 * Resolves the conversation avatar source while failing closed when [headerRemoteAvatarFetchBlocked] is true:
 * remote HTTP(S) URLs are suppressed and private contact handles have any embedded published fallback stripped.
 */
internal fun ConversationController.safeConversationAvatarUrl(): String? {
    val raw = group.avatarUrl ?: avatarAccount?.let { appState.contactAvatarSource(it, boundAccountRef) }
    if (!headerRemoteAvatarFetchBlocked()) return raw
    return raw
        ?.takeIf(PrivateContactAvatarLoader::isPrivate)
        ?.let(PrivateContactAvatarLoader::withoutPublishedFallback)
}

/** Resolves the known sender public key for [messageIdHex] from the live or retained timeline, else null. */
internal fun ConversationController.timelineMessageSender(messageIdHex: String): String? =
    timeline.firstOrNull { it.record.messageIdHex == messageIdHex }?.record?.sender
        ?: timelineRecords[messageIdHex]?.sender

/**
 * Returns the source-authorization hold for an automatic foreground download of [messageIdHex], or null when
 * automatic network fetches are permitted.
 */
internal fun ConversationController.automaticAttachmentHoldForMessage(
    messageIdHex: String,
    senderPubkeyHex: String? = null,
    includeTrustedSenderPolicy: Boolean = true,
): AutomaticAttachmentHold? {
    if (automaticMediaBlockedByPendingInvite) return AutomaticAttachmentHold.PendingInvite
    val blocks = appState.runtimeMirrors.blocks
    val dmHold = dmPeerAccount?.let { blocks.automaticHoldFor(boundAccountRef, it) }
    val resolvedSender = senderPubkeyHex ?: timelineMessageSender(messageIdHex)
    val senderHold = resolvedSender?.let { blocks.automaticHoldFor(boundAccountRef, it) }
    val trustHold =
        if (includeTrustedSenderPolicy) {
            appState.runtimeMirrors.trustedFetch.automaticTrustHoldFor(
                accountRef = boundAccountRef,
                selfAccountIdHex = boundAccountIdHex,
                senderPubkeyHex = resolvedSender,
            )
        } else {
            null
        }
    return dmHold ?: senderHold ?: trustHold
}

/** Concise helper for file-bubble callers: own sends are never untrusted; blank sender keys stay null. */
internal fun ConversationController.isUntrustedRemoteSender(
    mine: Boolean,
    senderKey: String,
): Boolean = !mine && isSenderUntrustedForAutoDownload(senderKey.ifBlank { null })
