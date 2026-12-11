package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.media3.common.C
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ConversationMediaViewerSessionTest {
    private val owner =
        ConversationMediaViewerOwner(accountRef = "personal", conversationId = "group-a", runtimeGeneration = 7)

    @Test
    fun thumbnailRegistrationsCannotCrossOwnerGenerations() {
        val first = ConversationMediaViewerSessionState(owner)
        val replacement = ConversationMediaViewerSessionState(owner.copy(runtimeGeneration = 8))
        assertFalse(first.thumbnails === replacement.thumbnails)
        assertNull(replacement.thumbnails.find(ConversationMediaViewerAttachmentId("message-a", 0)))
    }

    @Test
    fun sameLogicalAttachmentKeepsItsSessionAcrossReferenceUpgrade() {
        val state = ConversationMediaViewerSessionState(owner)
        assertTrue(state.open(request(messageId = "message-a", attachmentIndex = 2, sourceEpoch = 0uL)))
        val opened = requireNotNull(state.active)
        assertTrue(state.open(request(messageId = "message-a", attachmentIndex = 2, sourceEpoch = 9uL)))
        val upgraded = requireNotNull(state.active)
        assertEquals(opened.sessionId, upgraded.sessionId)
        assertEquals(opened.selectedAttachment, upgraded.selectedAttachment)
        assertEquals(
            9uL,
            upgraded.request.attachments
                .single()
                .value.sourceEpoch,
        )
        assertTrue(
            state.open(
                request(
                    messageId = "message-a",
                    attachmentIndex = 2,
                    sourceEpoch = 10uL,
                    plaintextSha256 = "dd".repeat(32),
                ),
            ),
        )
        val changedContent = requireNotNull(state.active)
        assertEquals(opened.sessionId, changedContent.sessionId)
        assertEquals(opened.selectedAttachment, changedContent.selectedAttachment)
        assertEquals(
            "dd".repeat(32),
            changedContent.request.attachments
                .single()
                .value.plaintextSha256,
        )
    }

    /** Retains selection/player identity across epoch changes and re-keys for file or crypto changes. */
    @Test
    fun sourceEpochUpgradeKeepsSelectionAndRekeysOnlyForPlaybackIdentityChanges() {
        val state = ConversationMediaViewerSessionState(owner)
        val fallback = request(messageId = "message-a", attachmentIndex = 0, sourceEpoch = 0uL)
        assertTrue(state.open(fallback))
        val sessionId = requireNotNull(state.active).sessionId
        val selectedSibling = ConversationMediaViewerAttachmentId("message-b", 3)
        assertTrue(state.selectPage(sessionId, selectedSibling))
        val authoritative = request(messageId = "message-a", attachmentIndex = 0, sourceEpoch = 9uL)
        assertTrue(state.open(authoritative))
        val upgraded = requireNotNull(state.active)
        assertEquals(sessionId, upgraded.sessionId)
        assertEquals(selectedSibling, upgraded.selectedAttachment)
        val retainedFile = File("/cache/message-a-0-9.mp4")
        assertEquals(
            videoViewerPlayerKey(retainedFile, "message-a", 0, fallback.attachments.single().value),
            videoViewerPlayerKey(retainedFile, "message-a", 0, authoritative.attachments.single().value),
        )
        assertFalse(
            videoViewerPlayerKey(retainedFile, "message-a", 0, authoritative.attachments.single().value) ==
                videoViewerPlayerKey(
                    File("/cache/message-a-0-10.mp4"),
                    "message-a",
                    0,
                    authoritative.attachments.single().value,
                ),
        )
        assertFalse(
            videoViewerPlayerKey(retainedFile, "message-a", 0, authoritative.attachments.single().value) ==
                videoViewerPlayerKey(
                    retainedFile,
                    "message-a",
                    0,
                    reference(sourceEpoch = 9uL, plaintextSha256 = "dd".repeat(32)),
                ),
        )
        assertFalse(
            videoViewerPlayerKey(retainedFile, "message-a", 0, authoritative.attachments.single().value) ==
                videoViewerPlayerKey(
                    retainedFile,
                    "message-a",
                    0,
                    reference(sourceEpoch = 9uL, version = EncryptedMediaVersionFfi.V2),
                ),
        )
    }

    @Test
    fun pageSelectionKeepsTheActiveGeneration() {
        val state = ConversationMediaViewerSessionState(owner)
        state.open(request(messageId = "message-a", attachmentIndex = 0))
        val sessionId = requireNotNull(state.active).sessionId
        assertTrue(
            state.selectPage(sessionId = sessionId, attachment = ConversationMediaViewerAttachmentId("message-b", 4)),
        )
        assertEquals(
            ConversationMediaViewerAttachmentId("message-b", 4),
            requireNotNull(state.active).selectedAttachment,
        )
    }

    @Test
    fun videoPagedFromAnImageKeepsTheMixedMediaSession() {
        val state = ConversationMediaViewerSessionState(owner)
        val request =
            ConversationMediaViewerOpenRequest(
                messageIdHex = "mixed-message",
                attachments =
                    listOf(
                        IndexedValue(0, reference(mediaType = "image/jpeg", fileName = "still.jpg")),
                        IndexedValue(1, reference(mediaType = "video/mp4", fileName = "clip.mp4")),
                        IndexedValue(2, reference(mediaType = "image/png", fileName = "second-still.png")),
                    ),
                tappedAttachmentIndex = 0,
                sender = "sender",
                recordedAt = 1uL,
                mine = false,
            )
        assertTrue(state.open(request))
        val sessionId = requireNotNull(state.active).sessionId
        assertTrue(
            state.selectPage(
                sessionId = sessionId,
                attachment = ConversationMediaViewerAttachmentId("mixed-message", 1),
            ),
        )
        assertEquals(sessionId, requireNotNull(state.active).sessionId)
        assertEquals(
            ConversationMediaViewerAttachmentId("mixed-message", 1),
            requireNotNull(state.active).selectedAttachment,
        )
        assertTrue(
            state.selectPage(
                sessionId = sessionId,
                attachment = ConversationMediaViewerAttachmentId("mixed-message", 2),
            ),
        )
        assertTrue(
            state.selectPage(
                sessionId = sessionId,
                attachment = ConversationMediaViewerAttachmentId("mixed-message", 1),
            ),
        )
        assertEquals(sessionId, requireNotNull(state.active).sessionId)
        assertEquals(
            ConversationMediaViewerAttachmentId("mixed-message", 1),
            requireNotNull(state.active).selectedAttachment,
        )
    }

    @Test
    fun staleCallbacksCannotSelectOrDismissANewerSession() {
        val state = ConversationMediaViewerSessionState(owner)
        state.open(request(messageId = "old-message", attachmentIndex = 0))
        val oldSessionId = requireNotNull(state.active).sessionId
        state.open(request(messageId = "new-message", attachmentIndex = 1))
        val newSession = requireNotNull(state.active)
        assertFalse(
            state.selectPage(
                sessionId = oldSessionId,
                attachment = ConversationMediaViewerAttachmentId("old-message", 3),
            ),
        )
        assertFalse(state.dismiss(oldSessionId))
        assertEquals(newSession, state.active)
        assertTrue(state.dismiss(newSession.sessionId))
        assertNull(state.active)
        assertFalse(state.dismiss(newSession.sessionId))
    }

    @Test
    fun newOwnerAndOwnerWithoutAnAccountFailClosed() {
        val current = ConversationMediaViewerSessionState(owner)
        current.open(request(messageId = "message-a", attachmentIndex = 0))
        val anotherConversation = ConversationMediaViewerSessionState(owner.copy(conversationId = "group-b"))
        val anotherAccount = ConversationMediaViewerSessionState(owner.copy(accountRef = "work"))
        val recreated = ConversationMediaViewerSessionState(owner)
        val missingAccount = ConversationMediaViewerSessionState(owner.copy(accountRef = null))
        assertNull(anotherConversation.active)
        assertNull(anotherAccount.active)
        assertNull(recreated.active)
        assertFalse(missingAccount.open(request(messageId = "message-a", attachmentIndex = 0)))
        assertNull(missingAccount.active)
    }

    /** Rejects malformed opens and copies accepted attachment lists away from caller mutation. */
    @Test
    fun invalidRequestsFailClosedAndAcceptedAttachmentsAreDefensivelyCopied() {
        val state = ConversationMediaViewerSessionState(owner)
        assertFalse(state.open(request(messageId = "", attachmentIndex = 0)))
        assertFalse(state.open(request(messageId = "message-a", attachmentIndex = -1)))
        val attachments = mutableListOf(IndexedValue(2, reference()))
        val accepted =
            ConversationMediaViewerOpenRequest(
                messageIdHex = "message-a",
                attachments = attachments,
                tappedAttachmentIndex = 2,
                sender = "sender",
                recordedAt = 1uL,
                mine = false,
            )
        assertTrue(state.open(accepted))
        attachments.clear()
        assertEquals(1, requireNotNull(state.active).request.attachments.size)
        assertEquals(2, requireNotNull(state.active).selectedAttachment.attachmentIndex)
    }

    /** #5044: a dismissed viewer's position survives in the session and the next open resumes from it. */
    @Test
    fun reopeningAVideoResumesWhereTheDismissedViewerStopped() {
        val state = ConversationMediaViewerSessionState(owner)
        val clip = videoKey("message-a", 0)
        assertTrue(state.open(request(messageId = "message-a", attachmentIndex = 0)))
        val first = requireNotNull(state.active)
        val firstPlayer = state.videoPositions.handle(clip)
        assertNull("a first open starts at the beginning", firstPlayer.takeRestorePosition())
        assertTrue(firstPlayer.save(positionMs = 3_600L, durationMs = 6_000L, ended = false))
        assertTrue(state.dismiss(first.sessionId))

        assertTrue(state.open(request(messageId = "message-a", attachmentIndex = 0)))
        val reopened = requireNotNull(state.active)
        assertTrue("reopening is a new viewer session", reopened.sessionId != first.sessionId)
        val reopenedPlayer = state.videoPositions.handle(clip)
        assertEquals(3_600L, reopenedPlayer.takeRestorePosition())
        assertEquals("a page left before its seek landed seeks again", 3_600L, reopenedPlayer.takeRestorePosition())
        reopenedPlayer.observe(3_600L)
        assertNull("once the seek lands the player keeps its own position", reopenedPlayer.takeRestorePosition())
    }

    /** A completed or rewound video replays from the start instead of resuming at its end. */
    @Test
    fun aCompletedOrRewoundVideoStartsFromTheBeginning() {
        val positions = VideoResumePositions()
        val clip = videoKey("message-a", 0)
        listOf(
            Triple(6_000L, 6_000L, true),
            Triple(6_000L, 6_000L, false),
            Triple(0L, 6_000L, false),
        ).forEach { (position, duration, ended) ->
            val watched = positions.handle(clip).also { it.takeRestorePosition() }
            assertTrue(watched.save(2_000L, duration, ended = false))
            assertEquals(2_000L, positions.positionFor(clip))
            val finished = positions.handle(clip).also { it.takeRestorePosition() }
            finished.observe(2_000L)
            assertTrue(finished.save(position, duration, ended))
            assertNull("position=$position ended=$ended", positions.positionFor(clip))
        }
    }

    /** Distinct attachments keep separate positions; a replaced attachment drops the old content's position. */
    @Test
    fun distinctAttachmentsKeepTheirOwnPositionsAndReplacementDropsTheOldOne() {
        val positions = VideoResumePositions()
        val first = videoKey("message-a", 0)
        val sibling = videoKey("message-a", 1)
        val other = videoKey("message-b", 0)
        positions.played(first, 1_000L)
        positions.played(sibling, 2_000L)
        assertEquals(1_000L, positions.positionFor(first))
        assertEquals(2_000L, positions.positionFor(sibling))
        assertNull(positions.positionFor(other))

        val replacedPlayer = positions.handle(first).also { it.takeRestorePosition() }
        val replaced = videoKey("message-a", 0, plaintextSha256 = "dd".repeat(32))
        val replacement = positions.handle(replaced)
        assertNull("new content does not inherit a position", replacement.takeRestorePosition())
        assertNull("the replaced content's position is dropped before it plays", positions.positionFor(first))
        assertTrue(replacement.save(500L, 6_000L, ended = false))
        assertFalse("a late save of the replaced content is refused", replacedPlayer.save(4_000L, 6_000L, false))
        assertNull(positions.positionFor(first))
        assertEquals(500L, positions.positionFor(replaced))
        assertEquals(2_000L, positions.positionFor(sibling))
    }

    /** A late release from an older viewer, or a neighbour page that never played, cannot overwrite a position. */
    @Test
    fun staleOrNeverCurrentPlayersCannotOverwriteThePosition() {
        val positions = VideoResumePositions()
        val clip = videoKey("message-a", 0)
        val older = positions.handle(clip).also { it.takeRestorePosition() }
        val newer = positions.handle(clip).also { it.takeRestorePosition() }
        assertTrue(newer.save(4_000L, 6_000L, ended = false))
        assertFalse(older.save(1_000L, 6_000L, ended = false))
        assertFalse(older.save(6_000L, 6_000L, ended = true))
        assertEquals(4_000L, positions.positionFor(clip))

        val neighbour = positions.handle(clip)
        assertFalse("a page that never became current records nothing", neighbour.save(0L, 6_000L, ended = false))
        assertEquals(4_000L, positions.positionFor(clip))
    }

    /** Closing a reopened video before its resume seek lands keeps the saved position instead of resetting it. */
    @Test
    fun closingBeforeTheResumeSeekLandsKeepsThePosition() {
        val positions = VideoResumePositions()
        val clip = videoKey("message-a", 0)
        positions.played(clip, 3_600L)

        val unconfirmed = positions.handle(clip)
        assertEquals(3_600L, unconfirmed.takeRestorePosition())
        assertFalse(unconfirmed.save(positionMs = 0L, durationMs = C.TIME_UNSET, ended = false))
        assertEquals(3_600L, positions.positionFor(clip))

        val landed = positions.handle(clip)
        assertEquals(3_600L, landed.takeRestorePosition())
        landed.observe(3_600L)
        assertTrue("after the seek lands, rewinding to the start is recorded", landed.save(0L, 6_000L, ended = false))
        assertNull(positions.positionFor(clip))

        positions.played(clip, 3_600L)
        val finishedBeforeConfirming = positions.handle(clip).also { it.takeRestorePosition() }
        assertTrue(finishedBeforeConfirming.save(6_000L, 6_000L, ended = true))
        assertNull("a finished clip replays from the start", positions.positionFor(clip))
    }

    /** A replaced player released after its replacement is admitted, before that plays, cannot restore its entry. */
    @Test
    fun aReplacedPlayerReleasedBeforeItsReplacementPlaysCannotRestoreTheOldEntry() {
        val positions = VideoResumePositions()
        val original = videoKey("message-a", 0)
        val oldPlayer = positions.handle(original).also { it.takeRestorePosition() }
        val replaced = videoKey("message-a", 0, plaintextSha256 = "dd".repeat(32))
        val neverPlayed = positions.handle(replaced)
        assertFalse(oldPlayer.save(4_000L, 6_000L, ended = false))
        assertFalse(neverPlayed.save(0L, 6_000L, ended = false))
        assertNull(positions.positionFor(original))
        assertNull(positions.positionFor(replaced))
        assertEquals(0, positions.size)

        val sameContentReplacementFile = positions.handle(replaced).also { it.takeRestorePosition() }
        positions.handle(replaced)
        assertTrue(
            "a new file of the same content keeps the old player's position",
            sameContentReplacementFile.save(2_000L, 6_000L, ended = false),
        )
        assertEquals(2_000L, positions.positionFor(replaced))
    }

    /** A seek by the person before the restore lands is recorded instead of the restore target. */
    @Test
    fun aSeekBeforeTheRestoreLandsReplacesTheRestoreTarget() {
        val positions = VideoResumePositions()
        val clip = videoKey("message-a", 0)
        positions.played(clip, 3_600L)
        val reopened = positions.handle(clip)
        assertEquals(3_600L, reopened.takeRestorePosition())
        reopened.beforeRestoreSeek()
        reopened.onSeek()
        assertFalse("the restore's own seek does not count", reopened.save(0L, 6_000L, ended = false))
        reopened.onSeek()
        assertNull("after the person's seek, the player keeps its position", reopened.takeRestorePosition())
        assertTrue(reopened.save(1_000L, 6_000L, ended = false))
        assertEquals(1_000L, positions.positionFor(clip))
    }

    /** A removal stays in force after the conversation acknowledges it, while a page may still be releasing. */
    @Test
    fun removalOutlivesItsAcknowledgement() {
        val positions = VideoResumePositions()
        val clip = videoKey("message-a", 0)
        val open = positions.handle(clip).also { it.takeRestorePosition() }
        positions.forgetMessages(setOf("message-a"))
        positions.forgetMessages(emptySet())
        positions.forgetMessages(setOf("message-z"))
        assertFalse(open.save(2_000L, 6_000L, ended = false))
        assertNull(positions.positionFor(clip))

        val afterRetraction = positions.handle(clip).also { it.takeRestorePosition() }
        assertTrue(
            "a player opened after the removal was taken back records",
            afterRetraction.save(2_000L, 6_000L, ended = false),
        )
        assertEquals(2_000L, positions.positionFor(clip))
    }

    /** Rows deleted by another member or expired locally never reach the removal sets; the gone check covers them. */
    @Test
    fun goneMessagesAreRefusedAndDropped() {
        val positions = VideoResumePositions()
        val clip = videoKey("message-a", 0)
        positions.played(clip, 2_000L)
        val open = positions.handle(clip).also { it.takeRestorePosition()?.let(it::observe) }
        positions.isMessageGone = { it == "message-a" }
        assertFalse(open.save(3_000L, 6_000L, ended = false))
        assertNull(positions.positionFor(clip))
        assertEquals(0, positions.size)
    }

    /** While a message is removed, every player of it is refused, including late and fence-evicted ones. */
    @Test
    fun aCurrentlyRemovedMessageRefusesEveryPlayer() {
        val positions = VideoResumePositions(capacity = 2)
        val first = videoKey("message-a", 0)
        val beforeRemoval = positions.handle(first).also { it.takeRestorePosition() }
        positions.forgetMessages(setOf("message-a"))
        val afterRemoval = positions.handle(first).also { it.takeRestorePosition() }
        positions.forgetMessages(setOf("message-a", "message-b", "message-c"))
        assertFalse("its fence was evicted, but it is still removed", beforeRemoval.save(2_000L, 6_000L, false))
        assertFalse(afterRemoval.save(2_000L, 6_000L, ended = false))
        assertNull(positions.positionFor(first))
    }

    /** Positions are bounded, dropped with removed messages and never cross owner generations. */
    @Test
    fun positionsAreBoundedForgottenOnRemovalAndScopedToTheOwner() {
        val positions = VideoResumePositions(capacity = 2)
        val oldest = videoKey("message-a", 0)
        val middle = videoKey("message-b", 0)
        val newest = videoKey("message-c", 0)
        listOf(oldest, middle, newest).forEach { key ->
            positions.played(key, 1_000L)
        }
        assertEquals(2, positions.size)
        assertNull("the least recently used position is evicted", positions.positionFor(oldest))
        val openOnRemoval = positions.handle(middle).also { it.takeRestorePosition() }
        positions.forgetMessages(setOf("message-b"))
        assertNull(positions.positionFor(middle))
        assertFalse("a removed message's open player cannot record", openOnRemoval.save(2_000L, 6_000L, false))
        assertNull(positions.positionFor(middle))
        assertEquals(1_000L, positions.positionFor(newest))

        val state = ConversationMediaViewerSessionState(owner)
        state.videoPositions.played(newest, 1_000L)
        listOf(
            owner.copy(runtimeGeneration = 8),
            owner.copy(accountRef = "work"),
            owner.copy(conversationId = "group-b"),
        ).forEach { replacement ->
            assertNull(ConversationMediaViewerSessionState(replacement).videoPositions.positionFor(newest))
        }
    }

    /** Removal fences are bounded: once a removed id is no longer removed, its fence can be evicted. */
    @Test
    fun removalFencesStayBounded() {
        val positions = VideoResumePositions(capacity = 2)
        val first = videoKey("message-a", 0)
        val beforeRemoval = positions.handle(first).also { it.takeRestorePosition() }
        positions.forgetMessages(setOf("message-a"))
        positions.forgetMessages(setOf("message-b"))
        assertFalse("the fence still refuses after the removal ends", beforeRemoval.save(2_000L, 6_000L, false))
        positions.forgetMessages(setOf("message-c"))
        assertTrue("the oldest fence is evicted", beforeRemoval.save(2_000L, 6_000L, ended = false))
    }

    /** A player of [key] that became current, played and was released at [positionMs] of a six-second clip. */
    private fun VideoResumePositions.played(
        key: VideoAttachmentContentKey,
        positionMs: Long,
    ) = handle(key).run {
        takeRestorePosition()?.let(::observe)
        save(positionMs, 6_000L, ended = false)
    }

    private fun videoKey(
        messageId: String,
        attachmentIndex: Int,
        plaintextSha256: String = "bb".repeat(32),
    ) = videoAttachmentContentKey(messageId, attachmentIndex, reference(plaintextSha256 = plaintextSha256))

    /** Creates one logical video open at a selectable source epoch. */
    private fun request(
        messageId: String,
        attachmentIndex: Int,
        sourceEpoch: ULong = 1uL,
        plaintextSha256: String = "bb".repeat(32),
    ) = ConversationMediaViewerOpenRequest(
        messageIdHex = messageId,
        attachments =
            listOf(
                IndexedValue(attachmentIndex, reference(sourceEpoch = sourceEpoch, plaintextSha256 = plaintextSha256)),
            ),
        tappedAttachmentIndex = attachmentIndex,
        sender = "sender",
        recordedAt = 1uL,
        mine = false,
    )

    private fun reference(
        sourceEpoch: ULong = 1uL,
        mediaType: String = "video/mp4",
        fileName: String = "clip.mp4",
        plaintextSha256: String = "bb".repeat(32),
        version: EncryptedMediaVersionFfi = EncryptedMediaVersionFfi.V1,
    ) = attachmentReference(
        ciphertextSha256 = "aa".repeat(32),
        plaintextSha256 = plaintextSha256,
        nonceHex = "cc".repeat(12),
        fileName = fileName,
        mediaType = mediaType,
        version = version,
        sourceEpoch = sourceEpoch,
        dim = "1920x1080",
    )
}
