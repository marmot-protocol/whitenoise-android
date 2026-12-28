package dev.ipf.whitenoise.android.media.editor

import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Attachment mutations read only the inline bodies they check: adding one reads none of the draft's other
 * attachments, replacing or removing one reads that one, and reopening the draft still reads every body.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageDraftAttachmentBodyReadsTest {
    private val native = FileBackedDraftNative()
    private val sessions = EditorSessionStore(InMemoryEditorStrings())
    private val drafts =
        MessageDraftRepository(
            gateway = MarmotMessageDraftGateway { native.marmot },
            editorSessions = sessions,
            ioDispatcher = UnconfinedTestDispatcher(),
        )

    /** Appending ten photos one at a time reads no body, retains the held ones by id and keeps them all in order. */
    @Test
    fun appendingTenPhotosReadsNoAttachmentBodies() =
        runTest {
            val photos = (0 until PHOTOS).map(::photo)
            var last: MessageDraftMutationResult? = null
            photos.forEach { last = drafts.addAttachment(ACCOUNT, GROUP, it) }

            assertEquals(0, bodyReads())
            assertEquals(photos.map { it.id }, native.attachmentIds)
            val retained = photos.dropLast(1).map { MessageDraftAttachmentInputFfi.Retained(it.id) }
            assertEquals(retained + MessageDraftAttachmentInputFfi.Inline(photos.last()), native.savedInputs.last())
            val saved = (last as MessageDraftMutationResult.Success).draft!!.mediaAttachments
            assertTrue(saved.dropLast(1).none { it.hasInlineBody() })
            assertArrayEquals(photos.last().plaintext, saved.last().plaintext)
            assertReopensWithEveryBody(photos)
        }

    /** An append that loses a revision race retries once on the fresh draft, still reading no body. */
    @Test
    fun appendRetryAfterRevisionConflictReadsNoAttachmentBodies() =
        runTest {
            val photos = (0 until PHOTOS).map(::photo)
            photos.dropLast(1).forEach { drafts.addAttachment(ACCOUNT, GROUP, it) }
            native.calls.clear()
            native.conflictNextSave = true

            assertTrue(drafts.addAttachment(ACCOUNT, GROUP, photos.last()) is MessageDraftMutationResult.Success)

            assertEquals(2, native.calls.count { it == "saveMessageDraftInputsIfRevision" })
            assertEquals(0, bodyReads())
            assertReopensWithEveryBody(photos)
        }

    /** An id the draft already holds is refused as a duplicate without reading any body or adding a second copy. */
    @Test
    fun repeatedAppendIsADuplicateWithoutReadingBodies() =
        runTest {
            val photos = (0 until PHOTOS).map(::photo)
            photos.forEach { drafts.addAttachment(ACCOUNT, GROUP, it) }
            native.calls.clear()

            assertEquals(
                MessageDraftMutationResult.DuplicateAttachment,
                drafts.addAttachment(ACCOUNT, GROUP, photos[3]),
            )
            assertEquals(0, bodyReads())
            assertEquals(photos.map { it.id }, native.attachmentIds)
        }

    /** Replacing one of ten photos reads only that photo's body to check its digest, and keeps the order. */
    @Test
    fun replacingOneOfTenPhotosReadsOnlyThatBody() =
        runTest {
            val photos = (0 until PHOTOS).map(::photo)
            photos.forEach { drafts.addAttachment(ACCOUNT, GROUP, it) }
            native.calls.clear()
            val replacement = photos[3].copy(plaintext = byteArrayOf(99))

            val result =
                drafts.replaceAttachment(
                    ACCOUNT,
                    GROUP,
                    photos[3].id,
                    photos[3].editorDigest(),
                    replacement,
                    pendingSession(replacement),
                )

            assertTrue(result is MessageDraftMutationResult.Success)
            assertEquals(1, bodyReads())
            assertReopensWithEveryBody(photos.toMutableList().apply { this[3] = replacement })
        }

    /** A replace against a stale digest fails closed after reading only the target's body. */
    @Test
    fun staleReplaceReadsOnlyTheTargetBody() =
        runTest {
            val photos = (0 until PHOTOS).map(::photo)
            photos.forEach { drafts.addAttachment(ACCOUNT, GROUP, it) }
            native.calls.clear()
            val replacement = photos[3].copy(plaintext = byteArrayOf(99))

            val result =
                drafts.replaceAttachment(
                    ACCOUNT,
                    GROUP,
                    photos[3].id,
                    "stale",
                    replacement,
                    pendingSession(replacement),
                )

            assertEquals(MessageDraftMutationResult.StaleAttachment, result)
            assertEquals(1, bodyReads())
        }

    /** Removing one of ten photos reads that photo's body only when a digest is checked, and none otherwise. */
    @Test
    fun removingOneOfTenPhotosReadsAtMostThatBody() =
        runTest {
            val photos = (0 until PHOTOS).map(::photo)
            photos.forEach { drafts.addAttachment(ACCOUNT, GROUP, it) }
            native.calls.clear()

            val checked = drafts.removeAttachment(ACCOUNT, GROUP, photos[3].id, photos[3].editorDigest())
            assertTrue(checked is MessageDraftMutationResult.Success)
            assertEquals(1, bodyReads())

            native.calls.clear()
            val unchecked = drafts.removeAttachment(ACCOUNT, GROUP, photos[5].id)
            assertTrue(unchecked is MessageDraftMutationResult.Success)
            assertEquals(0, bodyReads())
            assertReopensWithEveryBody(photos - photos[3] - photos[5])
        }

    /** Reopening the draft, as the composer does, still reads every attachment with its body, in order. */
    private suspend fun assertReopensWithEveryBody(expected: List<MessageDraftAttachmentFfi>) {
        val reopened = drafts.draft(ACCOUNT, GROUP).getOrThrow()!!.mediaAttachments
        assertEquals(expected.map { it.id }, reopened.map { it.id })
        expected.zip(reopened).forEach { (want, got) -> assertArrayEquals(want.plaintext, got.plaintext) }
        assertFalse(reopened.any { !it.hasInlineBody() })
    }

    /** How many inline attachment bodies the native draft store has served. */
    private fun bodyReads(): Int = native.calls.count { it == "messageDraftAttachmentIfRevision" }

    /** A pending editor session for [replacement], as the photo editor records before it commits. */
    private fun pendingSession(replacement: MessageDraftAttachmentFfi) =
        EditorAttachmentSession(
            accountRef = ACCOUNT,
            groupIdHex = GROUP,
            attachmentId = replacement.id,
            attachmentDigest = replacement.editorDigest(),
            sourceLeaseId = "lease",
            qualityPreference = "standard",
            recipe = PhotoEditRecipe.Original,
            phase = EditorSessionPhase.Pending,
            updatedAtMs = 0L,
        )

    /** A small inline photo whose body identifies it. */
    private fun photo(index: Int) =
        MessageDraftAttachmentFfi(
            id = "photo-$index",
            fileName = "photo-$index.jpg",
            mediaType = "image/jpeg",
            plaintext = byteArrayOf(index.toByte(), 1, 2),
            dim = "4x3",
            thumbhash = null,
            durationSeconds = null,
            waveformSamples = emptyList(),
        )

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group"
        const val PHOTOS = 10
    }
}
