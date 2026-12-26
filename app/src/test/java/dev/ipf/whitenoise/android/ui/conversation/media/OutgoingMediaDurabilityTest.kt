package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.clearInactivePlaybackAndCheckRemaining
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.wipeSessionAttachmentPlaintext
import dev.ipf.whitenoise.android.media.wipeSharedPlaintext
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionDraftSourceFiles
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.clearLastAccountDeviceResidue
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    /** Wiping the last account, as Erase all app data does for each, leaves no outgoing file at all. */
    @Test
    fun lastAccountCleanupDeletesTheWholeFolder() {
        requireNotNull(createImageCaptureFile(context)).writeBytes(bytes)
        paste()
        collectionCopy("removed")

        assertTrue(clearLastAccountDeviceResidue(context))

        assertEquals(
            emptyList<File>(),
            OutgoingMediaDirs
                .root(noBackup)
                .walkTopDown()
                .filter(File::isFile)
                .toList(),
        )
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
        val journal = AttachmentCollectionJournal(noBackup)
        assertTrue(journal.write(operation("account", fileProviderUri(context, journaled))))

        sweepStaleSharedMedia(context, SHARED_MEDIA_MAX_AGE_MS)

        assertTrue(journaled.exists())
        assertFalse(loose.exists())
        assertTrue(fresh.exists())

        clearMediaTempFiles(context)

        assertTrue(journaled.exists())
        assertFalse(fresh.exists())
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
