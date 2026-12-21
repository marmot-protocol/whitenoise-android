package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocumentSaveDestinationTest {
    private lateinit var sourceFile: File
    private lateinit var mediaStoreOutput: File
    private lateinit var mediaProvider: RecordingMediaProvider
    private lateinit var safDir: File
    private lateinit var safProvider: TestSafDocumentProvider
    private lateinit var treeAccess: FakeDocumentTreeAccess

    @Before
    fun setUp() {
        sourceFile = File.createTempFile("doc-source", ".pdf").apply { writeBytes(PAYLOAD) }
        mediaStoreOutput = File.createTempFile("media-downloads", ".bin")
        mediaProvider =
            RecordingMediaProvider(mediaStoreOutput).apply {
                attachInfo(context(), ProviderInfo().apply { authority = MediaStore.AUTHORITY })
            }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, mediaProvider)

        safDir = createTempDirectory("saf-docs").toFile()
        safProvider =
            TestSafDocumentProvider(safDir).apply {
                attachInfo(context(), ProviderInfo().apply { authority = SAF_AUTHORITY })
            }
        ShadowContentResolver.registerProviderInternal(SAF_AUTHORITY, safProvider)
        treeAccess = FakeDocumentTreeAccess(safProvider)
        DocumentSaveDestinationPreferences.setDefaultDownloads(context(), treeAccess)
    }

    @After
    fun tearDown() {
        DocumentSaveDestinationPreferences.setDefaultDownloads(context(), treeAccess)
        ShadowContentResolver.reset()
        sourceFile.delete()
        mediaStoreOutput.delete()
        safDir.deleteRecursively()
    }

    @Test
    fun chosenFolderPersistsAcrossRestartAndSavesWithoutTouchingDownloads() =
        runTest {
            assertTrue(DocumentSaveDestinationPreferences.setChosenFolder(context(), TREE_URI, treeAccess))

            // Simulate process restart by re-reading directly from SharedPreferences.
            val restored = DocumentSaveDestinationPreferences.read(context())
            assertEquals(DocumentSaveDestinationMode.CHOSEN_FOLDER, restored.mode)
            assertEquals(TREE_URI.toString(), restored.folderTreeUri)
            assertEquals("Projects", restored.folderDisplayName)

            var fallbackCalled = false
            val saved =
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "quarterly-report.pdf",
                    mediaType = "application/pdf",
                    fallback = { _, _, _, _ -> fallbackCalled = true },
                    beforePublish = {},
                    destinationPreference = restored,
                    treeAccess = treeAccess,
                )

            assertTrue(saved)
            assertFalse(fallbackCalled)
            assertNull(
                "Downloads MediaStore must not be touched in chosen-folder mode",
                mediaProvider.insertedCollection,
            )
            assertEquals(listOf("quarterly-report.pdf"), safProvider.createdDisplayNames)
            assertArrayEquals(PAYLOAD, safProvider.bytesForName("quarterly-report.pdf"))
        }

    @Test
    fun askEachTimeSkipsMediaStoreAndUsesExplicitPickerOnEverySave() =
        runTest {
            DocumentSaveDestinationPreferences.setAskEachTime(context(), treeAccess)
            val restored = DocumentSaveDestinationPreferences.read(context())
            assertEquals(DocumentSaveDestinationMode.ASK_EACH_TIME, restored.mode)

            val pickedNames = mutableListOf<String>()
            val saved =
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "contract.pdf",
                    mediaType = "application/pdf",
                    fallback = { source, fileName, _, beforePublish ->
                        beforePublish()
                        pickedNames += fileName
                        assertArrayEquals(PAYLOAD, source.readBytes())
                    },
                    beforePublish = {},
                    destinationPreference = restored,
                    treeAccess = treeAccess,
                )

            assertTrue(saved)
            assertEquals(listOf("contract.pdf"), pickedNames)
            assertNull(
                "Downloads MediaStore must not be touched in ask-each-time mode",
                mediaProvider.insertedCollection,
            )
        }

    @Test
    fun duplicateFilenamesProduceCollisionFreeNamesInChosenFolder() =
        runTest {
            assertEquals(
                "report.pdf",
                resolveUniqueDocumentDisplayName("report.pdf", emptySet()),
            )
            assertEquals(
                "report (1).pdf",
                resolveUniqueDocumentDisplayName("report.pdf", setOf("REPORT.PDF")),
            )
            assertEquals(
                "report (2).pdf",
                resolveUniqueDocumentDisplayName("../report.pdf", setOf("report.pdf", "report (1).pdf")),
            )
            assertEquals(
                "README (1)",
                resolveUniqueDocumentDisplayName("README", setOf("readme")),
            )

            treeAccess.existingChildren += setOf("notes.txt", "notes (1).txt")
            val preference =
                DocumentSaveDestinationPreference(
                    mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                    folderTreeUri = TREE_URI.toString(),
                    folderDisplayName = "Projects",
                )
            val saved =
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "notes.txt",
                    mediaType = "text/plain",
                    fallback = null,
                    beforePublish = {},
                    destinationPreference = preference,
                    treeAccess = treeAccess,
                )

            assertTrue(saved)
            assertEquals(listOf("notes (2).txt"), safProvider.createdDisplayNames)
            assertArrayEquals(PAYLOAD, safProvider.bytesForName("notes (2).txt"))
        }

    @Test
    fun removedOrRevokedFolderReportsOutcomeAndNeverSilentlyWritesToDownloads() =
        runTest {
            treeAccess.accessible = false
            val preference =
                DocumentSaveDestinationPreference(
                    mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                    folderTreeUri = TREE_URI.toString(),
                    folderDisplayName = "Projects",
                )

            var reportedUnavailable = 0
            var promptedNames = mutableListOf<String>()
            val savedViaPrompt =
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "invoice.pdf",
                    mediaType = "application/pdf",
                    fallback = { _, name, _, beforePublish ->
                        beforePublish()
                        promptedNames += name
                    },
                    beforePublish = {},
                    destinationPreference = preference,
                    onFolderUnavailable = { reportedUnavailable += 1 },
                    treeAccess = treeAccess,
                )

            assertTrue(savedViaPrompt)
            assertEquals(1, reportedUnavailable)
            assertEquals(listOf("invoice.pdf"), promptedNames)
            assertNull("Revoked folder must never silently write to Downloads", mediaProvider.insertedCollection)

            // When no picker fallback is available, fail with DocumentFolderUnavailableException and write nothing.
            var unavailableFailure: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "invoice.pdf",
                    mediaType = "application/pdf",
                    fallback = null,
                    beforePublish = {},
                    destinationPreference = preference,
                    onFolderUnavailable = { reportedUnavailable += 1 },
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                unavailableFailure = failure
            }
            assertTrue(unavailableFailure is DocumentFolderUnavailableException)
            assertEquals(2, reportedUnavailable)
            assertNull(mediaProvider.insertedCollection)
        }

    @Test
    fun cancelledPickerWritesNothingAndPresentsCancelledOutcome() =
        runTest {
            DocumentSaveDestinationPreferences.setAskEachTime(context(), treeAccess)
            var cancelled: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "draft.pdf",
                    mediaType = "application/pdf",
                    fallback = { _, _, _, _ -> throw DocumentDestinationCancelledException() },
                    beforePublish = {},
                    destinationPreference = DocumentSaveDestinationPreferences.read(context()),
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                cancelled = failure
            }
            assertTrue(cancelled is DocumentDestinationCancelledException)
            assertNull(mediaProvider.insertedCollection)

            val appState = WhiteNoiseAppState(context())
            appState.presentMediaSaveOutcome(
                outcome = Result.failure(checkNotNull(cancelled)),
                successTitleRes = R.string.shared_media_saved,
                failureTitleRes = R.string.shared_media_save_failed,
                operationCode = "TEST_SAVE",
            )
            assertEquals(AppText.Resource(R.string.document_save_cancelled), appState.transientNotice?.title)
        }

    @Test
    fun interruptedProviderWriteDeletesIncompleteDocumentAndReportsAccurately() =
        runTest {
            val expectedUri = Uri.parse("content://$SAF_AUTHORITY/document/interrupted.pdf")
            shadowOf(context().contentResolver).registerOutputStream(
                expectedUri,
                object : OutputStream() {
                    override fun write(b: Int): Unit = throw IOException("provider write interrupted")

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Unit = throw IOException("provider write interrupted")
                },
            )
            val preference =
                DocumentSaveDestinationPreference(
                    mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                    folderTreeUri = TREE_URI.toString(),
                    folderDisplayName = "Projects",
                )
            var fallbackCalled = false
            var folderUnavailableReported = false
            var caught: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "interrupted.pdf",
                    mediaType = "application/pdf",
                    fallback = { _, _, _, _ -> fallbackCalled = true },
                    beforePublish = {},
                    destinationPreference = preference,
                    onFolderUnavailable = { folderUnavailableReported = true },
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                caught = failure
            }

            assertTrue("Expected AttachmentSaveException, got $caught", caught is AttachmentSaveException)
            assertEquals(
                AttachmentSaveStage.DOCUMENT_DESTINATION_WRITE,
                (caught as AttachmentSaveException).stage,
            )
            assertFalse("Interrupted provider write must not silently fall back to picker", fallbackCalled)
            assertFalse("Interrupted write is not a revoked folder", folderUnavailableReported)
            assertNull("Interrupted write must not silently write to Downloads", mediaProvider.insertedCollection)
            assertEquals(1, treeAccess.deletedUris.size)
            assertFalse("Incomplete SAF document must be deleted", safProvider.fileForName("interrupted.pdf").exists())
        }

    @Test
    fun accountOrChatChangeDuringWriteDeletesIncompleteDocumentAndPropagatesCancellation() =
        runTest {
            var ownerChecks = 0
            val preference =
                DocumentSaveDestinationPreference(
                    mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                    folderTreeUri = TREE_URI.toString(),
                    folderDisplayName = "Projects",
                )
            var caught: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "switched-chat.pdf",
                    mediaType = "application/pdf",
                    fallback = null,
                    beforePublish = {
                        ownerChecks += 1
                        // Revoke ownership right after the file has been created in the SAF folder.
                        if (ownerChecks >= 3) throw CancellationException("account changed")
                    },
                    destinationPreference = preference,
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                caught = failure
            }

            assertTrue("Expected CancellationException, got $caught", caught is CancellationException)
            assertEquals(1, treeAccess.deletedUris.size)
            assertFalse(safProvider.fileForName("switched-chat.pdf").exists())
        }

    @Test
    fun accountOrChatChangeDuringPickerPreventsWrite() =
        runTest {
            DocumentSaveDestinationPreferences.setAskEachTime(context(), treeAccess)
            var ownerAlive = true
            var writesAttempted = 0
            var caught: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "switched-picker.pdf",
                    mediaType = "application/pdf",
                    fallback = { _, _, _, beforePublish ->
                        // Account switches while the picker is open.
                        ownerAlive = false
                        beforePublish()
                        writesAttempted += 1
                    },
                    beforePublish = {
                        if (!ownerAlive) throw CancellationException("chat changed during picker")
                    },
                    destinationPreference = DocumentSaveDestinationPreferences.read(context()),
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                caught = failure
            }

            assertTrue(caught is CancellationException)
            assertEquals(0, writesAttempted)
            assertNull(mediaProvider.insertedCollection)
        }

    @Test
    fun defaultDownloadsPreservesMediaStoreCleanupAndGallerySavesIgnoreDocumentSetting() =
        runTest {
            DocumentSaveDestinationPreferences.setAskEachTime(context(), treeAccess)

            // Image gallery saves must ignore the explicit document destination setting.
            assertTrue(saveImageToGallery(context(), PAYLOAD, "photo.png", "image/png"))
            assertEquals(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaProvider.insertedCollection)

            // Switching back to Default Downloads preserves MediaStore pending cleanup on failure.
            DocumentSaveDestinationPreferences.setDefaultDownloads(context(), treeAccess)
            mediaProvider.failOnFinalize = true
            var caught: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "cleanup.pdf",
                    mediaType = "application/pdf",
                    fallback = null,
                    beforePublish = {},
                    destinationPreference = DocumentSaveDestinationPreferences.read(context()),
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                caught = failure
            }
            assertTrue(caught is AttachmentSaveException)
            assertEquals(AttachmentSaveStage.MEDIASTORE_FINALIZE, (caught as AttachmentSaveException).stage)
            assertTrue(
                "Pending MediaStore entry must be deleted on finalize failure",
                mediaProvider.deletedUris.isNotEmpty(),
            )
        }

    /** MDK verifies a recorded voice note as MP4. Saving it under `video/mp4` would file it as a video. */
    @Test
    fun verifiedVoiceNoteSavesToDownloadsAsAudio() =
        runTest {
            val verdict =
                AttachmentVerificationFfi(
                    AttachmentKindFfi.MP4,
                    "audio/mp4",
                    AttachmentDeclaredMatchFfi.MATCHES,
                    AttachmentOpenClassFfi.MEDIA,
                    "voice.mp4",
                )
            val saved =
                saveDocumentWithFallback(
                    context = context(),
                    source = VerifiedDocument(sourceFile, verdict),
                    fileName = "voice.m4a",
                    mediaType = "audio/mp4",
                    fallback = null,
                    beforePublish = {},
                    destinationPreference = DocumentSaveDestinationPreferences.read(context()),
                    treeAccess = treeAccess,
                )

            assertTrue(saved)
            assertEquals(MediaStore.Downloads.EXTERNAL_CONTENT_URI, mediaProvider.insertedCollection)
            val values = checkNotNull(mediaProvider.insertedValues)
            assertEquals("audio/mp4", values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
            assertEquals("voice.m4a", values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        }

    @Test
    fun unwritableChosenFolderIsRejectedWithoutOverwritingExistingPreference() {
        DocumentSaveDestinationPreferences.setAskEachTime(context(), treeAccess)
        treeAccess.accessible = false
        assertFalse(DocumentSaveDestinationPreferences.setChosenFolder(context(), TREE_URI, treeAccess))
        assertEquals(DocumentSaveDestinationMode.ASK_EACH_TIME, DocumentSaveDestinationPreferences.read(context()).mode)
    }

    private fun context(): Context = RuntimeEnvironment.getApplication()

    private class FakeDocumentTreeAccess(
        private val provider: TestSafDocumentProvider,
    ) : DocumentTreeAccess {
        var accessible: Boolean = true
        var displayName: String? = "Projects"
        val existingChildren = mutableSetOf<String>()
        val deletedUris = mutableListOf<Uri>()

        override fun takePersistablePermission(
            context: Context,
            treeUri: Uri,
        ) = Unit

        override fun releasePersistablePermission(
            context: Context,
            treeUri: Uri,
        ) = Unit

        override fun isAccessible(
            context: Context,
            treeUri: Uri,
        ): Boolean = accessible

        override fun resolveDisplayName(
            context: Context,
            treeUri: Uri,
        ): String? = displayName

        override fun listChildDisplayNames(
            context: Context,
            treeUri: Uri,
        ): Set<String> = existingChildren.toSet()

        override fun createDocument(
            context: Context,
            treeUri: Uri,
            mimeType: String,
            displayName: String,
        ): Uri? = if (accessible) provider.createFile(displayName) else null

        override fun deleteDocument(
            context: Context,
            documentUri: Uri,
        ): Boolean {
            deletedUris += documentUri
            return provider.deleteFile(documentUri)
        }
    }

    private class TestSafDocumentProvider(
        private val dir: File,
    ) : ContentProvider() {
        val createdDisplayNames = mutableListOf<String>()

        fun createFile(displayName: String): Uri {
            createdDisplayNames += displayName
            val file = File(dir, displayName)
            file.writeBytes(ByteArray(0))
            return Uri.parse("content://$SAF_AUTHORITY/document/${Uri.encode(displayName)}")
        }

        fun deleteFile(uri: Uri): Boolean = fileForUri(uri).delete()

        fun fileForName(name: String): File = File(dir, name)

        fun bytesForName(name: String): ByteArray = fileForName(name).readBytes()

        private fun fileForUri(uri: Uri): File = File(dir, requireNotNull(uri.lastPathSegment))

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val file = fileForUri(uri)
            return MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply {
                addRow(arrayOf(file.length()))
            }
        }

        override fun openFile(
            uri: Uri,
            mode: String,
        ): ParcelFileDescriptor {
            val file = fileForUri(uri)
            val parsedMode =
                if (mode.contains('t')) {
                    ParcelFileDescriptor.MODE_WRITE_ONLY or
                        ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE
                } else {
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE
                }
            return ParcelFileDescriptor.open(file, parsedMode)
        }

        override fun getType(uri: Uri): String = "application/octet-stream"

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = if (deleteFile(uri)) 1 else 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private class RecordingMediaProvider(
        private val outputFile: File,
    ) : ContentProvider() {
        var insertedCollection: Uri? = null
        var insertedValues: ContentValues? = null
        var failOnFinalize: Boolean = false
        val deletedUris = mutableListOf<Uri>()

        override fun onCreate(): Boolean = true

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri {
            insertedCollection = uri
            insertedValues = values?.let(::ContentValues)
            return Uri.withAppendedPath(uri, "1")
        }

        override fun openFile(
            uri: Uri,
            mode: String,
        ): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                outputFile,
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            )

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = if (failOnFinalize) 0 else 1

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int {
            deletedUris += uri
            return 1
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String = "application/octet-stream"
    }

    companion object {
        private const val SAF_AUTHORITY = "dev.ipf.whitenoise.test.saf"
        private val TREE_URI: Uri = Uri.parse("content://$SAF_AUTHORITY/tree/primary%3ADocuments%2FProjects")
        private val PAYLOAD = "verified-document-bytes".encodeToByteArray()
    }
}
