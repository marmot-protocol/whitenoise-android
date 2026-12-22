package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BubbleMediaTest {
    @Test
    fun partitionsConfirmedMediaAndPreservesProtocolIndices() {
        val media =
            bubbleMedia(
                mediaReferences =
                    listOf(
                        reference("clip.mp4", "video/mp4"),
                        reference("first.jpg", "image/jpeg"),
                        reference("voice.ogg", "audio/ogg"),
                        reference("notes.pdf", "application/pdf"),
                        reference("second.webp", "image/webp"),
                    ),
                pendingAttachments = emptyList(),
            )
        assertEquals(listOf(1, 4), media.images.map { it.index })
        assertEquals(listOf(2), media.audio.map { it.index })
        assertEquals(listOf(0), media.videos.map { it.index })
        assertEquals(listOf(3), media.files.map { it.index })
        assertEquals(listOf(0, 1, 4), media.visuals.map { it.index })
        assertTrue(media.hasConfirmedMedia)
    }

    /** A rejected slot stays out of every media bucket but keeps its siblings' protocol indexes intact. */
    @Test
    fun rejectedSlotsRenderAsPlaceholdersWithoutRenumberingSiblings() {
        val rejection = MediaAttachmentRejectionFfi(MediaAttachmentRejectionKindFfi.UNSUPPORTED_FORMAT, "unknown")
        val media =
            bubbleMedia(
                attachments =
                    MessageAttachmentSet(
                        accepted =
                            MessageAttachments.indexed(listOf(reference("first.jpg", "image/jpeg"))) +
                                listOf(IndexedValue(2, reference("notes.pdf", "application/pdf"))),
                        rejected = listOf(IndexedValue(1, rejection)),
                    ),
                pendingAttachments = emptyList(),
            )
        assertEquals(listOf(0), media.images.map { it.index })
        assertEquals(listOf(2), media.files.map { it.index })
        assertEquals(listOf(1), media.rejected.map { it.index })
        assertEquals(
            MediaAttachmentRejectionKindFfi.UNSUPPORTED_FORMAT,
            media.rejected
                .single()
                .value.kind,
        )
        assertTrue(media.hasConfirmedMedia)
    }

    @Test
    fun stagedFileAudioIsLeftToThePendingFileCard() {
        val file = File.createTempFile("staged-audio", ".part")
        try {
            val staged =
                PendingAttachment(ByteArray(0), "audio/mpeg", "song.mp3", sourceFile = StagedUploadSource(file, 8L))
            val media = bubbleMedia(emptyList(), listOf(staged, pending("voice.ogg", "audio/ogg")))
            assertEquals(listOf(1), media.pendingAudio.map { it.index })
        } finally {
            file.delete()
        }
    }

    @Test
    fun stagedFileAudioCountsAsAGeneralFileCard() {
        val file = File.createTempFile("staged-audio", ".part")
        try {
            val staged =
                PendingAttachment(ByteArray(0), "audio/mpeg", "song.mp3", sourceFile = StagedUploadSource(file, 8L))
            assertTrue(isPendingGeneralFile(staged))
            assertTrue(isPendingGeneralFile(pending("notes.pdf", "application/pdf")))
            assertFalse(isPendingGeneralFile(pending("voice.ogg", "audio/ogg")))
            assertFalse(isPendingGeneralFile(pending("clip.mp4", "video/mp4")))
            assertFalse(isPendingGeneralFile(pending("photo.jpg", "image/jpeg")))
        } finally {
            file.delete()
        }
    }

    @Test
    fun projectsPendingAudioAndVisualsWithoutReorderingTheirIndices() {
        val media =
            bubbleMedia(
                mediaReferences = emptyList(),
                pendingAttachments =
                    listOf(
                        pending("voice.ogg", "audio/ogg"),
                        pending("clip.mp4", "video/mp4", dim = "1280x720"),
                        pending("photo.jpg", "image/jpeg", dim = "640x480", thumbhash = "hash"),
                        pending("notes.pdf", "application/pdf"),
                    ),
            )
        assertEquals(listOf(0), media.pendingAudio.map { it.index })
        assertEquals(listOf(1, 2), media.pendingVisuals.map { it.index })
        assertEquals("clip.mp4", media.pendingVisuals[0].value.fileName)
        assertEquals("1280x720", media.pendingVisuals[0].value.dim)
        assertEquals("hash", media.pendingVisuals[1].value.thumbhash)
        assertFalse(media.hasConfirmedMedia)
    }

    /** Both a standalone file and the last of several files can carry the message time. */
    @Test
    fun lastFileCardOwnsTheFooterWithoutACaption() {
        assertTrue(fileCardOwnsFooter(deleted = false, fileCount = 1))
        assertTrue(fileCardOwnsFooter(deleted = false, fileCount = 3))
    }

    /** A removed attachment has no card that can carry the footer. */
    @Test
    fun deletedOrMissingFileCardsLeaveTheFooterOutside() {
        assertFalse(fileCardOwnsFooter(deleted = true, fileCount = 1))
        assertFalse(fileCardOwnsFooter(deleted = false, fileCount = 0))
    }

    /** Captions retain the timestamp even when several attachments precede the text. */
    @Test
    fun captionedFileHandsTheFooterToItsCaption() {
        assertFalse(fileCardOwnsFooter(deleted = false, fileCount = 1, hasCaption = true))
        assertFalse(fileCardOwnsFooter(deleted = false, fileCount = 2, hasCaption = true))
    }

    /** A retained generic file with no confirmed media selects the pending file renderer. */
    @Test
    fun pendingFilePlaceholderOwnsTheOptimisticFileState() {
        assertTrue(
            shouldShowPendingFilePlaceholder(
                deleted = false,
                hasConfirmedMedia = false,
                pendingAudioCount = 0,
                pendingVisualCount = 0,
                hasPendingMediaMarker = true,
            ),
        )
    }

    @Test
    fun pendingFilePlaceholderNeverDuplicatesAnotherMediaRenderer() {
        assertFalse(
            shouldShowPendingFilePlaceholder(
                deleted = false,
                hasConfirmedMedia = true,
                pendingAudioCount = 0,
                pendingVisualCount = 0,
                hasPendingMediaMarker = true,
            ),
        )
        assertFalse(
            shouldShowPendingFilePlaceholder(
                deleted = false,
                hasConfirmedMedia = false,
                pendingAudioCount = 1,
                pendingVisualCount = 0,
                hasPendingMediaMarker = true,
            ),
        )
        assertFalse(
            shouldShowPendingFilePlaceholder(
                deleted = false,
                hasConfirmedMedia = false,
                pendingAudioCount = 0,
                pendingVisualCount = 1,
                hasPendingMediaMarker = true,
            ),
        )
    }

    private fun reference(
        fileName: String,
        mediaType: String,
    ) = attachmentReference(
        ciphertextSha256 = "",
        plaintextSha256 = "",
        nonceHex = "",
        fileName = fileName,
        mediaType = mediaType,
        sourceEpoch = 7uL,
    )

    private fun pending(
        fileName: String,
        mediaType: String,
        dim: String? = null,
        thumbhash: String? = null,
    ) = PendingAttachment(
        plaintextBytes = byteArrayOf(1),
        mediaType = mediaType,
        fileName = fileName,
        dim = dim,
        thumbhash = thumbhash,
    )
}
