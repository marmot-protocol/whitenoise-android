package dev.ipf.whitenoise.android.media

import kotlinx.coroutines.flow.first
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Thrown when an account's attachment cleanup retires a load. The cleanup covers the whole account, so this does not
 * say that the loaded attachment was removed.
 */
internal class AttachmentBodyRetiredException(
    message: String,
) : IOException(message)

/** One attachment that a load needs, with the hash that a message purge also records. */
internal data class AttachmentLoadTarget(
    val owner: PlaybackAttachmentOwner,
    val ciphertextSha256: String?,
)

/** Describes the attachment of a staged copy for [retryAfterAttachmentCleanup]. */
internal fun SharedMediaOwnership.loadTarget(
    messageIdHex: String,
    attachmentIndex: Int,
    ciphertextSha256: String?,
) = AttachmentLoadTarget(
    PlaybackAttachmentOwner(accountRef, groupIdHex, messageIdHex, sourceMessageIdHex, attachmentIndex),
    ciphertextSha256,
)

/**
 * Runs [block], and once more when a cleanup of [account] retired it and has finished. [block] must capture its own
 * body token. The second run is skipped, through [onRemoved], when any of [targets] was itself removed since the
 * start, or when [targets] is empty and so nothing can be ruled out.
 */
internal suspend fun <T> retryAfterAttachmentCleanup(
    account: String,
    targets: List<AttachmentLoadTarget>,
    onRemoved: (AttachmentBodyRetiredException) -> Nothing = { throw it },
    block: suspend () -> T,
): T {
    val position = AttachmentBodyFence.removalPosition(account)
    val messageFence = AttachmentCachePublication.captureMessageFence()
    return try {
        block()
    } catch (retired: AttachmentBodyRetiredException) {
        AttachmentBodyFence.awaitOpen(account)
        val retained = targets.isNotEmpty() && targets.all { it.isRetainedSince(position, messageFence) }
        if (!retained) onRemoved(retired)
        block()
    }
}

/** True when neither the removal journal nor a message purge has named this attachment since the captured positions. */
private fun AttachmentLoadTarget.isRetainedSince(
    position: Long,
    messageFence: Long,
): Boolean =
    !AttachmentRemovals.containsSince(position, owner) &&
        AttachmentCachePublication.isMessageFenceCurrent(messageFence, owner.messageIdHex, ciphertextSha256) &&
        AttachmentCachePublication.isMessageFenceCurrent(messageFence, owner.sourceMessageIdHex)

/** Suspends while [account] is being cleaned up. Ticks are shared by all accounts, so each one is checked again. */
private suspend fun AttachmentBodyFence.awaitOpen(account: String) {
    reconciliationChanges.first { capture(account) != null }
}

/** Remembers which attachments the cleanups of each account removed. A full reset names none. */
internal object AttachmentRemovals {
    private val accounts = ConcurrentHashMap<String, RemovedAttachments>()

    /** Names one attachment that the running cleanup of [account] removes, before the fence opens again. */
    fun record(
        account: String,
        group: String,
        messages: Set<String>,
        index: Int,
    ) = accounts
        .getOrPut(account) { RemovedAttachments() }
        .record(AttachmentBodyFence.removalPosition(account), group, messages, index)

    /** True when [owner] was removed after a load that began at [position], or may have been. */
    fun containsSince(
        position: Long,
        owner: PlaybackAttachmentOwner,
    ): Boolean = accounts[owner.account]?.containsSince(position, owner) == true
}

/** One account's recently removed attachments, bounded so that a forgotten removal counts as a match. */
internal class RemovedAttachments {
    private class Removal(
        val position: Long,
        val group: String,
        val messages: Set<String>,
        val index: Int,
    )

    private val removals = ArrayDeque<Removal>()
    private var forgottenThrough = -1L

    /** Adds one attachment removed at [position], under every message ID known for it. */
    @Synchronized
    fun record(
        position: Long,
        group: String,
        messages: Set<String>,
        index: Int,
    ) {
        if (removals.size == MAX_REMOVALS) forgottenThrough = removals.removeFirst().position
        removals += Removal(position, group, messages, index)
    }

    /** True when [owner] was removed at or after [position], or may have been. */
    @Synchronized
    fun containsSince(
        position: Long,
        owner: PlaybackAttachmentOwner,
    ): Boolean =
        forgottenThrough >= position ||
            removals.any {
                it.position >= position && owner.matches(owner.account, it.group, it.messages, it.index)
            }

    internal companion object {
        /** Several full journal pages, so an ordinary load never outlives its record. */
        const val MAX_REMOVALS = 1_024
    }
}
