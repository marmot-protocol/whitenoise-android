package dev.ipf.whitenoise.android.media

import java.io.File
import java.io.IOException

/**
 * Thrown when an ephemeral playback publication is fenced because the app entered the background. Callers treat this
 * as a deferred retry on the next foreground start rather than a persistent attachment download failure.
 */
internal class EphemeralPlaybackBackgroundFencedException : IOException("playback fenced by backgrounding")

private val CiphertextSha256Pattern = Regex("^[0-9a-fA-F]{64}$")

/** Process-only provenance for a received or confirmed attachment playback copy. */
internal data class PlaybackAttachmentOwner(
    val account: String,
    val groupIdHex: String,
    val messageIdHex: String,
    val sourceMessageIdHex: String,
    val attachmentIndex: Int,
) {
    /** Matches an account reset or one original source slot across display aliases and epochs. */
    fun matches(
        account: String,
        groupIdHex: String?,
        messageIdsHex: Set<String>,
        attachmentIndex: Int?,
    ): Boolean =
        this.account == account &&
            (groupIdHex == null || this.groupIdHex.equals(groupIdHex, true)) &&
            (attachmentIndex == null || this.attachmentIndex == attachmentIndex) &&
            (
                messageIdsHex.isEmpty() ||
                    messageIdsHex.any {
                        it.equals(messageIdHex, true) || it.equals(sourceMessageIdHex, true)
                    }
            )
}

/** Logical in-memory identity for one ephemeral playback copy (never serialized into a filename). */
internal data class EphemeralPlaybackKey(
    val directoryPath: String,
    val messageIdHexLower: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
    val ciphertextSha256Lower: String?,
    val owner: PlaybackAttachmentOwner? = null,
)

/** Attachment identity arguments for [EphemeralPlaybackStore] lookups, publications, and invalidations. */
internal data class EphemeralPlaybackSlot(
    val cacheRoot: File,
    val directoryName: String,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val sourceEpoch: ULong,
    val ciphertextSha256: String? = null,
    val owner: PlaybackAttachmentOwner? = null,
    val bodyToken: AttachmentBodyFence.Token? = owner?.let { AttachmentBodyFence.capture(it.account) },
) {
    /** Normalized lowercase 64-hex ciphertext digest, or null when blank or malformed. */
    val normalizedHash: String? = ciphertextSha256?.takeIf(CiphertextSha256Pattern::matches)?.lowercase()

    /** In-memory lookup key for this slot. */
    val key: EphemeralPlaybackKey =
        EphemeralPlaybackKey(
            directoryPath = File(cacheRoot, directoryName).absolutePath,
            messageIdHexLower = messageIdHex.lowercase(),
            attachmentIndex = attachmentIndex,
            sourceEpoch = sourceEpoch,
            ciphertextSha256Lower = normalizedHash,
            owner = owner,
        )

    /**
     * Stable in-memory coordination key for single-flight and path-lock serialization; never used on disk. It includes
     * the body generation, so a load begun after a cleanup never joins one that the cleanup has already retired.
     */
    val coordinationKey: String =
        "${key.directoryPath}#${key.messageIdHexLower}#${key.attachmentIndex}#${key.sourceEpoch}" +
            "#${key.ciphertextSha256Lower.orEmpty()}#$owner#${bodyToken?.generation}"

    /** True when a cleanup retired the body this owned slot was captured for. */
    fun isBodyRetired(): Boolean = owner != null && !AttachmentBodyFence.isCurrentFor(bodyToken, owner.account)
}

/** One tracked ephemeral playback copy (either in-flight publication or committed for active session use). */
internal class EphemeralPlaybackEntry internal constructor(
    val key: EphemeralPlaybackKey,
    val metadata: PlaybackPlaintextName,
    val file: File,
    internal val backgroundGeneration: Long = 0L,
    internal val allowWhileBackgrounded: Boolean = false,
    internal val bodyToken: AttachmentBodyFence.Token? = null,
) {
    /** Count of successful lookups after commit, guarded by [EphemeralPlaybackStore.lock]. */
    internal var lookupCount: Int = 0
    internal val removalCallbacks = HashSet<() -> Unit>()
}
