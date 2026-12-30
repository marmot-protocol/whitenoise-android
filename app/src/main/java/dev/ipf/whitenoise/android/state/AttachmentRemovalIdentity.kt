package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.whitenoise.android.media.AttachmentRemovals
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.attachmentCacheAccount

/** An original source slot, with both display and source aliases; epochs and thumbnail sizes do not limit removal. */
internal class AttachmentRemovalIdentity(
    val account: String,
    val group: String,
    val messages: Set<String>,
    val index: Int,
) {
    /** Matches account labels exactly and hex identities case-insensitively, without splitting delimiters in labels. */
    fun matchesKey(key: String): Boolean {
        val indexPart = key.substringAfterLast('|').toIntOrNull()
        val messagePart = key.substringBeforeLast('|').substringAfterLast('|')
        val groupPart = key.substringBeforeLast('|').substringBeforeLast('|').substringAfterLast('|')
        return attachmentCacheAccount(key) == account &&
            indexPart == index &&
            group.equals(groupPart, ignoreCase = true) &&
            messages.any { it.equals(messagePart, ignoreCase = true) }
    }

    /** Source provenance also finds a display alias no longer present in the journal's display tuple. */
    fun matchesSource(source: DisplayThumbnailSource): Boolean {
        if (matchesKey(source.attachmentKey)) return true
        val sourceId = source.sourceMessageIdHex ?: return false
        val aliasedKey = source.attachmentKey.substringBeforeLast('|').substringBeforeLast('|') + "|$sourceId|$index"
        return source.attachmentKey.substringAfterLast('|').toIntOrNull() == index && matchesKey(aliasedKey)
    }

    /** Merges display aliases discovered in persisted thumbnail provenance into this slot's message set. */
    fun withMatchedSources(sources: Set<DisplayThumbnailSource>): AttachmentRemovalIdentity {
        val aliases =
            sources
                .filter(::matchesSource)
                .map {
                    it.attachmentKey
                        .substringBeforeLast('|')
                        .substringAfterLast('|')
                        .lowercase()
                }
        return if (aliases.isEmpty()) this else AttachmentRemovalIdentity(account, group, messages + aliases, index)
    }

    /** Tells loads that the running cleanup interrupts which attachment is gone. */
    fun recordRemoval() = AttachmentRemovals.record(account, group, messages, index)

    /** Names originals directly even when neither L1 nor a persistent thumbnail contains their key. */
    fun directKeys(): Set<String> = messages.mapTo(mutableSetOf()) { mediaCacheKey(account, group, it, index) }

    companion object {
        /** Validates unsigned native slot indices before converting them to Android's signed presentation indices. */
        fun from(
            account: String,
            removal: AttachmentBodyRemovalFfi,
        ): AttachmentRemovalIdentity {
            require(removal.attachmentIndex <= Int.MAX_VALUE.toUInt()) { "attachment removal slot out of range" }
            return AttachmentRemovalIdentity(
                account,
                removal.groupIdHex.lowercase(),
                setOf(removal.messageIdHex.lowercase(), removal.sourceMessageIdHex.lowercase()),
                removal.attachmentIndex.toInt(),
            )
        }
    }
}
