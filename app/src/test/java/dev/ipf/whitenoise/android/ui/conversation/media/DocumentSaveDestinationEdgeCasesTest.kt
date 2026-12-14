package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocumentSaveDestinationEdgeCasesTest {
    private lateinit var sourceFile: File
    private lateinit var treeAccess: RecordingDocumentTreeAccess

    @Before
    fun setUp() {
        sourceFile = File.createTempFile("doc-edge", ".pdf").apply { writeBytes("payload".encodeToByteArray()) }
        treeAccess = RecordingDocumentTreeAccess()
        DocumentSaveDestinationPreferences.setDefaultDownloads(context(), treeAccess)
        treeAccess.clearLog()
    }

    @After
    fun tearDown() {
        DocumentSaveDestinationPreferences.setDefaultDownloads(context(), RecordingDocumentTreeAccess())
        sourceFile.delete()
    }

    @Test
    fun overlappingDefaultDownloadsAndReSelectingSameFolderPreservesActiveGrant() {
        assertTrue(DocumentSaveDestinationPreferences.setChosenFolder(context(), FOLDER_A, treeAccess))
        assertTrue(FOLDER_A in treeAccess.activeGrants)

        val releaseEntered = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        val synchronizedAccess =
            RecordingDocumentTreeAccess().apply {
                activeGrants += FOLDER_A
                onRelease = {
                    releaseEntered.countDown()
                    allowReleaseFinish.await(5, TimeUnit.SECONDS)
                }
            }

        val executor = Executors.newFixedThreadPool(2)
        try {
            val clearFuture =
                executor.submit<Boolean> {
                    DocumentSaveDestinationPreferences.setDefaultDownloads(context(), synchronizedAccess)
                }
            assertTrue(releaseEntered.await(5, TimeUnit.SECONDS))
            val reselectFuture =
                executor.submit<Boolean> {
                    DocumentSaveDestinationPreferences.setChosenFolder(context(), FOLDER_A, synchronizedAccess)
                }
            allowReleaseFinish.countDown()
            assertTrue(clearFuture.get(5, TimeUnit.SECONDS))
            assertTrue(reselectFuture.get(5, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }

        val restored = DocumentSaveDestinationPreferences.read(context())
        assertEquals(DocumentSaveDestinationMode.CHOSEN_FOLDER, restored.mode)
        assertEquals(FOLDER_A.toString(), restored.folderTreeUri)
        assertTrue(
            "Re-selected folder must retain its persistable grant after overlapping change",
            FOLDER_A in synchronizedAccess.activeGrants,
        )
    }

    @Test
    fun failedPreferenceCommitKeepsPreviousFolderAndGrantAndReconcilesInMemoryState() {
        assertTrue(DocumentSaveDestinationPreferences.setChosenFolder(context(), FOLDER_A, treeAccess))
        treeAccess.clearLog()

        val failingContext = FailingCommitContext(context(), failNextCommit = true)
        assertFalse(DocumentSaveDestinationPreferences.setChosenFolder(failingContext, FOLDER_B, treeAccess))

        val restored = DocumentSaveDestinationPreferences.read(context())
        assertEquals(DocumentSaveDestinationMode.CHOSEN_FOLDER, restored.mode)
        assertEquals(FOLDER_A.toString(), restored.folderTreeUri)
        assertTrue("Previous folder grant must stay intact on commit failure", FOLDER_A in treeAccess.activeGrants)
        assertFalse("Uncommitted new folder grant must be released", FOLDER_B in treeAccess.activeGrants)
    }

    @Test
    fun createDocumentFileNotFoundWhenFolderDisappearedTriggersUnavailableRecovery() =
        runTest {
            treeAccess.onCreateDocument = {
                treeAccess.accessible = false
                throw FileNotFoundException("Folder removed")
            }
            val preference =
                DocumentSaveDestinationPreference(
                    mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                    folderTreeUri = FOLDER_A.toString(),
                    folderDisplayName = "Projects",
                )

            var unavailableReported = 0
            var fallbackInvoked = 0
            val saved =
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "summary.pdf",
                    mediaType = "application/pdf",
                    fallback = { _, _, _, beforePublish ->
                        beforePublish()
                        fallbackInvoked += 1
                    },
                    beforePublish = {},
                    destinationPreference = preference,
                    onFolderUnavailable = { unavailableReported += 1 },
                    treeAccess = treeAccess,
                )

            assertTrue(saved)
            assertEquals(1, unavailableReported)
            assertEquals(1, fallbackInvoked)
        }

    @Test
    fun createDocumentIoErrorWhileFolderRemainsAccessibleThrowsAttachmentSaveException() =
        runTest {
            treeAccess.onCreateDocument = { throw IOException("transient provider error") }
            val preference =
                DocumentSaveDestinationPreference(
                    mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                    folderTreeUri = FOLDER_A.toString(),
                    folderDisplayName = "Projects",
                )

            var unavailableReported = 0
            var caught: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "summary.pdf",
                    mediaType = "application/pdf",
                    fallback = null,
                    beforePublish = {},
                    destinationPreference = preference,
                    onFolderUnavailable = { unavailableReported += 1 },
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                caught = failure
            }

            assertEquals(0, unavailableReported)
            assertTrue("Expected AttachmentSaveException, got $caught", caught is AttachmentSaveException)
            assertEquals(
                AttachmentSaveStage.DOCUMENT_DESTINATION_OPEN,
                (caught as AttachmentSaveException).stage,
            )
        }

    @Test
    fun mixedBatchPreservesSubstantiveFailureOverPickerCancellationRegardlessOfOrder() {
        val cancelled = DocumentDestinationCancelledException()
        val providerFailure = AttachmentSaveException(AttachmentSaveStage.DOCUMENT_DESTINATION_WRITE, IOException("io"))

        val cancelFirst =
            aggregateMessageAttachmentSaveSummaries(
                listOf(
                    MessageAttachmentSaveSummary(savedCount = 0, totalCount = 1, firstFailure = cancelled),
                    MessageAttachmentSaveSummary(savedCount = 0, totalCount = 1, firstFailure = providerFailure),
                ),
            )
        val failureFirst =
            aggregateMessageAttachmentSaveSummaries(
                listOf(
                    MessageAttachmentSaveSummary(savedCount = 0, totalCount = 1, firstFailure = providerFailure),
                    MessageAttachmentSaveSummary(savedCount = 0, totalCount = 1, firstFailure = cancelled),
                ),
            )
        val cancelOnly =
            aggregateMessageAttachmentSaveSummaries(
                listOf(MessageAttachmentSaveSummary(savedCount = 0, totalCount = 1, firstFailure = cancelled)),
            )

        assertEquals(providerFailure, cancelFirst.firstFailure)
        assertEquals(providerFailure, failureFirst.firstFailure)
        assertEquals(cancelled, cancelOnly.firstFailure)

        val mixedState = WhiteNoiseAppState(context())
        mixedState.presentAttachmentSaveOutcome(context(), cancelFirst)
        assertEquals(AppText.Resource(R.string.shared_media_save_failed), mixedState.toast?.title)

        val cancelledState = WhiteNoiseAppState(context())
        cancelledState.presentAttachmentSaveOutcome(context(), cancelOnly)
        assertEquals(AppText.Resource(R.string.document_save_cancelled), cancelledState.transientNotice?.title)
    }

    @Test
    fun chosenFolderWithMissingUriRoutesToUnavailablePickerInsteadOfDownloads() =
        runTest {
            context()
                .getSharedPreferences("whitenoise.document_save_destination", Context.MODE_PRIVATE)
                .edit()
                .putString("mode", DocumentSaveDestinationMode.CHOSEN_FOLDER.storageValue)
                .remove("folder_tree_uri")
                .remove("folder_display_name")
                .commit()

            val restored = DocumentSaveDestinationPreferences.read(context())
            assertEquals(DocumentSaveDestinationMode.CHOSEN_FOLDER, restored.mode)
            assertEquals(null, restored.parsedFolderTreeUri)

            var unavailableReported = 0
            var fallbackInvoked = 0
            val saved =
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "missing-uri.pdf",
                    mediaType = "application/pdf",
                    fallback = { _, _, _, beforePublish ->
                        beforePublish()
                        fallbackInvoked += 1
                    },
                    beforePublish = {},
                    destinationPreference = restored,
                    onFolderUnavailable = { unavailableReported += 1 },
                    treeAccess = treeAccess,
                )

            assertTrue(saved)
            assertEquals(1, unavailableReported)
            assertEquals(1, fallbackInvoked)
        }

    @Test
    fun switchingToAskEachTimeDuringSlowWriteDefersGrantReleaseUntilRollbackCompletes() =
        runTest {
            assertTrue(DocumentSaveDestinationPreferences.setChosenFolder(context(), FOLDER_A, treeAccess))
            val createdUri = Uri.parse("content://dev.ipf.whitenoise.test.saf/document/slow-fail.pdf")
            var grantActiveDuringRollback = false
            treeAccess.onCreateDocument = { createdUri }
            treeAccess.onDeleteDocument = {
                grantActiveDuringRollback = FOLDER_A in treeAccess.activeGrants
                grantActiveDuringRollback
            }
            shadowOf(context().contentResolver).registerOutputStream(
                createdUri,
                object : OutputStream() {
                    override fun write(b: Int) {
                        write(byteArrayOf(b.toByte()), 0, 1)
                    }

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        assertTrue(DocumentSaveDestinationPreferences.setAskEachTime(context(), treeAccess))
                        assertTrue(
                            "Grant must remain active while in-flight write and rollback run",
                            FOLDER_A in treeAccess.activeGrants,
                        )
                        throw IOException("write interrupted after mode switch")
                    }
                },
            )

            var caught: Throwable? = null
            try {
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "slow-fail.pdf",
                    mediaType = "application/pdf",
                    fallback = null,
                    beforePublish = {},
                    destinationPreference = DocumentSaveDestinationPreferences.read(context()),
                    treeAccess = treeAccess,
                )
            } catch (failure: Throwable) {
                caught = failure
            }

            assertTrue("Expected AttachmentSaveException, got $caught", caught is AttachmentSaveException)
            assertTrue("Rollback must delete the partial file with the grant still active", grantActiveDuringRollback)
            assertFalse("Deferred grant release must run once rollback completes", FOLDER_A in treeAccess.activeGrants)
        }

    @Test
    fun reSelectingSameFolderDuringSlowSaveCancelsDeferredGrantRelease() =
        runTest {
            assertTrue(DocumentSaveDestinationPreferences.setChosenFolder(context(), FOLDER_A, treeAccess))
            val createdUri = Uri.parse("content://dev.ipf.whitenoise.test.saf/document/reselected.pdf")
            val sink = ByteArrayOutputStream()
            treeAccess.onCreateDocument = { createdUri }
            shadowOf(context().contentResolver).registerOutputStream(
                createdUri,
                object : OutputStream() {
                    private var toggled = false

                    override fun write(b: Int) {
                        sink.write(b)
                    }

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        if (!toggled) {
                            toggled = true
                            assertTrue(DocumentSaveDestinationPreferences.setAskEachTime(context(), treeAccess))
                            assertTrue(
                                DocumentSaveDestinationPreferences.setChosenFolder(context(), FOLDER_A, treeAccess),
                            )
                        }
                        sink.write(b, off, len)
                    }
                },
            )

            val saved =
                saveDocumentWithFallback(
                    context = context(),
                    source = sourceFile,
                    fileName = "reselected.pdf",
                    mediaType = "application/pdf",
                    fallback = null,
                    beforePublish = {},
                    destinationPreference = DocumentSaveDestinationPreferences.read(context()),
                    treeAccess = treeAccess,
                )

            assertTrue(saved)
            assertEquals("payload", sink.toString())
            assertTrue(
                "Re-selected folder must keep its grant after the in-flight save finishes",
                FOLDER_A in treeAccess.activeGrants,
            )
        }

    @Test
    fun saveDocumentWithFallbackReadsPreferenceOffCallerThreadWhenLockIsHeld() =
        runTest {
            val validationEntered = CountDownLatch(1)
            val allowValidationFinish = CountDownLatch(1)
            val createdUri = Uri.parse("content://dev.ipf.whitenoise.test.saf/document/off-main.pdf")
            val sink = ByteArrayOutputStream()
            treeAccess.onCreateDocument = { createdUri }
            treeAccess.onIsAccessible = {
                if (validationEntered.count > 0) {
                    validationEntered.countDown()
                    allowValidationFinish.await(5, TimeUnit.SECONDS)
                }
                true
            }
            shadowOf(context().contentResolver).registerOutputStream(
                createdUri,
                object : OutputStream() {
                    override fun write(b: Int) {
                        sink.write(b)
                    }

                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        sink.write(b, off, len)
                    }
                },
            )
            val executor = Executors.newSingleThreadExecutor()
            try {
                val setterFuture =
                    executor.submit<Boolean> {
                        DocumentSaveDestinationPreferences.setChosenFolder(context(), FOLDER_A, treeAccess)
                    }
                assertTrue(validationEntered.await(5, TimeUnit.SECONDS))

                val saveDeferred =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        saveDocumentWithFallback(
                            context = context(),
                            source = sourceFile,
                            fileName = "off-main.pdf",
                            mediaType = "application/pdf",
                            fallback = null,
                            beforePublish = {},
                            treeAccess = treeAccess,
                        )
                    }
                // Releasing the lock from this same caller thread proves saveDocumentWithFallback did not block it.
                allowValidationFinish.countDown()
                assertTrue(setterFuture.get(5, TimeUnit.SECONDS))
                assertTrue(saveDeferred.await())
                assertEquals("payload", sink.toString())
            } finally {
                allowValidationFinish.countDown()
                executor.shutdownNow()
            }
        }

    private fun context(): Context = RuntimeEnvironment.getApplication()

    private class RecordingDocumentTreeAccess : DocumentTreeAccess {
        var accessible: Boolean = true
        val activeGrants = mutableSetOf<Uri>()
        var onRelease: (() -> Unit)? = null
        var onCreateDocument: (() -> Uri?)? = null
        var onDeleteDocument: ((Uri) -> Boolean)? = null
        var onIsAccessible: (() -> Boolean)? = null

        fun clearLog() {
            onRelease = null
            onCreateDocument = null
            onDeleteDocument = null
            onIsAccessible = null
        }

        override fun takePersistablePermission(
            context: Context,
            treeUri: Uri,
        ) {
            synchronized(activeGrants) { activeGrants += treeUri }
        }

        override fun releasePersistablePermission(
            context: Context,
            treeUri: Uri,
        ) {
            onRelease?.invoke()
            synchronized(activeGrants) { activeGrants -= treeUri }
        }

        override fun isAccessible(
            context: Context,
            treeUri: Uri,
        ): Boolean = onIsAccessible?.invoke() ?: accessible

        override fun resolveDisplayName(
            context: Context,
            treeUri: Uri,
        ): String = "Projects"

        override fun listChildDisplayNames(
            context: Context,
            treeUri: Uri,
        ): Set<String> = emptySet()

        override fun createDocument(
            context: Context,
            treeUri: Uri,
            mimeType: String,
            displayName: String,
        ): Uri? = onCreateDocument?.invoke()

        override fun deleteDocument(
            context: Context,
            documentUri: Uri,
        ): Boolean = onDeleteDocument?.invoke(documentUri) ?: true
    }

    private class FailingCommitContext(
        base: Context,
        private var failNextCommit: Boolean,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val delegate = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by delegate {
                override fun edit(): SharedPreferences.Editor {
                    val editor = delegate.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(
                            key: String?,
                            value: String?,
                        ): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }

                        override fun remove(key: String?): SharedPreferences.Editor {
                            editor.remove(key)
                            return this
                        }

                        override fun commit(): Boolean {
                            val committed = editor.commit()
                            return if (failNextCommit) {
                                failNextCommit = false
                                false
                            } else {
                                committed
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private val FOLDER_A: Uri = Uri.parse("content://dev.ipf.whitenoise.test.saf/tree/primary%3AFolderA")
        private val FOLDER_B: Uri = Uri.parse("content://dev.ipf.whitenoise.test.saf/tree/primary%3AFolderB")
    }
}
