package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.LoadedBodySearch
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.discoverableWebLinks
import dev.ipf.whitenoise.android.media.attachmentLabel
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentsFor

/** Loaded rows use displayed edits, accepted attachments and the same predicate as stored history. */
internal fun conversationSearchRecord(
    controller: ConversationController,
    item: TimelineMessage,
    nowMillis: Long,
    loadedBodies: LoadedBodySearch,
): ChatListMessageSearch.SearchableRecord {
    val record = item.record
    val timestamp = item.projected?.timelineAt ?: record.recordedAt
    val expired =
        DisappearingMessageSweep.isLocallyExpired(
            nowMillis,
            DisappearingMessageSweep.LocalExpiryRow(
                timelineAtSeconds = timestamp,
                expiresAtLocalSeconds = record.retentionExpiresAt?.takeIf { it > 0uL },
                retentionAtSendSeconds = record.retentionSeconds?.takeIf { it > 0uL },
            ),
        )
    val media = MessageAttachments.shared(record.tags, controller.attachmentsFor(item)).map { it.value }
    return object : ChatListMessageSearch.SearchableRecord {
        override val kind = record.kind
        override val deleted =
            expired ||
                item.projected?.deleted == true ||
                item.projected?.invalidationStatus != null ||
                MessageProjector.isDeleted(record.messageIdHex, controller.deletedMessageIds)
        override val plaintext = controller.displayedText(record)
        override val messageIdHex = record.messageIdHex
        override val timelineAt = timestamp
        override val sender = record.sender
        override val mediaTypes = media.map { it.mediaType }
        override val attachmentNames = media.map { it.attachmentLabel }
        override val webLinks: List<String>?
            get() =
                record.contentTokens
                    .takeIf { plaintext == record.plaintext && it.blocks.isNotEmpty() }
                    ?.let(::discoverableWebLinks)
        override val inThread = item.projected?.thread != null

        /** Loaded rows always search across collapsed whitespace, so [normalizeWhitespace] changes nothing here. */
        override fun bodyContains(
            ciNeedle: String,
            normalizeWhitespace: Boolean,
        ) = loadedBodies.matches(messageIdHex, plaintext, ciNeedle)
    }
}
