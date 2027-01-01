package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.readWithin
import dev.ipf.whitenoise.android.media.requirePreview
import dev.ipf.whitenoise.android.media.useClosingOffMain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Captures the account session and body generation before a retained presentation read. */
internal data class MediaCachePresentationSession(
    val accountRef: String,
    val epoch: Long,
    val bodyToken: AttachmentBodyFence.Token? = AttachmentBodyFence.capture(accountRef),
)

/** Main-safe L1 probe used to seed a returning file bubble without a frame gap. */
internal fun ConversationController.hasCachedAttachmentInMemory(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean {
    val account = boundAccountRef ?: return false
    return appState.cachedMediaPlaintext(
        mediaCacheKey(account, group.groupIdHex, messageIdHex, attachmentIndex),
    ) != null
}

/**
 * Reads authenticated local bytes without allowing a missing or corrupt entry to initiate a native fetch.
 *
 * An entry small enough for the L1 cache is read directly, a larger one is authenticated into a private lease and
 * copied within [maxBytes], so a cache-only render never holds more than the presentation budget on the heap.
 */
internal suspend fun ConversationController.cachedAttachmentPlaintext(
    messageIdHex: String,
    attachmentIndex: Int,
    maxBytes: Long = ATTACHMENT_PRESENTATION_MAX_BYTES,
): ByteArray? {
    val account = boundAccountRef ?: return null
    val key = mediaCacheKey(account, group.groupIdHex, messageIdHex, attachmentIndex)
    // Every path honours [maxBytes]: an over-budget entry is rejected from its indexed size before anything is
    // decrypted, and the bounded lease still refuses a source that turns out larger than declared.
    return withContext(Dispatchers.Main.immediate) { appState.cachedMediaPlaintext(key) }
        ?.also { bytes ->
            if (bytes.size > maxBytes) throw AttachmentTooLargeToPresentException(maxBytes, bytes.size.toLong())
        }
        ?: withContext(Dispatchers.IO) {
            appState.diskMediaCache.plaintextSizeOf(key)?.let { size ->
                if (size > maxBytes) throw AttachmentTooLargeToPresentException(maxBytes, size)
            }
            appState.diskMediaCache.getIfSmall(key, maxBytes)
                ?: appState.diskMediaCache
                    .materialize(key) { ensureActive() }
                    ?.let(AttachmentPlaintext::Lease)
                    ?.use { lease -> lease.readWithin(maxBytes) }
        }
}

/**
 * Reads MDK-retained plaintext for a cache-only render, never starting a transfer and never copying more than
 * [maxBytes].
 *
 * The host presentation caches can be empty while MDK still holds verified bytes, for example after the cache was
 * trimmed or for media received while no host copy was written. A result that finishes after an account or session
 * change is rejected. An asset declaring more than [maxBytes] is refused without being copied into a lease.
 */
internal suspend fun ConversationController.retainedNativeAttachmentBytes(
    messageIdHex: String,
    attachmentIndex: Int,
    maxBytes: Long = ATTACHMENT_PRESENTATION_MAX_BYTES,
    previewMediaType: String = "image/*",
    tolerateBodyReadFailure: Boolean = false,
): ByteArray? {
    val account = boundAccountRef ?: return null
    val request =
        AttachmentTransferRequest(
            account,
            group.groupIdHex,
            messageIdHex,
            attachmentIndex,
            sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex),
        )
    val onBodyReadFailure: (() -> Unit)? = if (tolerateBodyReadFailure) ({}) else null
    @Suppress("MissingUseCall") // readRetainedAttachmentBytes closes the returned plaintext via useClosingOffMain.
    return appState.readRetainedAttachmentBytes(account, maxBytes, previewMediaType) {
        appState.openNativeAttachment(request, maxBytes, onBodyReadFailure = onBodyReadFailure)
    }
}

/**
 * Materializes the plaintext [open] returns off the main thread, within [maxBytes], and hands it back only while
 * [accountRef] and the media session epoch are still the live ones, see [useRetainedAttachment].
 *
 * A retained asset above [maxBytes] is rejected before any array is allocated and its lease is closed, the caller
 * presents it as too large to preview rather than as a failed transfer.
 */
internal suspend fun WhiteNoiseAppState.readRetainedAttachmentBytes(
    accountRef: String,
    maxBytes: Long = ATTACHMENT_PRESENTATION_MAX_BYTES,
    previewMediaType: String = "image/*",
    open: suspend () -> AttachmentPlaintext?,
): ByteArray? =
    useRetainedAttachment(accountRef, open) { plaintext ->
        plaintext.requirePreview(previewMediaType)
        plaintext.readWithin(maxBytes)
    }

/**
 * Hands the plaintext [open] returns to [block], closes it off the main thread, a lease deleting its file, and returns
 * the result only while [accountRef] and the media session epoch are still the live ones.
 *
 * A controller's bound account never changes after it is created, so it cannot detect a switch. The live active
 * account and the epoch are read on Main both before the open starts and after [block] returns.
 */
internal suspend fun <T : Any> WhiteNoiseAppState.useRetainedAttachment(
    accountRef: String,
    open: suspend () -> AttachmentPlaintext?,
    block: suspend (AttachmentPlaintext) -> T?,
): T? {
    val session =
        withContext(Dispatchers.Main.immediate) {
            MediaCachePresentationSession(accountRef, mediaUploadSessionEpoch())
        }
    if (!withContext(Dispatchers.Main.immediate) { mediaCachePresentationSessionCurrent(session) }) return null
    val result = open()?.useClosingOffMain { plaintext -> block(plaintext) }
    return result?.takeIf { withContext(Dispatchers.Main.immediate) { mediaCachePresentationSessionCurrent(session) } }
}

/** Reconcile presentation state with the encrypted L1/L2 cache. */
internal suspend fun ConversationController.refreshAttachmentTransferState(
    messageIdHex: String,
    attachmentIndex: Int,
) {
    attachmentTransfers.refresh(attachmentTransferKey(messageIdHex, attachmentIndex)) {
        val account = boundAccountRef ?: return@refresh false
        appState.isAttachmentCachedForPresentation(
            AttachmentTransferRequest(
                account,
                group.groupIdHex,
                messageIdHex,
                attachmentIndex,
                sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex),
            ),
        )
    }
}

/**
 * Probes retained attachment availability without decrypting L2 bytes or
 * publishing a stale account's result after an account/session change.
 */
internal suspend fun WhiteNoiseAppState.isAttachmentCachedForPresentation(request: AttachmentTransferRequest): Boolean {
    val presentationSession =
        withContext(Dispatchers.Main.immediate) {
            MediaCachePresentationSession(request.accountRef, mediaUploadSessionEpoch())
        }
    val presentationCurrentAtStart =
        withContext(Dispatchers.Main.immediate) {
            mediaCachePresentationSessionCurrent(presentationSession)
        }
    if (!presentationCurrentAtStart) return false
    val cached = hasCachedAttachmentAfterHydration(request)
    return withContext(Dispatchers.Main.immediate) {
        mediaCachePresentationSessionCurrent(presentationSession) && cached
    }
}

/** Rejects results after either an account switch or body retirement. */
private fun WhiteNoiseAppState.mediaCachePresentationSessionCurrent(session: MediaCachePresentationSession): Boolean {
    assertMainThread { "mediaCachePresentationSessionCurrent" }
    return activeAccountRef == session.accountRef &&
        mediaUploadSessionEpoch() == session.epoch &&
        session.bodyToken?.let(AttachmentBodyFence::isCurrent) == true
}
