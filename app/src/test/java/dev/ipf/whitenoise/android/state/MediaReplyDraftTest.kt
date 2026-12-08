package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the production native seam without interpreting opaque revision internals in Android. */
class MediaReplyDraftTest {
    /** A refused voice queue restores the original composer using the exact inserted revision. */
    @Test
    fun rollbackRestoresThePreviousReplyOrClearsOnlyTheInsertedSlot() {
        val previous = content(" caption ", "older-target", listOf(descriptor()))
        for (original in listOf(null, previous)) {
            val staged = revision()
            var calls = 0
            val engine =
                nativeBoundary { method, args ->
                    calls++
                    assertEquals("account", args[0])
                    assertSame(staged, args[1])
                    if (original == null) {
                        assertEquals("clearMessageDraftIfRevision", method)
                    } else {
                        assertEquals("saveMessageDraftInputsIfRevision", method)
                        assertEquals(original.content, args[2])
                        assertEquals(original.replyToMessageIdHex, args[3])
                        assertEquals(listOf(MessageDraftAttachmentInputFfi.Retained("id")), args[4])
                    }
                    SelectedMessageDraftFfi(revision(), original)
                }

            engine.rollbackStagedMediaReply(
                "account",
                MediaReplyDraft(staged, original, original?.mediaAttachments?.map { it.id }.orEmpty()),
            )

            assertEquals(1, calls)
        }
    }

    /** Rolling back into a blank pre-existing draft explicitly removes every newly staged attachment. */
    @Test
    fun rollbackIntoBlankPreviousDraftExplicitlyRemovesNewlyStagedAttachments() {
        val original = revision()
        val stagedRevision = revision()
        val blankPrevious = content("   ")
        val stagedIds = mutableListOf<String>()
        var rollbackInputs: List<MessageDraftAttachmentInputFfi>? = null
        val engine =
            nativeBoundary { method, args ->
                when (method) {
                    "selectedMessageDraft" -> SelectedMessageDraftFfi(original, blankPrevious)
                    "saveMessageDraftIfRevision" -> {
                        val attachments = (args[4] as List<*>).map { it as MessageDraftAttachmentFfi }
                        stagedIds += attachments.map { it.id }
                        SelectedMessageDraftFfi(stagedRevision, null)
                    }
                    "saveMessageDraftInputsIfRevision" -> {
                        assertSame(stagedRevision, args[1])
                        assertEquals(blankPrevious.content, args[2])
                        assertEquals(blankPrevious.replyToMessageIdHex, args[3])
                        @Suppress("UNCHECKED_CAST")
                        rollbackInputs = args[4] as List<MessageDraftAttachmentInputFfi>
                        SelectedMessageDraftFfi(revision(), blankPrevious)
                    }
                    else -> error(method)
                }
            }

        val staged =
            requireNotNull(
                engine.stageMediaReply("account", "group", "poll-original", null, listOf(attachment(), attachment())),
            )
        assertEquals(2, stagedIds.size)
        assertEquals(stagedIds, staged.stagedAttachmentIds)

        engine.rollbackStagedMediaReply("account", staged)
        assertEquals(stagedIds.map { MessageDraftAttachmentInputFfi.Removed(it) }, rollbackInputs)
    }

    /** Rolling back into a populated draft retains previous attachments and removes only newly staged IDs. */
    @Test
    fun rollbackIntoPopulatedDraftRetainsPreviousAndRemovesOnlyNewlyStagedAttachments() {
        val previousWithExisting = content("caption", "older-target", listOf(descriptor()))
        var mixedInputs: List<MessageDraftAttachmentInputFfi>? = null
        val engine =
            nativeBoundary { method, args ->
                check(method == "saveMessageDraftInputsIfRevision")
                @Suppress("UNCHECKED_CAST")
                mixedInputs = args[4] as List<MessageDraftAttachmentInputFfi>
                SelectedMessageDraftFfi(revision(), previousWithExisting)
            }
        engine.rollbackStagedMediaReply(
            "account",
            MediaReplyDraft(revision(), previousWithExisting, listOf("id", "extra-staged")),
        )
        assertEquals(
            listOf(
                MessageDraftAttachmentInputFfi.Retained("id"),
                MessageDraftAttachmentInputFfi.Removed("extra-staged"),
            ),
            mixedInputs,
        )
    }

    /** Voice, file, video and image replies use the typed draft target, including an initially empty slot. */
    @Test
    fun missingDraftStagesExactTargetAndBytes() {
        for (mime in listOf("audio/mp4", "application/pdf", "video/mp4", "image/jpeg", "image/gif", "text/vcard")) {
            val original = revision()
            val staged = revision()
            val attachment = PendingAttachment(byteArrayOf(1, 2, 3), mime, "pick")
            val engine =
                nativeBoundary { method, args ->
                    when (method) {
                        "selectedMessageDraft" -> SelectedMessageDraftFfi(original, null)
                        "saveMessageDraftIfRevision" -> {
                            assertSame(original, args[1])
                            assertEquals("poll-original", args[3])
                            val bytes = (args[4] as List<*>).single() as MessageDraftAttachmentFfi
                            assertEquals(mime, bytes.mediaType)
                            assertTrue(bytes.plaintext.contentEquals(attachment.plaintextBytes))
                            SelectedMessageDraftFfi(staged, null)
                        }
                        else -> error(method)
                    }
                }
            val result = engine.stageMediaReply("account", "group", "poll-original", null, listOf(attachment))
            assertSame(staged, result?.revision)
        }
    }

    /** A draft holding a stored file is never a reply's slot, and no attachment body is read to find out. */
    @Test
    fun draftWithStoredFileIsPreserved() {
        val calls = mutableListOf<String>()
        val stored = descriptor().copy(fileBacked = true)
        val engine =
            nativeBoundary { method, _ ->
                calls += method
                check(method == "selectedMessageDraft")
                SelectedMessageDraftFfi(revision(), content("", attachments = listOf(stored)))
            }

        assertNull(engine.stageMediaReply("account", "group", "poll-original", null, listOf(attachment())))
        assertEquals(listOf("selectedMessageDraft"), calls)
    }

    /** A newer text draft or a different reply is never overwritten to manufacture an outbound slot. */
    @Test
    fun conflictingComposerDraftIsPreserved() {
        for (draft in listOf(content("new text"), content("", "new-target"))) {
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, _ ->
                    calls += method
                    check(method == "selectedMessageDraft")
                    SelectedMessageDraftFfi(revision(), draft)
                }
            assertNull(engine.stageMediaReply("account", "group", "poll-original", null, listOf(attachment())))
            assertEquals(listOf("selectedMessageDraft"), calls)
        }
    }

    /** An identically named replacement file cannot masquerade as the original selection. */
    @Test
    fun sameNameAndMimeWithDifferentBytesDoesNotOverwriteDraft() {
        val calls = mutableListOf<String>()
        val engine =
            nativeBoundary { method, _ ->
                calls += method
                when (method) {
                    "selectedMessageDraft" ->
                        SelectedMessageDraftFfi(revision(), content("", attachments = listOf(descriptor())))
                    "messageDraftAttachmentIfRevision" -> byteArrayOf(9)
                    else -> error(method)
                }
            }
        assertNull(engine.stageMediaReply("account", "group", "poll-original", null, listOf(attachment())))
        assertFalse(calls.contains("saveMessageDraftIfRevision"))
    }

    /** Matching bytes are read through the same revision used by the conditional reply write. */
    @Test
    fun matchingDraftKeepsNativeAttachmentIdentity() {
        val original = revision()
        val saved = revision()
        val engine =
            nativeBoundary { method, args ->
                when (method) {
                    "selectedMessageDraft" ->
                        SelectedMessageDraftFfi(original, content("caption", attachments = listOf(descriptor())))
                    "messageDraftAttachmentIfRevision" -> {
                        assertSame(original, args[1])
                        assertEquals("id", args[2])
                        byteArrayOf(1)
                    }
                    "saveMessageDraftIfRevision" -> {
                        assertSame(original, args[1])
                        assertEquals("poll-original", args[3])
                        assertEquals("id", ((args[4] as List<*>).single() as MessageDraftAttachmentFfi).id)
                        SelectedMessageDraftFfi(saved, null)
                    }
                    else -> error(method)
                }
            }
        val result = engine.stageMediaReply("account", "group", "poll-original", "caption", listOf(attachment()))
        assertSame(saved, result?.revision)
    }

    /** Composer whitespace follows outbound trimming without weakening the captured native revision. */
    @Test
    fun matchingDraftAllowsOutboundCaptionWhitespace() {
        for (rawCaption in listOf(" \n\t ", " \ncaption\t ")) {
            val original = revision()
            val saved = revision()
            val caption = rawCaption.trim().takeIf { it.isNotEmpty() }
            val engine =
                nativeBoundary { method, args ->
                    when (method) {
                        "selectedMessageDraft" ->
                            SelectedMessageDraftFfi(original, content(rawCaption, attachments = listOf(descriptor())))
                        "messageDraftAttachmentIfRevision" -> {
                            assertSame(original, args[1])
                            byteArrayOf(1)
                        }
                        "saveMessageDraftIfRevision" -> {
                            assertSame(original, args[1])
                            assertEquals(caption.orEmpty(), args[2])
                            assertEquals("poll-original", args[3])
                            assertEquals("id", ((args[4] as List<*>).single() as MessageDraftAttachmentFfi).id)
                            SelectedMessageDraftFfi(saved, null)
                        }
                        else -> error(method)
                    }
                }
            assertSame(
                saved,
                engine.stageMediaReply("account", "group", "poll-original", caption, listOf(attachment()))?.revision,
            )
        }
    }

    /** Matching media cannot authorize replacing a caption whose meaningful content changed. */
    @Test
    fun matchingAttachmentsPreserveDifferentCaption() {
        val engine =
            nativeBoundary { method, _ ->
                when (method) {
                    "selectedMessageDraft" ->
                        SelectedMessageDraftFfi(
                            revision(),
                            content(" newer caption ", attachments = listOf(descriptor())),
                        )
                    "messageDraftAttachmentIfRevision" -> byteArrayOf(1)
                    else -> error("Changed content must not be saved: $method")
                }
            }
        assertNull(engine.stageMediaReply("account", "group", "poll-original", "caption", listOf(attachment())))
    }

    /** A document picked before a photo keeps both native identities when the visual is sent first. */
    @Test
    fun reorderedAttachmentsKeepTheirNativeIds() {
        val document = PendingAttachment(byteArrayOf(2), "text/plain", "proof.txt")
        val image = attachment().copy(dim = "256x256", thumbhash = "image-hash")
        assertAttachmentAdmission(
            listOf("document" to document, "image" to image),
            listOf(image, document),
            listOf("image", "document"),
        )
    }

    /** Identical files remain distinct occurrences; one selected identity cannot satisfy two picks. */
    @Test
    fun duplicateBytesConsumeDistinctNativeAttachments() {
        val first = attachment()
        val second = first.copy(plaintextBytes = byteArrayOf(2))
        assertAttachmentAdmission(
            listOf("first" to first, "second" to first),
            listOf(first, first),
            listOf("first", "second"),
        )
        assertAttachmentAdmission(listOf("first" to first, "second" to second), listOf(first, first), null)
        assertAttachmentAdmission(listOf("same-id" to first, "same-id" to first), listOf(first, first), null)
    }

    /** Reordering cannot hide changed bytes, edited metadata, or extra/missing native selections. */
    @Test
    fun reorderedDraftPreservesChangedOrForeignAttachments() {
        val document = PendingAttachment(byteArrayOf(2), "text/plain", "proof.txt")
        val image = attachment().copy(dim = "256x256", thumbhash = "image-hash")
        val selected = listOf("document" to document, "image" to image)
        val changedImages =
            listOf(
                image.copy(plaintextBytes = byteArrayOf(9)),
                image.copy(fileName = "replacement"),
                image.copy(mediaType = "image/png"),
                image.copy(dim = "128x128"),
                image.copy(thumbhash = "edited-hash"),
            )
        for (changed in changedImages) assertAttachmentAdmission(selected, listOf(changed, document), null)
        assertAttachmentAdmission(selected, listOf(image), null)
        assertAttachmentAdmission(selected, listOf(image, document, document), null)
    }

    /** A later reply selection is not consulted after upload; native receives the captured revision and token. */
    @Test
    fun mediaPublishUsesCapturedRevisionWithoutRereadingComposer() =
        runTest {
            val captured = revision()
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, args ->
                    calls += method
                    when (method) {
                        "localSendStatus" -> null
                        "sendMessageDraftWithClientToken" -> {
                            assertSame(captured, args[1])
                            assertEquals("same-token", args[3])
                            LocalSendAcceptanceFfi("same-token", "sent")
                        }
                        else -> error("Newer draft must not be read or sent: $method")
                    }
                }
            engine.sendComposerMedia("account", "group", emptyList(), null, "same-token", captured)
            assertEquals(1, calls.count { it == "sendMessageDraftWithClientToken" })
            assertFalse(calls.contains("selectedMessageDraft"))
        }

    /** A changed revision is rejected without trying an unkeyed or draftless send. */
    @Test
    fun staleRevisionDoesNotFallBack() =
        runTest {
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, _ ->
                    calls += method
                    when (method) {
                        "localSendStatus" -> null
                        "sendMessageDraftWithClientToken" -> error("revision changed")
                        else -> error("Unexpected fallback: $method")
                    }
                }
            assertTrue(
                runCatching {
                    engine.sendComposerMedia("account", "group", emptyList(), null, "token", revision())
                }.isFailure,
            )
            assertFalse(calls.contains("sendMediaAttachments"))
            assertFalse(calls.contains("selectedMessageDraft"))
        }

    /**
     * A captured reply whose revision a later draft edit moved is staged again into the now empty draft and admitted
     * under that revision, so its Retry no longer fails forever on the stale one (#4902).
     */
    @Test
    fun aReplyWhoseDraftMovedIsStagedAgainAndSent() =
        runTest {
            val captured = revision()
            val restaged = revision()
            val engine = ReplyEngine.scripted(captured, selected = SelectedMessageDraftFfi(revision(), null), restaged)
            val retained = capturedReply(captured)

            engine.admitCapturedMediaReply("account", "group", emptyList(), retained, "token")

            assertEquals(listOf(restaged), engine.admitted)
            assertEquals("an admitted reply is not rolled back", emptyList<MessageDraftRevisionFfi>(), engine.cleared)
        }

    /**
     * A restaged reply MDK still refuses is taken back out of the draft the user had cleared, under its own revision,
     * and the refusal reaches the Retry (#4902).
     */
    @Test
    fun aRestagedReplyMdkRefusesLeavesTheDraftAsItWas() =
        runTest {
            val captured = revision()
            val restaged = revision()
            val engine = ReplyEngine.scripted(captured, selected = SelectedMessageDraftFfi(revision(), null), restaged)
            val refusal = MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 3uL, currentEpoch = 4uL)
            engine.refuseRestaged = refusal

            val failure =
                runCatching {
                    engine.admitCapturedMediaReply("account", "group", emptyList(), capturedReply(captured), "token")
                }.exceptionOrNull()

            assertSame(refusal, failure)
            assertEquals(listOf(restaged), engine.cleared)
        }

    /**
     * A captured reply whose draft now holds other text is not staged over it: the Retry fails with the draft-changed
     * notice instead of the same stale refusal, and nothing is sent or saved (#4902).
     */
    @Test
    fun aReplyWhoseDraftNowHoldsOtherTextAsksTheUserFirst() =
        runTest {
            val captured = revision()
            val typed = SelectedMessageDraftFfi(revision(), content("typed since"))
            val engine = ReplyEngine.scripted(captured, selected = typed, restaged = revision())

            val failure =
                runCatching {
                    engine.admitCapturedMediaReply("account", "group", emptyList(), capturedReply(captured), "token")
                }.exceptionOrNull()

            assertTrue("$failure", failure is MediaReplyDraftChangedException)
            assertEquals(R.string.media_reply_draft_conflict, sendFailureMessageRes(checkNotNull(failure)))
            assertEquals(emptyList<MessageDraftRevisionFfi>(), engine.admitted)
            assertFalse("the newer draft is not saved over", engine.saved)
        }

    /** A voice reply captured under [revision], as the composer retains it for Retry. */
    private fun capturedReply(revision: MessageDraftRevisionFfi) =
        RetainedMediaUpload(
            attachments = listOf(PendingAttachment(byteArrayOf(1, 2), "audio/mp4", "voice.m4a")),
            caption = null,
            replyTarget = "e1".repeat(32),
            replyRevision = revision,
        )

    /** Exercises the real admission seam with native staging order independent of outbound order. */
    private fun assertAttachmentAdmission(
        nativeAttachments: List<Pair<String, PendingAttachment>>,
        outgoing: List<PendingAttachment>,
        expectedIds: List<String>?,
    ) {
        val original = revision()
        val saved = revision()
        var submitted: List<MessageDraftAttachmentFfi>? = null
        val engine =
            nativeBoundary { method, args ->
                when (method) {
                    "selectedMessageDraft" ->
                        SelectedMessageDraftFfi(
                            original,
                            content(
                                "caption",
                                attachments = nativeAttachments.map { (id, pick) -> descriptor(id, pick) },
                            ),
                        )
                    "messageDraftAttachmentIfRevision" -> {
                        assertSame(original, args[1])
                        nativeAttachments.single { it.first == args[2] }.second.plaintextBytes
                    }
                    "saveMessageDraftIfRevision" -> {
                        assertSame(original, args[1])
                        assertEquals("caption", args[2])
                        assertEquals("poll-original", args[3])
                        submitted = (args[4] as List<*>).map { it as MessageDraftAttachmentFfi }
                        SelectedMessageDraftFfi(saved, null)
                    }
                    else -> error(method)
                }
            }
        val actual = engine.stageMediaReply("account", "group", "poll-original", "caption", outgoing)?.revision
        assertSame(if (expectedIds == null) null else saved, actual)
        assertEquals(expectedIds, submitted?.map { it.id })
        submitted?.zip(outgoing)?.forEach { (native, pick) ->
            assertTrue(native.plaintext.contentEquals(pick.plaintextBytes))
            assertEquals(pick.fileName, native.fileName)
            assertEquals(pick.mediaType, native.mediaType)
            assertEquals(pick.dim, native.dim)
            assertEquals(pick.thumbhash, native.thumbhash)
        }
    }

    /** A selected file fixture uses its opaque native attachment identity and exact stored metadata. */
    private fun descriptor(
        id: String = "id",
        pick: PendingAttachment = attachment(),
    ) = SelectedMessageDraftAttachmentFfi(
        id,
        pick.fileName,
        pick.mediaType,
        pick.plaintextBytes.size.toULong(),
        pick.dim,
        pick.thumbhash,
        null,
        emptyList(),
    )

    /** Minimal staged plaintext whose identity is compared using the selected revision. */
    private fun attachment() = PendingAttachment(byteArrayOf(1), "image/jpeg", "pick")

    /** Builds descriptor-only composer state without a native runtime. */
    private fun content(
        text: String,
        reply: String? = null,
        attachments: List<SelectedMessageDraftAttachmentFfi> = emptyList(),
    ) = SelectedMessageDraftContentFfi("group", text, reply, attachments, 1L, 1L)

    /** Allocates an opaque token without invoking the native constructor. */
    private fun revision(): MessageDraftRevisionFfi {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, MessageDraftRevisionFfi::class.java)
            as MessageDraftRevisionFfi
    }
}

/**
 * A native engine scripted through real overrides, which can throw MarmotKit's checked draft conflict; a proxy would
 * wrap it. The captured revision is always refused as moved.
 */
private class ReplyEngine private constructor() : Marmot(NoPointer) {
    private lateinit var captured: MessageDraftRevisionFfi
    private lateinit var selected: SelectedMessageDraftFfi
    private lateinit var restaged: MessageDraftRevisionFfi
    lateinit var admitted: MutableList<MessageDraftRevisionFfi>
    lateinit var cleared: MutableList<MessageDraftRevisionFfi>
    var saved = false

    /** A refusal MDK gives the restaged reply's admission, when set. */
    var refuseRestaged: MarmotKitException? = null

    /** Reports no prior native ownership, so admission is attempted. */
    override fun localSendStatus(
        accountRef: String,
        groupIdHex: String,
        clientToken: String,
    ): LocalSendStatusFfi? = null

    /** The draft as it is now selected. */
    override fun selectedMessageDraft(
        accountRef: String,
        groupIdHex: String,
    ): SelectedMessageDraftFfi = selected

    /** Records the reply staged again and returns its new revision. */
    override fun saveMessageDraftIfRevision(
        accountRef: String,
        revision: MessageDraftRevisionFfi,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ): SelectedMessageDraftFfi {
        saved = true
        return SelectedMessageDraftFfi(restaged, null)
    }

    /** Refuses the captured revision as moved and admits any other. */
    override suspend fun sendMessageDraftWithClientToken(
        accountRef: String,
        revision: MessageDraftRevisionFfi,
        attachments: List<MediaAttachmentReferenceFfi>,
        clientToken: String,
    ): LocalSendAcceptanceFfi {
        if (revision === captured) throw MarmotKitException.MessageDraftRevisionConflict()
        refuseRestaged?.let { throw it }
        admitted += revision
        return LocalSendAcceptanceFfi(clientToken, "sent")
    }

    /** Records a revision-guarded clear, as a rollback of the restaged reply makes. */
    override fun clearMessageDraftIfRevision(
        accountRef: String,
        revision: MessageDraftRevisionFfi,
    ): SelectedMessageDraftFfi {
        cleared += revision
        return SelectedMessageDraftFfi(revision, null)
    }

    companion object {
        /** Builds the engine without running the UniFFI constructor, then scripts it. */
        fun scripted(
            captured: MessageDraftRevisionFfi,
            selected: SelectedMessageDraftFfi,
            restaged: MessageDraftRevisionFfi,
        ): ReplyEngine {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val engine =
                unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, ReplyEngine::class.java)
                    as ReplyEngine
            return engine.apply {
                this.captured = captured
                this.selected = selected
                this.restaged = restaged
                this.admitted = mutableListOf()
                this.cleared = mutableListOf()
            }
        }
    }
}
