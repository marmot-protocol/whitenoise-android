package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.core.MessageAttachments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemovedMessagePlaybackPurgeTest {
    private val playing = VoicePlaybackSource("acct", "GRP", "abcd", title = "clip")

    @Test
    fun voicePlaybackStopsOnlyForTheRemovedMessageInItsOwnConversation() {
        assertTrue(shouldStopVoicePlaybackOnRemoval(playing, "acct", "grp", setOf("ABCD"), includeUnnamed = false))
        assertFalse(shouldStopVoicePlaybackOnRemoval(playing, "acct", "grp", setOf("abc"), includeUnnamed = false))
        assertFalse(shouldStopVoicePlaybackOnRemoval(playing, "other", "grp", setOf("abcd"), includeUnnamed = false))
        assertFalse(shouldStopVoicePlaybackOnRemoval(playing, "acct", "grp2", setOf("abcd"), includeUnnamed = true))
        assertFalse(shouldStopVoicePlaybackOnRemoval(null, "acct", "grp", setOf("abcd"), includeUnnamed = true))
    }

    @Test
    fun anUnnamedRemovalStopsAnyClipOfThatConversation() {
        assertTrue(shouldStopVoicePlaybackOnRemoval(playing, "acct", "grp", emptySet(), includeUnnamed = true))
    }

    @Test
    fun expiredAttachmentsResolveToTheMessagesCarryingThem() {
        val records = listOf(record("m1", "aa"), record("m2", "bb"), record("m3", "cc"))

        assertEquals(
            ExpiredPlaybackMessages(setOf("m1", "m3"), allResolved = true),
            expiredPlaybackMessages(records, setOf("aa", "cc")),
        )
    }

    @Test
    fun anExpiredAttachmentMissingFromTheLoadedWindowIsReportedUnresolved() {
        val records = listOf(record("m1", "aa"))

        assertEquals(
            ExpiredPlaybackMessages(setOf("m1"), allResolved = false),
            expiredPlaybackMessages(records, setOf("aa", "dd")),
        )
    }

    private fun record(
        messageId: String,
        ciphertextByte: String,
    ) = TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = messageId,
        sourceMessageIdHex = null,
        direction = "received",
        groupIdHex = "grp",
        sender = "sender",
        plaintext = "",
        contentTokens = MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0)),
        kind = 9uL,
        tags = emptyList(),
        timelineAt = 1uL,
        receivedAt = 1uL,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = MessageAttachments.acceptedOutcomes(listOf(reference(ciphertextByte))),
        thread = null,
        poll = null,
        groupSystem = null,
        hasReports = false,
        edit = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        sticker = null,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )

    private fun reference(ciphertextSha256: String) =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = ciphertextSha256,
            plaintextSha256 = "bb".repeat(32),
            nonceHex = "cc".repeat(12),
            fileName = "clip.m4a",
            mediaType = "audio/mp4",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = null,
            thumbhash = null,
        )
}
