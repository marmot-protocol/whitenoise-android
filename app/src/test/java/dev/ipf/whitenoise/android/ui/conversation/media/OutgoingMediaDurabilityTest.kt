package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.clearInactivePlaybackAndCheckRemaining
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.wipeSessionAttachmentPlaintext
import dev.ipf.whitenoise.android.media.wipeSharedPlaintext
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionDraftSourceFiles
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.MALFORMED_COLLECTION_RECORD_TTL_MS
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.attachmentCollectionJournalDirectory
import dev.ipf.whitenoise.android.state.clearLastAccountDeviceResidue
import dev.ipf.whitenoise.android.state.journaledOriginalNames
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.conversation.releaseDraftPresentationFiles
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

/** Outgoing originals outlive a cleared cache, and every wipe and sweep still reaches them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutgoingMediaDurabilityTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val noBackup get() = context.noBackupFilesDir
    private val bytes = byteArrayOf(1, 2, 3)

    /** A camera capture and a pasted picture stay readable through their URIs after the cache is cleared. */
    @Test
    fun captureAndPasteSurviveAClearedCache() {
        val capture = requireNotNull(createImageCaptureFile(context)).apply { writeBytes(bytes) }
        val captureUri = fileProviderUri(context, capture)
        val pasteUri = paste()

        context.cacheDir.deleteRecursively()

        listOf(captureUri, pasteUri).forEach { uri ->
            val read = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            assertArrayEquals(bytes, read)
        }
    }

    /** Sign-out and an active account's wipe delete every capture and paste, old and new. */
    @Test
    fun aSessionWipeDeletesCapturesAndPastes() {
        val capture = requireNotNull(createImageCaptureFile(context)).apply { writeBytes(bytes) }
        val pasted = paste()
        assertTrue(clearInactivePlaybackAndCheckRemaining(context.cacheDir, noBackup))

        wipeSessionAttachmentPlaintext(context.cacheDir, noBackup) { area, error -> throw AssertionError(area, error) }

        assertFalse(capture.exists())
        assertTrue(runCatching { context.contentResolver.openInputStream(pasted)?.close() }.isFailure)
        assertFalse(clearInactivePlaybackAndCheckRemaining(context.cacheDir, noBackup))
    }

    /** Removing one account deletes its collection copies and leaves the surviving account's. */
    @Test
    fun anAccountWipeDeletesOnlyThatAccountsCollectionCopies() {
        val removed = collectionCopy("removed")
        val kept = collectionCopy("kept")

        runBlocking {
            wipeSharedPlaintext(context, "removed", includeUnscoped = false) { area, error ->
                throw AssertionError(area, error)
            }
        }

        assertFalse(removed.exists())
        assertTrue(kept.exists())
    }

    /** An empty account list is not permission to delete unclaimed media. Only explicit app erasure is. */
    @Test
    fun lastAccountDiagnosticsCleanupLeavesUnattributedOriginalsAlone() {
        val camera = requireNotNull(createImageCaptureFile(context)).apply { writeBytes(bytes) }
        val pasted = paste()
        val copy = collectionCopy("omitted")

        assertTrue(clearLastAccountDeviceResidue(context))

        assertTrue(camera.isFile)
        assertTrue(copy.isFile)
        assertTrue(context.contentResolver.openInputStream(pasted)?.use { it.readBytes().contentEquals(bytes) } == true)
    }

    /** Removing an account's journaled sends releases the originals they point to, and no one else's. */
    @Test
    fun removingAnAccountsRecordsReleasesOnlyItsOriginals() {
        val removed = requireNotNull(createImageCaptureFile(context))
        val kept = requireNotNull(createImageCaptureFile(context))
        val journal = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        assertTrue(journal.write(operation("removed", fileProviderUri(context, removed))))
        assertTrue(journal.write(operation("kept", fileProviderUri(context, kept))))

        journal.deleteAccount("removed")

        assertFalse(removed.exists())
        assertTrue(kept.exists())
    }

    /** Leaving the composer and the startup age sweep both keep a file that a journaled send still needs. */
    @Test
    fun composerCleanupAndAgeSweepKeepJournaledOriginals() {
        val journaled = requireNotNull(createImageCaptureFile(context))
        val loose = requireNotNull(createImageCaptureFile(context))
        val old = System.currentTimeMillis() - OUTGOING_ORIGINAL_MAX_AGE_MS - 60_000L
        listOf(journaled, loose).forEach { assertTrue(it.setLastModified(old)) }
        val fresh = requireNotNull(createImageCaptureFile(context))
        val legacyPaste = legacyPaste(old)
        val journal = AttachmentCollectionJournal(noBackup)
        assertTrue(journal.write(operation("account", fileProviderUri(context, journaled))))
        assertTrue(journal.write(operation("upgraded", fileProviderUri(context, legacyPaste))))

        sweepStaleSharedMedia(context, SHARED_MEDIA_MAX_AGE_MS)

        assertTrue(journaled.exists())
        assertFalse(loose.exists())
        assertTrue(fresh.exists())
        assertTrue(legacyPaste.exists())

        clearMediaTempFiles(context)

        assertTrue(journaled.exists())
        assertFalse(fresh.exists())
    }

    /** While a record cannot be read, no cleanup pass can tell which originals are still needed. */
    @Test
    fun anUnreadableRecordKeepsEveryOriginal() {
        val old = System.currentTimeMillis() - OUTGOING_ORIGINAL_MAX_AGE_MS - 60_000L
        val capture = requireNotNull(createImageCaptureFile(context))
        assertTrue(capture.setLastModified(old))
        val legacyPaste = legacyPaste(old)
        assertTrue(AttachmentCollectionJournal(noBackup).write(operation("account", fileProviderUri(context, capture))))
        val directory = attachmentCollectionJournalDirectory(noBackup)
        val record = directory.walkTopDown().single(File::isFile)
        assertTrue(record.setReadable(false))
        try {
            assumeFalse(record.canRead())
            assertNull(journaledOriginalNames(directory))

            sweepStaleSharedMedia(context, SHARED_MEDIA_MAX_AGE_MS)
            clearMediaTempFiles(context)

            assertTrue(capture.exists())
            assertTrue(legacyPaste.exists())
        } finally {
            assertTrue(record.setReadable(true))
        }
    }

    /** Startup retains the possible original and a keyed copy even after a truncated record ages. */
    @Test
    fun startupKeepsThePossibleSourcesOfAnAgedMalformedRecord() {
        val now = System.currentTimeMillis()
        val age = maxOf(MALFORMED_COLLECTION_RECORD_TTL_MS, OUTGOING_ORIGINAL_MAX_AGE_MS)
        val old = now - age - 60_000L
        val capture =
            requireNotNull(createImageCaptureFile(context)).apply {
                writeBytes(bytes)
                assertTrue(setLastModified(old))
            }
        val sending = operation("account", fileProviderUri(context, capture))
        val sources = CollectionDraftSourceFiles(context)
        val copy =
            sources.fileFor(context, sending, position = 0, suffix = ".jpg").apply {
                parentFile?.mkdirs()
                writeBytes(bytes)
                assertTrue(setLastModified(old))
            }
        val journal = AttachmentCollectionJournal(noBackup, clock = { now }, draftSources = sources)
        assertTrue(journal.write(sending))
        val record = attachmentCollectionJournalDirectory(noBackup).walkTopDown().single(File::isFile)
        record.writeText("{truncated")
        assertTrue(record.setLastModified(old))

        journal.sweepExpired()
        sweepStaleSharedMedia(context, SHARED_MEDIA_MAX_AGE_MS)

        assertTrue(record.isFile)
        assertArrayEquals(bytes, capture.readBytes())
        assertArrayEquals(bytes, copy.readBytes())

        assertTrue(capture.delete())
        journal.sweepExpired()
        assertTrue(record.isFile)
        assertArrayEquals(bytes, copy.readBytes())

        assertTrue(copy.delete())
        journal.sweepExpired()
        assertFalse(record.exists())
    }

    /** A send that finishes leaves no copy of its capture behind. */
    @Test
    fun aFinishedSendRemovesItsCapture() {
        val capture = requireNotNull(createImageCaptureFile(context))
        val journal = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        val sending = operation("account", fileProviderUri(context, capture))
        assertTrue(journal.write(sending))
        assertTrue(capture.exists())

        val finished =
            sending.withChunkState(
                sending.chunks.single().id,
                CollectionChunkState.ACCEPTED,
                CollectionItemState.PUBLISHED,
                System.currentTimeMillis(),
            )
        assertTrue(journal.write(finished))

        assertFalse(capture.exists())
    }

    /** A discarded send removes its capture, but not one another send still names. */
    @Test
    fun aDiscardedSendRemovesItsCapture() {
        val discarded = requireNotNull(createImageCaptureFile(context))
        val shared = requireNotNull(createImageCaptureFile(context))
        val journal = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        assertTrue(journal.write(operation("first", fileProviderUri(context, discarded))))
        assertTrue(journal.write(operation("second", fileProviderUri(context, shared))))
        assertTrue(journal.write(operation("third", fileProviderUri(context, shared))))

        journal.delete("first", "group", "op-first")
        journal.delete("second", "group", "op-second")

        assertFalse(discarded.exists())
        assertTrue(shared.exists())
    }

    /** Closing a chat dispatches temp-file and journal cleanup off the caller's main thread. */
    @Test
    fun releaseDraftPresentationFilesRunsOffMainThread() =
        runBlocking {
            val capture = requireNotNull(createImageCaptureFile(context))
            assertTrue(capture.exists())
            val mainThread = Thread.currentThread()
            var cleanupThread: Thread? = null
            val job =
                releaseDraftPresentationFiles(context = context, empty = true) { appContext, _ ->
                    cleanupThread = Thread.currentThread()
                    clearMediaTempFiles(appContext)
                }
            job.join()
            assertFalse(capture.exists())
            assertTrue(cleanupThread != null && cleanupThread != mainThread)
        }

    /** A departing composer's late cleanup spares what the next composer has since pasted. */
    @Test
    fun aLateDisposalKeepsTheNextComposersPaste() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val cleanup = releaseDraftPresentationFiles(context, empty = true, scope = this, dispatcher = dispatcher)
            val pasted = paste()

            cleanup.join()

            assertArrayEquals(bytes, context.contentResolver.openInputStream(pasted)!!.use { it.readBytes() })
        }

    /** A paste an older build left in the cache, last written at [modifiedMs]. */
    private fun legacyPaste(modifiedMs: Long): File {
        val directory = File(context.cacheDir, MediaCacheDirs.COMPOSER_PASTE).apply { mkdirs() }
        return File(directory, "paste_123.jpg").apply {
            writeBytes(bytes)
            assertTrue(setLastModified(modifiedMs))
        }
    }

    /** Pastes [bytes] from another app and returns the composer's own URI for the retained copy. */
    private fun paste(): Uri {
        val source = Uri.parse("content://other.app/picture")
        shadowOf(context.contentResolver).registerInputStream(source, ByteArrayInputStream(bytes))
        return requireNotNull(materializeReceiveContentImageUri(context, source, "image/jpeg"))
    }

    /** One collection copy owned by [account], written where a send keeps it. */
    private fun collectionCopy(account: String): File {
        val name = "${sharedPlaintextPrefix(context, account)}collection-${"a".repeat(32)}-0.jpg"
        return File(OutgoingMediaDirs.collections(noBackup).apply { mkdirs() }, name).apply { writeBytes(bytes) }
    }

    /** A one-item journaled send of [uri] by [account]. */
    private fun operation(
        account: String,
        uri: Uri,
    ): AttachmentCollectionOperation {
        val planned = listOf(PlannedCollectionItem("item", CollectionItemKind.DOCUMENT, 1L))
        val now = System.currentTimeMillis()
        return AttachmentCollectionOperation(
            id = "op-$account",
            accountRef = account,
            groupIdHex = "group",
            items = listOf(CollectionItem("item", uri.toString(), CollectionItemKind.DOCUMENT)),
            chunks = planAttachmentChunks("op-$account", planned),
            createdAtMs = now,
            updatedAtMs = now,
        )
    }
}
