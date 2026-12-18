package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage

/** Received message records shared by the conversation tests. */
internal object ConversationCoreRecords {
    fun received(
        id: String,
        plaintext: String = id,
        sender: String = "alice",
        kind: ULong = 9uL,
        recordedAt: ULong = 1uL,
        groupIdHex: String = "group",
        contentTokens: MarkdownDocumentFfi = EMPTY_MARKDOWN_DOCUMENT,
        sourceEpoch: ULong? = null,
    ) = AppMessageRecordFfi(
        invalidated = false,
        messageIdHex = id,
        direction = "received",
        groupIdHex = groupIdHex,
        sender = sender,
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = kind,
        tags = emptyList(),
        sourceEpoch = sourceEpoch,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = recordedAt,
        receivedAt = recordedAt,
        sticker = null,
    )

    /** A received timeline row keyed `msg:<id>`. */
    fun receivedRow(
        id: String,
        plaintext: String = id,
        sender: String = "alice",
        kind: ULong = 9uL,
        recordedAt: ULong = 1uL,
        timelineOrder: ULong = 0uL,
    ) = TimelineMessage(
        id = "msg:$id",
        record = received(id, plaintext, sender, kind, recordedAt),
        status = MessageStatus.Received,
        timelineOrder = timelineOrder,
    )
}
