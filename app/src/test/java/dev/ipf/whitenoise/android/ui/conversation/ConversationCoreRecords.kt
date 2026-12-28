package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage

/** Received message records shared by the conversation tests. */
internal object ConversationCoreRecords {
    /** Seeds the received direction with one timestamp for both recording and receipt. */
    fun received(
        id: String,
        plaintext: String = id,
        sender: String = "alice",
        kind: ULong = 9uL,
        recordedAt: ULong = 1uL,
        groupIdHex: String = "group",
        contentTokens: MarkdownDocumentFfi = EMPTY_MARKDOWN_DOCUMENT,
        sourceEpoch: ULong? = null,
    ) = StateRecords.messageRecord(
        messageIdHex = id,
        groupIdHex = groupIdHex,
        sender = sender,
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = kind,
        sourceEpoch = sourceEpoch,
        recordedAt = recordedAt,
        receivedAt = recordedAt,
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
