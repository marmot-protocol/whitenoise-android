package dev.ipf.whitenoise.android.media

/**
 * Message-scoped publication fence (#674). A purge of removed messages fences their ids, which rejects every
 * publication permit for those messages captured before the purge, including a writer that has not created its
 * temp file yet. Other messages, even on the same [AttachmentCachePublication] stripe, keep their permits.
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

    /** Rejects every permit captured before this call, for a purge that cannot name its messages. */
    @Synchronized
    fun fenceAll() {
        generation++
        fencedAt.clear()
        floor = generation
    }

    /** Whether a permit for [messageIdHex] captured at [captured] predates no purge of that message. */
    @Synchronized
    fun isCurrent(
        messageIdHex: String,
        captured: Long,
    ): Boolean =
        captured >= floor &&
            fencedAt[messageIdHex.lowercase()].let { fenced -> fenced == null || fenced <= captured }

    private companion object {
        const val DEFAULT_MAX_TRACKED_MESSAGES = 1024
    }
}
