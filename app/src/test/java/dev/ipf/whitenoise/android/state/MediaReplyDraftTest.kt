package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi.Removed
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi.Retained
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the production native seam without interpreting opaque revision internals in Android. */
class MediaReplyDraftTest {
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
                        assertEquals(listOf(Retained("id")), args[4])
                    }
                    SelectedMessageDraftFfi(revision(), original)
                }
            val ids = original?.mediaAttachments?.map { it.id }.orEmpty()
            engine.rollbackStagedMediaReply("account", MediaReplyDraft(staged, original, ids))
            assertEquals(1, calls)
        }
    }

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
                        stagedIds += (args[4] as List<*>).map { (it as MessageDraftAttachmentFfi).id }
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
        val staged = requireNotNull(engine.stagePollReply(attachments = listOf(attachment(), attachment())))
        assertEquals(2, stagedIds.size)
        assertEquals(stagedIds, staged.stagedAttachmentIds)
        engine.rollbackStagedMediaReply("account", staged)
        assertEquals(stagedIds.map(::Removed), rollbackInputs)
    }

    @Test
    fun rollbackIntoPopulatedDraftRetainsPreviousAndRemovesOnlyNewlyStagedAttachments() {
        val previous = content("caption", "older-target", listOf(descriptor()))
        var mixedInputs: List<MessageDraftAttachmentInputFfi>? = null
        val engine =
            nativeBoundary { method, args ->
                check(method == "saveMessageDraftInputsIfRevision")
                @Suppress("UNCHECKED_CAST")
                mixedInputs = args[4] as List<MessageDraftAttachmentInputFfi>
                SelectedMessageDraftFfi(revision(), previous)
            }
        engine.rollbackStagedMediaReply("account", MediaReplyDraft(revision(), previous, listOf("id", "extra-staged")))
        assertEquals(listOf(Retained("id"), Removed("extra-staged")), mixedInputs)
    }

    @Test
    fun missingDraftStagesExactTargetAndBytes() {
        for (mime in listOf("audio/mp4", "application/pdf", "video/mp4", "image/jpeg", "image/gif", "text/vcard")) {
            val original = revision()
            val staged = revision()
            val pick = PendingAttachment(byteArrayOf(1, 2, 3), mime, "pick")
            val engine =
                selectedDraftBoundary(original, draft = null, onSave = { args ->
                    assertSame(original, args[1])
                    assertEquals("poll-original", args[3])
                    val bytes = (args[4] as List<*>).single() as MessageDraftAttachmentFfi
                    assertEquals(mime, bytes.mediaType)
                    assertTrue(bytes.plaintext.contentEquals(pick.plaintextBytes))
                    SelectedMessageDraftFfi(staged, null)
                })
            assertSame(staged, engine.stagePollReply(attachments = listOf(pick))?.revision)
        }
    }

    @Test
    fun draftWithStoredFileIsPreserved() {
        assertDraftPreservedWithoutRead(content("", attachments = listOf(descriptor().copy(fileBacked = true))))
    }

    @Test
    fun conflictingComposerDraftIsPreserved() {
        listOf(content("new text"), content("", "new-target")).forEach(::assertDraftPreservedWithoutRead)
    }

    @Test
    fun sameNameAndMimeWithDifferentBytesDoesNotOverwriteDraft() {
        val calls = mutableListOf<String>()
        val engine =
            selectedDraftBoundary(
                revision(),
                content("", attachments = listOf(descriptor())),
                calls,
                onReadAttachment = { byteArrayOf(9) },
            )
        assertNull(engine.stagePollReply())
        assertFalse(calls.contains("saveMessageDraftIfRevision"))
    }

    @Test
    fun matchingDraftKeepsNativeAttachmentIdentity() {
        assertMatchingDraftSaves(rawCaption = "caption", expectedCaption = "caption", checkReadId = true)
    }

    @Test
    fun matchingDraftAllowsOutboundCaptionWhitespace() {
        for (rawCaption in listOf(" \n\t ", " \ncaption\t ")) {
            assertMatchingDraftSaves(rawCaption, rawCaption.trim().takeIf { it.isNotEmpty() }, checkReadId = false)
        }
    }

    @Test
    fun matchingAttachmentsPreserveDifferentCaption() {
        val engine =
            selectedDraftBoundary(
                original = revision(),
                draft = content(" newer caption ", attachments = listOf(descriptor())),
                onReadAttachment = { byteArrayOf(1) },
                onSave = { error("Changed content must not be saved: saveMessageDraftIfRevision") },
            )
        assertNull(engine.stagePollReply(caption = "caption"))
    }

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

    @Test
    fun mediaPublishUsesCapturedRevisionWithoutRereadingComposer() =
        runTest {
            val captured = revision()
            val calls = mutableListOf<String>()
            val engine =
                draftTokenBoundary(captured, "same-token", "sent", calls, "Newer draft must not be read or sent")
            engine.sendComposerMedia("account", "group", emptyList(), null, "same-token", captured)
            assertEquals(1, calls.count { it == "sendMessageDraftWithClientToken" })
            assertFalse(calls.contains("selectedMessageDraft"))
        }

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
            val failed =
                runCatching { engine.sendComposerMedia("account", "group", emptyList(), null, "token", revision()) }
            assertTrue(failed.isFailure)
            assertFalse(calls.contains("sendMediaAttachments"))
            assertFalse(calls.contains("selectedMessageDraft"))
        }

    @Test
    fun draftlessMediaReplyAdmitsWithoutReadingOrConsumingComposerDraft() =
        runTest {
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, args ->
                    calls += method
                    when (method) {
                        "localSendStatus" -> null
                        "sendPreparedMediaReplyWithClientToken" -> {
                            assertEquals(listOf("account", "group", "target"), args.take(3))
                            assertEquals("caption", args[4])
                            assertEquals("token", args[5])
                            assertNull("draftless reply must consume no draft", args[6])
                            LocalSendAcceptanceFfi("token", "reply")
                        }
                        else -> error("Draftless reply must not call: $method")
                    }
                }
            val retained = RetainedMediaUpload(listOf(attachment()), "caption", replyTarget = "target")
            assertTrue(retained.admitsPreparedReply)
            assertTrue(retained.uploadsBeforeAdmission)
            assertPublishedRetained(engine, retained, calls, "sendPreparedMediaReplyWithClientToken")
            assertTrue(calls.none { it.contains("Draft", ignoreCase = true) })
        }

    /**
     * A composer-shelf photo or file reply admits via sendPreparedMediaReplyWithClientToken with its captured draft
     * revision as consumingDraft, so MDK consumes the draft only while unchanged and still admits Retry after draft
     * edits (#4902).
     */
    @Test
    fun shelfMediaReplyAdmitsThroughPreparedReplyWithCapturedDraft() =
        runTest {
            val captured = revision()
            val calls = mutableListOf<String>()
            val engine =
                nativeBoundary { method, args ->
                    calls += method
                    when (method) {
                        "localSendStatus" -> null
                        "sendPreparedMediaReplyWithClientToken" -> {
                            assertEquals("account", args[0])
                            assertEquals("group", args[1])
                            assertEquals("target", args[2])
                            assertEquals("caption", args[4])
                            assertEquals("token", args[5])
                            assertSame(captured, args[6])
                            LocalSendAcceptanceFfi("token", "reply")
                        }
                        else -> error("Shelf reply must not call: $method")
                    }
                }
            val retained = RetainedMediaUpload(listOf(attachment()), "caption", "target", captured)
            assertTrue(retained.admitsPreparedReply)
            assertTrue(retained.uploadsBeforeAdmission)
            val admission = DraftFilesAdmission(consuming = null, token = "token")
            val summary = engine.publishRetainedMedia("account", "group", emptyList(), retained, admission)
            assertEquals(listOf("reply"), summary.messageIds)
            assertEquals(1, calls.count { it == "sendPreparedMediaReplyWithClientToken" })
            assertFalse(calls.contains("sendMessageDraftWithClientToken"))
        }

    private suspend fun assertPublishedRetained(
        engine: MarmotInterface,
        retained: RetainedMediaUpload,
        calls: List<String>,
        expectedMethod: String,
    ) {
        val admission = DraftFilesAdmission(consuming = null, token = "token")
        val summary = engine.publishRetainedMedia("account", "group", emptyList(), retained, admission)
        assertEquals(listOf("reply"), summary.messageIds)
        assertEquals(1, calls.count { it == expectedMethod })
    }

    private fun assertMatchingDraftSaves(
        rawCaption: String,
        expectedCaption: String?,
        checkReadId: Boolean,
    ) {
        val original = revision()
        val saved = revision()
        val engine =
            selectedDraftBoundary(
                original = original,
                draft = content(rawCaption, attachments = listOf(descriptor())),
                onReadAttachment = { args ->
                    assertSame(original, args[1])
                    if (checkReadId) assertEquals("id", args[2])
                    byteArrayOf(1)
                },
                onSave = { args ->
                    assertSame(original, args[1])
                    assertEquals(expectedCaption.orEmpty(), args[2])
                    assertEquals("poll-original", args[3])
                    assertEquals("id", ((args[4] as List<*>).single() as MessageDraftAttachmentFfi).id)
                    SelectedMessageDraftFfi(saved, null)
                },
            )
        assertSame(saved, engine.stagePollReply(caption = expectedCaption)?.revision)
    }

    private fun selectedDraftBoundary(
        original: MessageDraftRevisionFfi,
        draft: SelectedMessageDraftContentFfi?,
        calls: MutableList<String>? = null,
        onReadAttachment: (Array<out Any?>) -> ByteArray = { error("unexpected messageDraftAttachmentIfRevision") },
        onSave: (Array<out Any?>) -> SelectedMessageDraftFfi = { error("unexpected saveMessageDraftIfRevision") },
    ) = nativeBoundary { method, args ->
        calls?.add(method)
        when (method) {
            "selectedMessageDraft" -> SelectedMessageDraftFfi(original, draft)
            "messageDraftAttachmentIfRevision" -> onReadAttachment(args)
            "saveMessageDraftIfRevision" -> onSave(args)
            else -> error(method)
        }
    }

    private fun draftTokenBoundary(
        captured: MessageDraftRevisionFfi,
        token: String,
        messageId: String,
        calls: MutableList<String>,
        unexpectedPrefix: String,
    ) = nativeBoundary { method, args ->
        calls += method
        when (method) {
            "localSendStatus" -> null
            "sendMessageDraftWithClientToken" -> {
                assertSame(captured, args[1])
                assertEquals(token, args[3])
                LocalSendAcceptanceFfi(token, messageId)
            }
            else -> error("$unexpectedPrefix: $method")
        }
    }

    private fun assertDraftPreservedWithoutRead(draft: SelectedMessageDraftContentFfi) {
        val calls = mutableListOf<String>()
        assertNull(selectedDraftBoundary(revision(), draft, calls = calls).stagePollReply())
        assertEquals(listOf("selectedMessageDraft"), calls)
    }

    private fun MarmotInterface.stagePollReply(
        caption: String? = null,
        attachments: List<PendingAttachment> = listOf(attachment()),
    ) = stageMediaReply("account", "group", "poll-original", caption, attachments)

    private fun assertAttachmentAdmission(
        nativeAttachments: List<Pair<String, PendingAttachment>>,
        outgoing: List<PendingAttachment>,
        expectedIds: List<String>?,
    ) {
        val original = revision()
        val saved = revision()
        var submitted: List<MessageDraftAttachmentFfi>? = null
        val engine =
            selectedDraftBoundary(
                original = original,
                draft = content("caption", attachments = nativeAttachments.map { (id, p) -> descriptor(id, p) }),
                onReadAttachment = { args ->
                    assertSame(original, args[1])
                    nativeAttachments.single { it.first == args[2] }.second.plaintextBytes
                },
                onSave = { args ->
                    assertSame(original, args[1])
                    assertEquals("caption", args[2])
                    assertEquals("poll-original", args[3])
                    submitted = (args[4] as List<*>).map { it as MessageDraftAttachmentFfi }
                    SelectedMessageDraftFfi(saved, null)
                },
            )
        val actual = engine.stagePollReply(caption = "caption", attachments = outgoing)?.revision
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

    private fun descriptor(
        id: String = "id",
        p: PendingAttachment = attachment(),
    ): SelectedMessageDraftAttachmentFfi {
        val n = p.plaintextBytes.size.toULong()
        return SelectedMessageDraftAttachmentFfi(id, p.fileName, p.mediaType, n, p.dim, p.thumbhash, null, emptyList())
    }

    private fun attachment() = PendingAttachment(byteArrayOf(1), "image/jpeg", "pick")

    private fun content(
        text: String,
        reply: String? = null,
        attachments: List<SelectedMessageDraftAttachmentFfi> = emptyList(),
    ) = SelectedMessageDraftContentFfi("group", text, reply, attachments, 1L, 1L)

    private fun revision(): MessageDraftRevisionFfi = allocateMediaSendNativeStub()
}
