package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Covers [committedButUnpublishedProjectionForOptimistic]'s media arm and ±1s timestamp tolerance. */
class ConvergenceRetryMediaMatchTest {
    @Test
    fun mediaPendingMatchesImetaProjectionByNearTimestampIgnoringBody() {
        val projected = imetaProjection("engine-id", timelineAt = 11uL)
        assertEquals(projected, matchOptimistic(mediaPendingOptimistic(recordedAt = 10uL), projected))
    }

    @Test
    fun mediaPendingTwoSecondSkewIsNotMatched() {
        assertNull(matchOptimistic(mediaPendingOptimistic(10uL), imetaProjection("engine-id", timelineAt = 12uL)))
    }

    @Test
    fun textSendToleratesExactlyOneSecondOfSkew() {
        val projected = textProjection("engine-id", plaintext = "retry me", timelineAt = 11uL)
        assertEquals(projected, matchOptimistic(textOptimistic("retry me", recordedAt = 10uL), projected))
    }

    @Test
    fun mediaPendingDoesNotMatchATextProjectionWithDifferentBody() {
        val projected = textProjection("engine-id", plaintext = "unrelated text", timelineAt = 10uL)
        assertNull(matchOptimistic(mediaPendingOptimistic(recordedAt = 10uL), projected))
    }

    @Test
    fun projectionFromAnotherGroupIsNeverMatched() {
        val projected = imetaProjection("engine-id", timelineAt = 10uL, groupIdHex = "other-group")
        assertNull(matchOptimistic(mediaPendingOptimistic(recordedAt = 10uL), projected))
    }

    private fun matchOptimistic(
        optimistic: AppMessageRecordFfi,
        projected: TimelineMessageRecordFfi,
    ) = committedButUnpublishedProjectionForOptimistic(mapOf(projected.messageIdHex to projected), optimistic, "alice")

    private fun mediaPendingOptimistic(recordedAt: ULong) =
        record(
            plaintext = "📎 a.pdf",
            tags = listOf(MessageTagFfi(listOf("_media_pending", "a.pdf", "application/pdf"))),
            recordedAt = recordedAt,
        )

    private fun textOptimistic(
        plaintext: String,
        recordedAt: ULong,
    ) = record(plaintext, emptyList(), recordedAt)

    private fun record(
        plaintext: String,
        tags: List<MessageTagFfi>,
        recordedAt: ULong,
    ) = StateRecords.messageRecord(
        messageIdHex = "uuid-temp",
        direction = "sent",
        sender = "alice",
        plaintext = plaintext,
        tags = tags,
        recordedAt = recordedAt,
        receivedAt = recordedAt,
    )

    private fun imetaProjection(
        messageIdHex: String,
        timelineAt: ULong,
        groupIdHex: String = "group",
    ) = projection(
        messageIdHex = messageIdHex,
        plaintext = "",
        tags = listOf(MessageTagFfi(listOf("imeta", "url https://example/a.pdf", "m application/pdf"))),
        timelineAt = timelineAt,
        groupIdHex = groupIdHex,
    )

    private fun textProjection(
        messageIdHex: String,
        plaintext: String,
        timelineAt: ULong,
    ) = projection(messageIdHex, plaintext, emptyList(), timelineAt, "group")

    private fun projection(
        messageIdHex: String,
        plaintext: String,
        tags: List<MessageTagFfi>,
        timelineAt: ULong,
        groupIdHex: String,
    ) = StateRecords.timelineRecord(
        messageIdHex = messageIdHex,
        groupIdHex = groupIdHex,
        plaintext = plaintext,
        tags = tags,
        timelineAt = timelineAt,
        receivedAt = timelineAt,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
    )
}
