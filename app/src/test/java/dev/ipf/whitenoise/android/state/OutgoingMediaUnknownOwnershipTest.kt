package dev.ipf.whitenoise.android.state

import android.app.Application
import android.net.Uri
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.ui.conversation.media.fileProviderUri
import dev.ipf.whitenoise.android.ui.conversation.media.sweepStaleSharedMedia
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The startup sweep deletes no outgoing file while a journal record cannot say what it owns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutgoingMediaUnknownOwnershipTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val noBackup get() = context.noBackupFilesDir
    private val old = System.currentTimeMillis() - 30 * ATTACHMENT_COLLECTION_JOURNAL_TTL_MS

    /** A matching filename at a different provider is not evidence that this send owns our private capture. */
    @Test
    fun discardingAnExternalUriKeepsTheMatchingPrivateOriginal() {
        val camera = OutgoingMediaDirs.camera(noBackup).apply { mkdirs() }
        val file = File(camera, "capture_117.jpg").apply { writeText("private draft") }
        val foreign = sentEarly(Uri.parse("content://external.provider/images/${file.name}"))
        val journal = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        check(journal.write(foreign))
        check(journal.delete(foreign.accountRef, foreign.groupIdHex, foreign.id))
        assertEquals("private draft", file.readText())
        check(journal.write(foreign))
        check(journal.deleteAccount(foreign.accountRef))
        assertEquals("private draft", file.readText())
    }

    /** Discard retires the send immediately and leaves only a release receipt while ownership is unknown. */
    @Test
    fun aBlockedDiscardRetriesAfterRestartWithoutRestoringTheSend() {
        val capture = seed().first { it.name == "capture_7.jpg" }
        val op = sentEarly(fileProviderUri(context, capture))
        val blocked = File(record().parentFile, "unknown.json").apply { writeText("{") }
        val journal = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        assertEquals(false, journal.delete(op.accountRef, op.groupIdHex, op.id))
        assertEquals(emptyList<AttachmentCollectionOperation>(), journal.read(op.accountRef, op.groupIdHex))
        assertEquals(true, capture.exists())
        check(blocked.delete())
        AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context)).sweepExpired()
        assertEquals(false, capture.exists())
        assertEquals(true, journal.delete(op.accountRef, op.groupIdHex, op.id))
    }

    /** A terminal rewrite retains the private URI even when another record prevents release past expiry. */
    @Test
    fun aBlockedFinishedWriteReportsFailureAndRetainsReleaseEvidence() {
        val capture = seed().first { it.name == "capture_7.jpg" }
        val op = sentEarly(fileProviderUri(context, capture))
        val finished = op.skipItems(setOf("item"), old)
        val blocked = File(record().parentFile, "unknown.json").apply { writeText("{") }
        val journal = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        assertEquals(false, journal.write(finished))
        journal.sweepExpired()
        assertEquals(true, capture.exists())
        check(blocked.delete())
        AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context)).sweepExpired()
        assertEquals(false, capture.exists())
    }

    /** A freshly truncated record keeps itself, its copies and the originals it may name. */
    @Test
    fun aRecentMalformedRecordKeepsEveryOutgoingFile() {
        val files = seed()
        val record = record()
        record.writeText(record.readText().take(TRUNCATED_LENGTH))

        runStartupSweep()

        assertEquals(files, files.filter(File::exists))
        assertEquals(true, record.exists())
    }

    /** A newer journal schema can still be valid for a newer app and keeps its files at every age. */
    @Test
    fun anUnknownRecordVersionKeepsEveryOutgoingFile() {
        val files = seed()
        val record = record()
        val metadata = JSONObject(record.readText())
        record.writeText(metadata.put("v", metadata.getInt("v") + 1).toString())
        check(record.setLastModified(old))

        runStartupSweep()

        assertEquals(files, files.filter(File::exists))
        assertEquals(true, record.exists())
    }

    /** An old early send whose record fails to read for now keeps the same files. */
    @Test
    fun anUnreadableEarlySendRecordKeepsEveryOutgoingFile() {
        val files = seed()
        val record = record()
        check(record.setReadable(false))
        try {
            assumeFalse(record.canRead())

            runStartupSweep()

            assertEquals(files, files.filter(File::exists))
        } finally {
            check(record.setReadable(true))
        }
        assertEquals(true, record.exists())
    }

    /** A conversation folder that cannot be listed hides its records, so no copy is treated as an orphan. */
    @Test
    fun anUnlistableConversationFolderKeepsEveryOutgoingFile() {
        val files = seed()
        val conversation = checkNotNull(record().parentFile)
        check(conversation.setReadable(false))
        try {
            assumeFalse(conversation.canRead())

            runStartupSweep()

            assertEquals(files, files.filter(File::exists))
        } finally {
            check(conversation.setReadable(true))
        }
        assertEquals(true, record().exists())
    }

    /** A folder that lists its records but refuses to look them up leaves their ownership unknown. */
    @Test
    fun anUninspectableRecordKeepsEveryOutgoingFile() {
        val files = seed()
        val record = record()
        val conversation = checkNotNull(record.parentFile)
        check(conversation.setExecutable(false))
        try {
            assumeFalse(record.isFile)
            assertEquals(listOf(record.name), conversation.list()?.toList())

            runStartupSweep()

            assertEquals(files, files.filter(File::exists))
        } finally {
            check(conversation.setExecutable(true))
        }
        assertEquals(true, record.exists())
    }

    /** The two sweeps the app runs when it starts, in the same order. */
    private fun runStartupSweep() {
        val journal = AttachmentCollectionJournal(noBackup, draftSources = CollectionDraftSourceFiles(context))
        AttachmentCollectionRegistry(journal).sweepExpired()
        sweepStaleSharedMedia(context, ATTACHMENT_COLLECTION_JOURNAL_TTL_MS)
    }

    private fun record(): File = File(noBackup, "attachment_collections").walkTopDown().single(File::isFile)

    /** Ages the send's capture, its copies and a capture that no record names. */
    private fun seed(): List<File> {
        val camera = OutgoingMediaDirs.camera(noBackup).apply { mkdirs() }
        val capture = File(camera, "capture_7.jpg")
        val operation = sentEarly(fileProviderUri(context, capture.apply { writeText("capture") }))
        check(AttachmentCollectionJournal(noBackup, clock = { old }).write(operation))
        val unclaimed = File(camera, "capture_8.jpg").apply { writeText("unclaimed") }
        val prefix = "${sharedPlaintextPrefix(context, operation.accountRef)}collection-${journalHash(operation.id)}"
        val copies =
            listOf(
                File(OutgoingMediaDirs.collections(noBackup), "$prefix-0.jpg"),
                File(File(context.cacheDir, MediaCacheDirs.SHARED), "$prefix-1.jpg"),
            )
        copies.forEach {
            checkNotNull(it.parentFile).mkdirs()
            it.writeText("copy")
        }
        val files = copies + listOf(capture, unclaimed)
        (files + record()).forEach { check(it.setLastModified(old)) }
        return files
    }

    private fun sentEarly(uri: Uri): AttachmentCollectionOperation {
        val planned = listOf(PlannedCollectionItem("item", CollectionItemKind.DOCUMENT, 1L))
        return AttachmentCollectionOperation(
            id = "old-early",
            accountRef = "account",
            groupIdHex = "group",
            items = listOf(CollectionItem("item", uri.toString(), CollectionItemKind.DOCUMENT)),
            chunks = planAttachmentChunks("old-early", planned),
            createdAtMs = old,
            updatedAtMs = old,
            sentEarly = true,
        )
    }

    private companion object {
        const val TRUNCATED_LENGTH = 20
    }
}
