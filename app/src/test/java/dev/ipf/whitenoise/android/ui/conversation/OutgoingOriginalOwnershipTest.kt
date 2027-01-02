package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.net.Uri
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionSentCaption
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.captureDraftForSend
import dev.ipf.whitenoise.android.state.collectionResumeInProgress
import dev.ipf.whitenoise.android.state.encodeCollectionOperation
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.state.withChunkToken
import dev.ipf.whitenoise.android.ui.conversation.media.PendingCameraCaptureFiles
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.createImageCaptureFile
import dev.ipf.whitenoise.android.ui.conversation.media.fileProviderUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
            val restored = restartPaste(fixture)
            fixture.draft.beforeRead = { error("draft temporarily unavailable") }
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("failed read released Resume") { !collectionResumeInProgress(restored.id) }
            assertTrue(fixture.operation?.paused == true)
            assertTrue(fixture.events.isEmpty())

            fixture.draft.beforeRead = null
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals(
                listOf("upload ${PICKED_WIDTH + 1}x30, ${PICKED_WIDTH + 2}x30"),
                fixture.events.filter { it.startsWith("upload ") },
            )
            assertEquals(listOf("publish $CAPTION"), fixture.events.filter { it.startsWith("publish ") })
        }

    /** Even a replacement within the same clock tick cannot be sent or cleared by a stale caption owner. */
    @Test
    fun aChangedDraftCannotSupplyTheRestartedCaption() =
        earlyPhotoConversation { fixture ->
            val restored = restartPaste(fixture)
            val original = requireNotNull(fixture.draft.current)
            val changed = original.copy(content = "new message")
            fixture.draft.current = changed
            fixture.sender.resumeCollection(restored.id)
            awaitUntil("edit released Resume") { !collectionResumeInProgress(restored.id) }
            assertTrue(fixture.operation?.paused == true)
            assertTrue(fixture.events.isEmpty())
            assertEquals(changed, fixture.draft.current)

            fixture.draft.current = null
            assertNull(recoverSavedCollectionCaption(fixture.state, restored))
            fixture.draft.current = original.copy(updatedAtMs = original.updatedAtMs + 1)
            assertNull(recoverSavedCollectionCaption(fixture.state, restored))
            fixture.draft.current = changed
            fixture.controller.discardPausedCollection(restored.id)
            assertNull(fixture.operation)
            assertEquals(changed, fixture.draft.current)
        }

    /** A refused carrier can retry its caption. An accepted token keeps only the independent cleanup receipt. */
    @Test
    fun anAcceptedCaptionCannotBeRecoveredForRetry() =
        earlyPhotoConversation { fixture ->
            val restored = restartPaste(fixture)
            val saved = requireNotNull(fixture.draft.current)
            val receipt = CollectionSentCaption("token", saved.createdAtMs, saved.updatedAtMs)
            val attempt =
                restored
                    .withChunkToken(restored.chunks.first().id, "token", restored.updatedAtMs)
                    .copy(sentCaption = receipt)
            val retry = attempt.withTokenStatuses(mapOf("token" to CollectionTokenStatus.NOT_ACCEPTED), 10L)
            assertEquals(
                CAPTION,
                recoverSavedCollectionCaption(fixture.state, retry)
                    ?.liveCaption
                    ?.text,
            )
            val accepted = attempt.withTokenStatuses(mapOf("token" to CollectionTokenStatus.ACCEPTED), 10L)
            assertNull(accepted.draftCaptionProof)
            assertNull(requireNotNull(recoverSavedCollectionCaption(fixture.state, accepted)).liveCaption)
            assertEquals(receipt, accepted.pendingSentCaption)
        }

    /** Journal photos and a reference to their saved caption, then restore with the ordinary cache gone. */
    private suspend fun restartPaste(fixture: EarlyPhotoFixture): AttachmentCollectionOperation =
        with(fixture) {
            val context = state.appContext
            draft.save(account, group, CAPTION, null, emptyList())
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
                    CAPTION,
                    preparedImages = emptyMap(),
                    draftClear = fixture.state.captureDraftForSend(fixture.account, fixture.group),
                )
            val plan =
                planCollectionOperation(context, fixture.account, fixture.group, request, System.currentTimeMillis())
            val owned = ownCollectionDraftSources(context, plan, request) { _, _ -> false }
            assertFalse(owned.sentEarly)
            assertTrue(fixture.draftRows.isEmpty())
            val bound = bindCollectionCaptionToDraft(state, owned)
            assertTrue(bound.draftCaptionProof != null)
            assertFalse(encodeCollectionOperation(bound, withUris = true).decodeToString().contains(CAPTION))
            assertTrue(AttachmentCollectionJournal(context.noBackupFilesDir).write(bound))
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
            assertNull(restored.liveCaption)
            restored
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
        const val CAPTION = "private paste caption"
        const val PHOTOS = 11
        const val EDITED_WIDTH = 100
    }
}
