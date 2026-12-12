package dev.ipf.whitenoise.android.media

/**
 * Message-scoped publication fence (#674). A purge of removed messages fences their ids, which rejects every
 * publication permit for those messages captured before the purge, including a writer that has not created its
 * temp file yet. An expired attachment is fenced by its ciphertext hash ([ciphertextId]) the same way, for a purge
 * that knows the hash but not the message. Other messages, even on the same [AttachmentCachePublication] stripe,
 * keep their permits.
 *
 * Memory stays bounded: past [maxTrackedMessages] ids the fence collapses to rejecting every earlier permit, which
 * is conservative and only costs in-flight loads a retry.
 */
internal class MessagePublicationFence(
    private val maxTrackedMessages: Int = DEFAULT_MAX_TRACKED_MESSAGES,
) {
    private var generation = 0L
    private var floor = 0L
    private val fencedAt = HashMap<String, Long>()

    /** The generation a permit retains until its commit. */
    @Synchronized
    fun capture(): Long = generation

    /** Rejects every permit for [messageIdsHex] captured before this call; ids compare case-insensitively. */
    @Synchronized
    fun fence(messageIdsHex: Collection<String>) {
        generation++
        if (fencedAt.size + messageIdsHex.size > maxTrackedMessages) {
            fencedAt.clear()
            floor = generation
        } else {
            messageIdsHex.forEach { fencedAt[it.lowercase()] = generation }
        }
    }

    /** Whether a permit for [messageIdHex] captured at [captured] predates no purge of that message. */
    @Synchronized
    fun isCurrent(
        messageIdHex: String,
        captured: Long,
    ): Boolean =
        captured >= floor &&
            fencedAt[messageIdHex.lowercase()].let { fenced -> fenced == null || fenced <= captured }

    /** Whether [messageIdHex] currently has an exact removal record, independent of overflow [floor]. */
    @Synchronized
    fun hasExactFence(messageIdHex: String): Boolean = messageIdHex.lowercase() in fencedAt

    internal companion object {
        private const val DEFAULT_MAX_TRACKED_MESSAGES = 1024

        /** The fence id of an attachment's ciphertext hash, kept apart from message ids. */
        fun ciphertextId(ciphertextSha256: String): String = "sha256:${ciphertextSha256.lowercase()}"
    }
}
