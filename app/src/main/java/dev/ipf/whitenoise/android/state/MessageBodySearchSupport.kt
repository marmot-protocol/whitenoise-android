package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.core.discoverableWebLinks
import dev.ipf.whitenoise.android.media.attachmentLabel

/** MDK's timeline query code for any attachment, regardless of type. */
internal const val MDK_ANY_ATTACHMENT = 5u

/**
 * Whether a stored row has outlived its disappearing-message deadline and must stay out of search.
 *
 * The transcript hides an expired message as soon as its deadline passes, but the engine's prune is
 * periodic, so the row survives in the store for up to an hour afterwards and longer when a read
 * anchor defers it. Every search surface reads that store directly, so without this check a message
 * the user watched disappear still answers queries, with its body and its attachment names.
 *
 * This is deliberately stricter than the transcript: it ignores the read-anchor deferral that keeps
 * an unread message visible. Search has no reading position to anchor to, and for a disappearing
 * message the safe direction is to stop surfacing it rather than to keep it findable.
 */
internal fun isRetentionExpiredForSearch(
    record: TimelineMessageRecordFfi,
    nowMillis: Long,
): Boolean = DisappearingMessageSweep.isLocallyExpired(nowMillis = nowMillis, row = searchExpiryRow(record))

/** The unix second a row stops being searchable under [isRetentionExpiredForSearch], or null if it never does. */
internal fun retentionDeadlineForSearch(record: TimelineMessageRecordFfi): ULong? {
    val row = searchExpiryRow(record)
    return DisappearingMessageSweep.resolveLocalExpirySeconds(row)
}

/** The read-anchor-free expiry input search uses for one row. */
private fun searchExpiryRow(record: TimelineMessageRecordFfi) =
    DisappearingMessageSweep.LocalExpiryRow(
        timelineAtSeconds = record.timelineAt,
        // Zero is not a real deadline: the engine emits it when retention is off, and
        // reading it as epoch would hide every row.
        expiresAtLocalSeconds = record.retentionExpiresAt?.takeIf { it > 0uL },
        retentionAtSendSeconds = record.retentionSeconds?.takeIf { it > 0uL },
    )

/** Adapts a native projected row to the search predicate using its visible text and accepted attachments. */
internal fun searchableTimelineRecord(
    record: TimelineMessageRecordFfi,
    media: List<MediaAttachmentReferenceFfi> = searchableAttachments(record),
): ChatListMessageSearch.SearchableRecord =
    object : ChatListMessageSearch.SearchableRecord {
        override val kind = record.kind
        override val deleted = record.deleted || record.invalidationStatus != null
        override val plaintext = record.plaintext
        override val messageIdHex = record.messageIdHex
        override val timelineAt = record.timelineAt
        override val sender = record.sender
        override val mediaTypes = media.map { it.mediaType }
        override val attachmentNames = media.map { it.attachmentLabel }
        override val mediaLabels = attachmentNames.zip(media) { name, ref -> name.ifBlank { ref.mediaType } }
        override val webLinks: List<String>?
            get() =
                record.contentTokens
                    .takeIf { it.blocks.isNotEmpty() }
                    ?.let(::discoverableWebLinks)
        override val inThread = record.thread != null
    }

/** Use the same accepted attachment roles as Shared in this chat. */
internal fun searchableAttachments(record: TimelineMessageRecordFfi): List<MediaAttachmentReferenceFfi> =
    MessageAttachments.shared(record.tags, MessageAttachments.accepted(record.media)).map { it.value }

/** Highlights needle hits while preserving allowed body mentions, or shows the leading text for a filter-only hit. */
internal fun messageSearchSnippet(
    match: ChatListMessageSearch.SearchableRecord,
    needle: String,
    allowedMentionBech32s: Set<String>? = emptySet(),
): SnippetHighlight? =
    if (needle.isEmpty()) {
        ChatListMessageSearch.buildFilteredSnippet(match.plaintext, match.mediaLabels)
    } else {
        ChatListMessageSearch.buildSnippet(match.plaintext, needle, allowedMentionBech32s = allowedMentionBech32s)
            ?: match.attachmentNames.firstNotNullOfOrNull { ChatListMessageSearch.buildSnippet(it, needle) }
            ?: match.webLinks.orEmpty().firstNotNullOfOrNull { ChatListMessageSearch.buildSnippet(it, needle) }
    }
