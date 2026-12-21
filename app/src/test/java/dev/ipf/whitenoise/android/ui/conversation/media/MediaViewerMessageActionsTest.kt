package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appMessageRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Exercises the production page/owner boundary and the native whole-message eligibility path. */
class MediaViewerMessageActionsTest {
    private val owner = ConversationMediaViewerOwner("account-a", "group", 1)
    private val references = listOf(reference("photo.jpg"), reference("second.jpg"))
    private val page = MediaViewerPage("album", 1, references[1], false, "alice", 1uL)

    /** Forwarding from the second page keeps every attachment in its original order. */
    @Test
    fun forwardingSecondPagePreservesWholeAlbumAndOriginalIndices() {
        val eligibility =
            mediaViewerForwardEligibility(
                page,
                item(),
                references,
                true,
                emptySet(),
                100uL,
                "edited caption",
            )
        val payload = (eligibility as ForwardEligibility.Eligible).payload as ForwardMessagePayload.Media
        assertEquals("album", payload.sourceMessageIdHex)
        assertEquals("group", payload.sourceGroupIdHex)
        assertEquals(listOf(0, 1), payload.attachments.map { it.attachmentIndex })
        assertEquals(references, payload.attachments.map { it.reference })
        assertEquals("edited caption", payload.caption)
    }

    /** Eligibility is recomputed at action time rather than trusting previously painted controls. */
    @Test
    fun removedReadOnlyPendingFailedAndExpiredSourcesCannotEnterPicker() {
        assertNull(mediaViewerForwardEligibility(page, item(), references, false, emptySet(), 100uL))
        for (status in listOf(MessageStatus.Pending, MessageStatus.Failed)) {
            assertNull(
                mediaViewerForwardEligibility(page, item().copy(status = status), references, true, emptySet(), 100uL),
            )
        }
        val expired = item().let { it.copy(record = it.record.copy(retentionExpiresAt = 100uL)) }
        assertNull(mediaViewerForwardEligibility(page, expired, references, true, emptySet(), 100uL))
        assertNull(mediaViewerForwardEligibility(page, item(), references.take(1), true, emptySet(), 100uL))
    }

    /** Source epoch upgrades cannot dispatch a stale reference through a newly rendered page. */
    @Test
    fun sourceEpochChangeRequiresTheCurrentAuthoritativePage() {
        val upgraded = references.map { it.copy(sourceEpoch = 8uL) }
        assertNull(mediaViewerForwardEligibility(page, item(), upgraded, true, emptySet(), 100uL))
        val current = page.copy(reference = upgraded[1])
        val oldRecord = item().let { it.copy(record = it.record.copy(sourceEpoch = 1uL)) }
        assertNull(mediaViewerForwardEligibility(current, oldRecord, upgraded, true, emptySet(), 100uL))
        val authoritative = oldRecord.copy(record = oldRecord.record.copy(sourceEpoch = 8uL))
        val eligibility = mediaViewerForwardEligibility(current, authoritative, upgraded, true, emptySet(), 100uL)
        val payload = (eligibility as ForwardEligibility.Eligible).payload as ForwardMessagePayload.Media
        assertEquals(8uL, payload.attachments[1].reference?.sourceEpoch)
    }

    /** A missing sibling is recoverable only while the whole source is valid. */
    @Test
    fun onlyAValidAlbumCanOfferDownloadFeedback() {
        val album = listOf(references.first().copy(locators = emptyList(), sourceEpoch = 1uL), page.reference)
        val current = item()
        val expired = current.copy(record = current.record.copy(retentionExpiresAt = 100uL))
        val invalid = current.copy(record = current.record.copy(invalidated = true))
        assertEquals(
            ForwardEligibility.Blocked(ForwardBlockedReason.UnavailableAttachment),
            mediaViewerForwardEligibility(page, current, album, true, emptySet(), 100uL),
        )
        assertNull(mediaViewerForwardEligibility(page, expired, album, true, emptySet(), 100uL))
        assertNull(mediaViewerForwardEligibility(page, invalid, album, true, emptySet(), 100uL))
        assertNull(mediaViewerForwardEligibility(page, current, album, false, emptySet(), 100uL))
        assertNull(mediaViewerForwardEligibility(page, current, album + album.first(), true, emptySet(), 100uL))
        assertNull(
            mediaViewerForwardEligibility(page.copy(attachmentIndex = 0), current, album, true, emptySet(), 100uL),
        )
    }

    @Test
    fun capturedActionsRejectEveryReplacementAndDispose() {
        val gate = MediaViewerActionGate(owner)
        val delivered = mutableListOf<MediaViewerPage>()
        gate.currentPage = page
        gate.dispatch(page, owner) { delivered += it }
        for (replacement in listOf(
            page.copy(messageIdHex = "another"),
            page.copy(groupIdHex = "other-group"),
            page.copy(attachmentIndex = 0),
            page.copy(mine = true),
            page.copy(reference = page.reference.copy(sourceEpoch = 9uL)),
        )) {
            gate.currentPage = replacement
            gate.dispatch(page, owner) { delivered += it }
        }
        gate.currentPage = page
        gate.dispatch(page, owner.copy(accountRef = "account-b")) { delivered += it }
        gate.dispatch(page, owner.copy(conversationId = "other")) { delivered += it }
        gate.dispatch(page, owner.copy(runtimeGeneration = 2)) { delivered += it }
        gate.close()
        gate.dispatch(page, owner) { delivered += it }
        assertEquals(listOf(page), delivered)
    }

    /** An admitted export follows its owner lifetime, while ordinary page selection stays independent. */
    @Test
    fun exportOwnerLifetimeRejectsAccountRuntimeAndDetachButAllowsPageChanges() {
        val gate = MediaViewerActionGate(owner)
        gate.currentPage = page
        assertEquals(true, gate.ownerIsCurrent(owner))
        gate.currentPage = page.copy(attachmentIndex = 0)
        assertEquals(true, gate.ownerIsCurrent(owner))
        assertEquals(false, gate.ownerIsCurrent(owner.copy(accountRef = "account-b")))
        assertEquals(false, gate.ownerIsCurrent(owner.copy(runtimeGeneration = 2)))
        assertEquals(
            false,
            MediaViewerActionGate(owner.copy(accountRef = null)).ownerIsCurrent(owner.copy(accountRef = null)),
        )
        gate.close()
        assertEquals(false, gate.ownerIsCurrent(owner))
    }

    private fun item(): TimelineMessage {
        val record =
            appMessageRecord(
                messageIdHex = "album",
                groupIdHex = "group",
                sender = "alice",
                plaintext = "caption",
                tags = listOf(MessageTagFfi(listOf("imeta", "first")), MessageTagFfi(listOf("imeta", "second"))),
            )
        return TimelineMessage("album", record, MessageStatus.Received)
    }

    private fun reference(name: String) =
        attachmentReference(
            locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/blob")),
            ciphertextSha256 = "aa".repeat(32),
            plaintextSha256 = "bb".repeat(32),
            nonceHex = "cc".repeat(12),
            fileName = name,
            mediaType = "image/jpeg",
        )
}
