package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationInitialTimelineTest {
    @Test
    fun completePlainTextPreviewSeedsOneDisplayRow() {
        val timeline =
            initialConversationTimeline(
                preview = preview(),
                groupIdHex = GROUP_ID,
                pendingConfirmation = false,
                optimisticMessages = emptyList(),
            )
        assertEquals(1, timeline.size)
        assertEquals(MESSAGE_ID, timeline.single().record.messageIdHex)
        assertEquals("cached hello", timeline.single().record.plaintext)
        assertEquals("received", timeline.single().record.direction)
        assertEquals(MessageStatus.Received, timeline.single().status)
    }

    /** A preview that cannot paint as a complete, final row, including one naming an event card, seeds nothing. */
    @Test
    fun incompleteOrDerivedPreviewNeverSeedsAProtocolRow() {
        val rejected =
            listOf(
                preview(messageIdHex = "not-hex"),
                preview(sender = "not-hex"),
                preview(plaintext = ""),
                preview(kind = 7uL),
                preview(deleted = true),
                preview(attachmentKind = ChatListAttachmentKindFfi.PHOTO, attachmentCount = 0u),
                preview(attachmentKind = ChatListAttachmentKindFfi.VIDEO, attachmentCount = 1u),
                preview(attachmentKind = ChatListAttachmentKindFfi.AUDIO, attachmentCount = 1u),
                preview(attachmentKind = ChatListAttachmentKindFfi.FILE, attachmentCount = 1u),
                preview(attachmentKind = ChatListAttachmentKindFfi.MIXED, attachmentCount = 2u),
                preview(contentTokens = markdown(truncated = true)),
                preview(deliveryState = ChatListMessageDeliveryStateFfi.FAILED),
                // A seeded event card would paint as Loading before the first page can warm it (#2238).
                preview(plaintext = "look nostr:note1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqgw0hqv"),
                preview(plaintext = "bare note1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqgw0hqv"),
                // An escaped link destination still renders a card, so it waits for the page too.
                preview(plaintext = "[post](https\\://njump.me/note1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqgw0hqv)"),
            )
        rejected.forEach { candidate ->
            assertTrue(
                "preview must be rejected: $candidate",
                initialConversationTimeline(candidate, GROUP_ID, false, emptyList()).isEmpty(),
            )
        }
        assertTrue(
            "non-hex group id must be rejected",
            initialConversationTimeline(preview(), "not-hex", false, emptyList()).isEmpty(),
        )
    }

    /** Prose that only looks like an event reference renders no card, so it still seeds the opening row. */
    @Test
    fun cardLookalikePreviewStillSeeds() {
        listOf(
            "see footnote1 below",
            "njump.me/note1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqgw0hqv",
        ).forEach { plaintext ->
            assertEquals(
                "lookalike must seed: $plaintext",
                1,
                initialConversationTimeline(preview(plaintext = plaintext), GROUP_ID, false, emptyList()).size,
            )
        }
    }

    /** A 16-byte MLS group id with plain-text or photo previews seeds on the first frame. */
    @Test
    fun sixteenByteMlsGroupIdAndPhotoPreviewsSeedOnFirstFrame() {
        val mlsGroupId = "01".repeat(16)
        val photo =
            initialConversationTimeline(
                preview =
                    preview(
                        plaintext = "Sunset",
                        attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                        attachmentCount = 3u,
                    ),
                groupIdHex = mlsGroupId,
                pendingConfirmation = false,
                optimisticMessages = emptyList(),
                cachedThumbnailDimensions = { _, index -> if (index == 0) 640 to 480 else null },
            )
        assertEquals(1, photo.size)
        val row = photo.single()
        assertTrue(row.isInitialSeed)
        assertEquals("Sunset", row.record.plaintext)
        assertEquals(3, row.seedVisualMedia.size)
        assertEquals("640x480", row.seedVisualMedia[0].dim)
        assertEquals(null, row.seedVisualMedia[1].dim)
        assertEquals("", row.seedVisualMedia[0].ciphertextSha256)
    }

    /** A preview this device hid with "Delete for me" is not seeded, whichever hex case the stored id uses. */
    @Test
    fun hiddenPreviewIsNotSeededRegardlessOfHexCase() {
        val messageId = "ab".repeat(32)
        listOf(
            preview(messageIdHex = messageId),
            preview(
                messageIdHex = messageId,
                plaintext = "",
                attachmentKind = ChatListAttachmentKindFfi.PHOTO,
                attachmentCount = 1u,
            ),
        ).forEach { hiddenPreview ->
            listOf(messageId, messageId.uppercase()).forEach { hiddenId ->
                assertTrue(
                    initialConversationTimeline(
                        preview = hiddenPreview,
                        groupIdHex = GROUP_ID,
                        pendingConfirmation = false,
                        optimisticMessages = emptyList(),
                        hiddenMessageIds = setOf(hiddenId),
                    ).isEmpty(),
                )
            }
        }
        assertEquals(
            1,
            initialConversationTimeline(
                preview = preview(messageIdHex = messageId),
                groupIdHex = GROUP_ID,
                pendingConfirmation = false,
                optimisticMessages = emptyList(),
                hiddenMessageIds = setOf("cd".repeat(32)),
            ).size,
        )
    }

    /** An expired preview is not seeded. */
    @Test
    fun expiredPreviewIsNotSeeded() {
        val expired =
            preview().copy(
                retentionSeconds = 60uL,
                retentionExpiresAt = 50uL,
            )
        assertTrue(
            initialConversationTimeline(
                preview = expired,
                groupIdHex = GROUP_ID,
                pendingConfirmation = false,
                optimisticMessages = emptyList(),
                nowSeconds = 100uL,
            ).isEmpty(),
        )
    }

    @Test
    fun pendingPlainTextPreviewSeedsTruthfulOutgoingRow() {
        val timeline =
            initialConversationTimeline(
                preview = preview(deliveryState = ChatListMessageDeliveryStateFfi.PENDING),
                groupIdHex = GROUP_ID,
                pendingConfirmation = false,
                optimisticMessages = emptyList(),
            )
        assertEquals("sent", timeline.single().record.direction)
        assertEquals(MessageStatus.Pending, timeline.single().status)
    }

    @Test
    fun pendingInviteDoesNotExposeTheChatListPreview() {
        val optimistic =
            TimelineMessage(
                id = "msg:$MESSAGE_ID",
                record = record(plaintext = "must stay hidden"),
                status = MessageStatus.Pending,
            )
        assertTrue(initialConversationTimeline(preview(), GROUP_ID, true, listOf(optimistic)).isEmpty())
    }

    @Test
    fun optimisticFullRowWinsPreviewDeduplication() {
        val optimistic =
            TimelineMessage(
                id = "msg:$MESSAGE_ID",
                record = record(plaintext = "local optimistic"),
                status = MessageStatus.Pending,
                timelineOrder = 12uL,
            )
        val timeline =
            initialConversationTimeline(
                preview = preview(deliveryState = ChatListMessageDeliveryStateFfi.DELIVERED),
                groupIdHex = GROUP_ID,
                pendingConfirmation = false,
                optimisticMessages = listOf(optimistic),
            )
        assertEquals(listOf(optimistic), timeline)
    }

    @Test
    fun initialFailureDiscardsSeedButRefreshFailureKeepsAuthoritativeContent() {
        assertTrue(shouldDiscardInitialTimelineSeedForFailure(published = false))
        assertFalse(shouldDiscardInitialTimelineSeedForFailure(published = true))
    }

    /** Builds a selected-message preview for initial timeline seed acceptance decisions. */
    private fun preview(
        messageIdHex: String = MESSAGE_ID,
        sender: String = SENDER_ID,
        plaintext: String = "cached hello",
        kind: ULong = 9uL,
        deleted: Boolean = false,
        attachmentKind: ChatListAttachmentKindFfi? = null,
        attachmentCount: UInt = 0u,
        contentTokens: MarkdownDocumentFfi = markdown(),
        deliveryState: ChatListMessageDeliveryStateFfi = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
    ) = StateRecords.chatListPreview(
        messageIdHex = messageIdHex,
        sender = sender,
        senderDisplayName = "Sender",
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = kind,
        deleted = deleted,
        attachmentKind = attachmentKind,
        attachmentCount = attachmentCount,
        deliveryState = deliveryState,
    )

    /** Builds the sent kind-9 test message record with the given text. */
    private fun record(plaintext: String) =
        StateRecords.messageRecord(
            messageIdHex = MESSAGE_ID,
            direction = "sent",
            groupIdHex = GROUP_ID,
            sender = SENDER_ID,
            plaintext = plaintext,
            recordedAt = 11uL,
            receivedAt = 11uL,
        )

    private fun markdown(truncated: Boolean = false) = StateRecords.markdown(truncated = truncated)

    private companion object {
        val GROUP_ID = "11".repeat(32)
        val MESSAGE_ID = "22".repeat(32)
        val SENDER_ID = "33".repeat(32)
    }
}
