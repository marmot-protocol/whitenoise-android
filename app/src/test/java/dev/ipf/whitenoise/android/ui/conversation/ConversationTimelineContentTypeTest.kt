package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationTimelineContentTypeTest {
    /** Adjacent plain, system, poll, visual, audio, document and event rows reuse separate pools. */
    @Test
    fun mixedTranscriptRowsUseTheBucketForTheirLayout() {
        assertEquals(ConversationTimelineContentType.Text, type(row()))
        assertEquals(ConversationTimelineContentType.System, type(row(kind = 1210uL)))
        assertEquals(ConversationTimelineContentType.Poll, type(row(kind = 1068uL)))
        assertEquals(ConversationTimelineContentType.MediaSingle, type(row(media = listOf("image/png"))))
        assertEquals(ConversationTimelineContentType.MediaAlbum, type(row(media = listOf("image/png", "video/mp4"))))
        assertEquals(ConversationTimelineContentType.Voice, type(row(media = listOf("audio/ogg"))))
        assertEquals(ConversationTimelineContentType.File, type(row(media = listOf("application/pdf"))))
        assertEquals(
            ConversationTimelineContentType.EventCard,
            type(row(text = "nostr:note1${"q".repeat(58)}")),
        )
    }

    /** Local hides override attachment metadata, while pending uploads use their retained visual tile count. */
    @Test
    fun placeholdersAndOptimisticAlbumsUseTheirDisplayedShape() {
        val image = row(media = listOf("image/png"))
        assertEquals(
            ConversationTimelineContentType.Placeholder,
            conversationTimelineContentType(image, setOf(image.record.messageIdHex), null, emptyList()),
        )
        val pendingImage = PendingAttachment(byteArrayOf(1), "image/png", "photo.png")
        assertEquals(
            ConversationTimelineContentType.MediaAlbum,
            conversationTimelineContentType(
                row().copy(projected = null),
                emptySet(),
                null,
                listOf(pendingImage, pendingImage),
            ),
        )
    }

    /** Classifies a row using only the metadata needed to pick a reusable slot. */
    private fun type(row: TimelineMessage) = conversationTimelineContentType(row, emptySet(), null, emptyList())

    /** Builds an engine-projected message with accepted attachment slots in protocol order. */
    private fun row(
        kind: ULong = 9uL,
        text: String = "A message",
        media: List<String> = emptyList(),
    ): TimelineMessage {
        val row = projectedTimelineMessage(timelineAppMessage("test-message").copy(kind = kind, plaintext = text))
        return row.copy(
            projected =
                checkNotNull(row.projected).copy(
                    media =
                        media.mapIndexed { index, mime ->
                            MediaAttachmentOutcomeFfi.Accepted(
                                attachmentIndex = index.toUInt(),
                                reference =
                                    MediaAttachmentReferenceFfi(
                                        locators = emptyList(),
                                        ciphertextSha256 = "",
                                        plaintextSha256 = "",
                                        nonceHex = "",
                                        fileName = "attachment",
                                        mediaType = mime,
                                        version = EncryptedMediaVersionFfi.V1,
                                        sourceEpoch = 1uL,
                                        dim = null,
                                        thumbhash = null,
                                    ),
                            )
                        },
                ),
        )
    }
}
