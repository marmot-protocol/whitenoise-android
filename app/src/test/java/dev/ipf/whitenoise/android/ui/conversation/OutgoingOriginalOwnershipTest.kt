package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.net.Uri
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.conversation.media.PendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.createImageCaptureFile
import dev.ipf.whitenoise.android.ui.conversation.media.fileProviderUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/** Who owns a camera or pasted original, and a prepared body, across accepting, refusing and restarting a send. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OutgoingOriginalOwnershipTest {
    /** A paste whose preparation failed stays queued when the process stopped before the first upload. */
    @Test
    fun aRestartKeepsAPasteMissingFromTheNativeDraft() =
        earlyPhotoConversation { fixture ->
            val context = fixture.state.appContext
            val paste = fixture.pasted("paste_5.png")
            val other = fixture.pasted("paste_6.png", width = PICKED_WIDTH + 2)
            val slots =
                listOf(paste, other).mapIndexed { index, file ->
                    PendingMediaSlot("slot-$index", fileProviderUri(context, file))
                }
            val request =
                CollectionSendRequest(
                    slots,
                    emptyList(),
                    null,
                    preparedImages = emptyMap(),
                )
            val plan =
                planCollectionOperation(context, fixture.account, fixture.group, request, System.currentTimeMillis())
            val owned = ownCollectionDraftSources(context, plan, request) { _, _ -> false }
            assertFalse(owned.sentEarly)
            assertTrue(fixture.draftRows.isEmpty())
            assertTrue(AttachmentCollectionJournal(context.noBackupFilesDir).write(owned))
            context.cacheDir.deleteRecursively()

            fixture.state.restoreCollectionOperations(
                fixture.account,
                fixture.group,
                readable = { uri -> canReadCollectionUri(context, uri) },
            )
            awaitAttachmentCollectionJournal()

            assertTrue("the paste remains readable", paste.isFile)
            assertTrue("the second paste remains readable", other.isFile)
            val restored = requireNotNull(fixture.operation) { "the send remains queued" }
            assertTrue(restored.paused)
            assertTrue(restored.unrecoverableItemIds.isEmpty())
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals(
                listOf("upload ${PICKED_WIDTH + 1}x30, ${PICKED_WIDTH + 2}x30"),
                fixture.events.filter { it.startsWith("upload ") },
            )
        }

    /** A later message still arrives with its edits after the first was accepted and the cache cleared. */
    @Test
    fun preparedLaterMessagesSurviveAClearedCache() =
        earlyPhotoConversation { fixture ->
            val context = fixture.state.appContext
            val shelf = File(context.cacheDir, "composer_paste/native_drafts").apply { mkdirs() }
            val slots =
                List(PHOTOS) { index ->
                    val file = File(shelf, "shelf-$index.png").apply { writeBytes(png(PICKED_WIDTH + index)) }
                    PendingMediaSlot("slot-$index", Uri.fromFile(file))
                }
            val edited =
                slots.withIndex().associate { (index, slot) ->
                    val width = EDITED_WIDTH + index
                    slot.id to PendingAttachment(png(width), "image/png", "edited.png", dim = "${width}x30")
                }
            val request = CollectionSendRequest(slots, emptyList(), null, preparedImages = edited)
            val plan =
                planCollectionOperation(context, fixture.account, fixture.group, request, System.currentTimeMillis())
            val owned =
                withSharedPlaintextWrite(captureSharedPlaintextWrite(fixture.account)) {
                    ownCollectionDraftSources(context, plan, request) { _, _ -> false }
                }
            assertEquals(2, owned.chunks.size)
            val accepted =
                owned.withChunkState(
                    owned.chunks.first().id,
                    CollectionChunkState.ACCEPTED,
                    CollectionItemState.PUBLISHED,
                    System.currentTimeMillis(),
                )
            assertTrue(AttachmentCollectionJournal(context.noBackupFilesDir).write(accepted))
            context.cacheDir.deleteRecursively()

            fixture.state.restoreCollectionOperations(
                fixture.account,
                fixture.group,
                readable = { uri -> canReadCollectionUri(context, uri) },
            )
            val restored = requireNotNull(fixture.operation) { "the send is kept" }
            assertEquals(emptySet<String>(), restored.unrecoverableItemIds)

            fixture.sender.resumeCollection(restored.id)
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals("upload ${EDITED_WIDTH + PHOTOS - 1}x30", fixture.events.first())
        }

    /** An accepted send that could not copy its camera and pasted photos in time keeps both originals. */
    @Test
    fun anAcceptedSendKeepsOriginalsItCouldNotCopy() =
        earlyPhotoConversation(providerReadTimeoutMs = 0L) { fixture ->
            val context = fixture.state.appContext
            val capture = requireNotNull(createImageCaptureFile(context)).apply { writeBytes(png(PICKED_WIDTH)) }
            val paste = fixture.pasted("paste_1.png")
            val cameras = PendingCameraCaptureFiles()
            cameras.hold(capture, fileProviderUri(context, capture), "composer")
            val slots =
                listOf(capture, paste).mapIndexed { index, file ->
                    PendingMediaSlot("slot-$index", fileProviderUri(context, file))
                }
            val composer = fixture.composerWith(slots, cameras)

            composer.sendWithCaption("holiday", { fixture.events += "accepted $it" }, keepPdfMetadata = emptySet())
            awaitUntil("the send accepted") {
                "accepted true" in fixture.events && composer.pendingMediaSlots.isEmpty()
            }
            awaitAttachmentCollectionJournal()

            assertTrue("the camera photo is still readable", capture.isFile)
            assertTrue("the pasted photo is still readable", paste.isFile)
            val journal = AttachmentCollectionJournal(context.noBackupFilesDir)
            assertEquals(setOf(capture.name, paste.name), journal.originalNames())
        }

    /** A send refused after its journal write leaves the pasted original on the shelf. */
    @Test
    fun aRefusedSendKeepsTheShelfOriginal() =
        earlyPhotoConversation(providerReadTimeoutMs = 0L) { fixture ->
            val context = fixture.state.appContext
            val paste = fixture.pasted("paste_2.png")
            val slot = PendingMediaSlot("slot-0", fileProviderUri(context, paste))

            fixture.sender.sendStagedAttachments(
                imageSlots = listOf(slot),
                documentUris = emptyList(),
                caption = "",
                preparedImageAttachments = emptyMap(),
                unpreparedPhotos = mapOf(slot.id to "image/png"),
                admission = StagedSendAdmission(canQueue = { fixture.operation == null }),
                onAccepted = { fixture.events += "accepted" },
                onRejected = { fixture.events += "rejected" },
            )
            awaitUntil("the send refused") { "rejected" in fixture.events }
            awaitAttachmentCollectionJournal()

            assertTrue(paste.isFile)
        }

    /** Once the send owns its copies, the pasted and camera originals go while the chat stays open. */
    @Test
    fun aCompletedSendReleasesTheOriginalsItCopied() =
        earlyPhotoConversation { fixture ->
            val context = fixture.state.appContext
            val capture = requireNotNull(createImageCaptureFile(context)).apply { writeBytes(png(PICKED_WIDTH)) }
            val paste = fixture.pasted("paste_3.png")
            val cameras = PendingCameraCaptureFiles()
            cameras.hold(capture, fileProviderUri(context, capture), "composer")
            val slots =
                listOf(capture, paste).mapIndexed { index, file ->
                    PendingMediaSlot("slot-$index", fileProviderUri(context, file))
                }
            val composer = fixture.composerWith(slots, cameras)

            composer.sendWithCaption("holiday", { fixture.events += "accepted $it" }, keepPdfMetadata = emptySet())
            awaitUntil("operation finished") { fixture.hasEnded && !paste.exists() && !capture.exists() }

            assertFalse(paste.exists())
            assertFalse(capture.exists())
            assertTrue("the private copies are deleted", fixture.copies.isEmpty())
            assertTrue(composer.pendingMediaSlots.isEmpty())
        }

    /** A single prepared photo goes as one message, and its originals still go while the chat stays open. */
    @Test
    fun aDirectSendReleasesItsOriginalWhileTheChatStaysOpen() =
        earlyPhotoConversation { fixture ->
            val context = fixture.state.appContext
            val capture = requireNotNull(createImageCaptureFile(context)).apply { writeBytes(png(PICKED_WIDTH)) }
            val paste = fixture.pasted("paste_4.png")
            val cameras = PendingCameraCaptureFiles()
            cameras.hold(capture, fileProviderUri(context, capture), "composer")
            listOf(capture, paste).forEachIndexed { index, file ->
                val slot = PendingMediaSlot("direct-$index", fileProviderUri(context, file))
                val composer = fixture.composerWith(listOf(slot), cameras)
                awaitUntil("photo prepared") { slot.id in composer.mediaDraftState.preparedAttachments() }

                composer.sendWithCaption("", { fixture.events += "accepted $it" }, keepPdfMetadata = emptySet())
                awaitUntil("original released") { !file.exists() }

                assertTrue(composer.pendingMediaSlots.isEmpty())
                assertTrue("no collection ran", fixture.operation == null && fixture.copies.isEmpty())
            }
        }

    /** A pasted picture named [name] in the durable paste folder. */
    private fun EarlyPhotoFixture.pasted(
        name: String,
        width: Int = PICKED_WIDTH + 1,
    ): File {
        val directory = OutgoingMediaDirs.composerPaste(state.appContext.noBackupFilesDir).apply { mkdirs() }
        return File(directory, name).apply { writeBytes(png(width)) }
    }

    private fun png(width: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 30, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF336699.toInt())
        return ByteArrayOutputStream()
            .also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            .toByteArray()
            .also { bitmap.recycle() }
    }

    private companion object {
        const val PHOTOS = 11
        const val EDITED_WIDTH = 100
    }
}
