package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.provider.MediaStore
import android.util.AtomicFile
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.work.WorkManager
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentDownloadWorker
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.AttachmentUserInitiatedDownloads
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentDownloadWorkName
import dev.ipf.whitenoise.android.state.attachmentIntentStore
import dev.ipf.whitenoise.android.state.downloadAttachmentPlaintextSource
import dev.ipf.whitenoise.android.state.findNativeAttachment
import dev.ipf.whitenoise.android.state.nativeProgress
import dev.ipf.whitenoise.android.state.nativeTarget
import dev.ipf.whitenoise.android.state.retainedAsset
import dev.ipf.whitenoise.android.state.stopNotificationListenerForAccountTeardown
import dev.ipf.whitenoise.android.ui.conversation.media.saveMessageMediaAttachments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

/** Runs with a fresh isolated app and two generated peers, without ADB reverse or device-wide network changes. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class AttachmentRecoveryDeviceTest {
    /** Standard emulator and app runs skip the disposable physical fixture before touching data. */
    @Before
    fun requireIsolatedTestProfile() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assumeTrue(context.packageName == "dev.ipf.whitenoise.android.preview.pr900000")
        assumeTrue(!context.getSystemService(UserManager::class.java).isSystemUser)
    }

    /** Verifies the scheduled job resumes a dropped body behind Home without a second UI request. */
    @Test
    fun interruptedLargeDownloadResumesAndSavesOneFile() =
        runBlocking {
            runFixture(interruptFirstBody = true) { state, request, reference, server ->
                exerciseBackgroundDownload(state, request, server)
                val attempts = server.requests
                assertEquals(2, attempts.size)
                assertTrue("native retry lost the committed prefix", attempts.last().offset > 0)
                assertNotNull("native retry omitted If-Range", attempts.last().validator)
                saveAndAssertOnce(state, request, reference)
                assertEquals("saving retained bytes started another download", attempts, server.requests)
            }
        }

    /** Verifies the cancelled body stays idle until an explicit Retry. */
    @Test
    fun cancelledLargeDownloadWaitsForRetryAndSavesOneFile() =
        runBlocking {
            runFixture(interruptFirstBody = false) { state, request, reference, server ->
                val name = requireNotNull(reference.fileName)
                cancelHeldDownload(state, request, reference, server)
                delay(CANCEL_QUIET_MILLIS)
                assertEquals("cancelled attachment restarted without a tap", 1, server.requests.size)
                assertTrue(state.automaticAttachmentDownloadSuppressed(request))
                assertTrue(downloadEntries(context, name).isEmpty())
                retry(state, request)
                assertFalse(state.automaticAttachmentDownloadSuppressed(request))
                awaitFixtureCondition("Retry did not retain the complete attachment") {
                    state.retainedAsset(request)?.byteCount == payload.size.toULong()
                }
                val attempts = server.requests
                assertEquals("Retry must complete the second download before Save", 2, attempts.size)
                saveAndAssertOnce(state, request, reference)
                assertEquals("saving retained bytes started another download", attempts, server.requests)
            }
        }

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val pendingExport: AtomicFile
        get() = AtomicFile(File(context.filesDir, "attachment-recovery-pending-export"))

    /** The device lane calls this before uninstalling the preview pair, including after a stopped test process. */
    @Test
    fun cleanupInterruptedSave() {
        val receipt = pendingExport
        if (!receipt.baseFile.exists()) return
        val name = receipt.readFully().decodeToString()
        check(FIXTURE_FILENAME.matches(name)) { "invalid attachment fixture export receipt" }
        downloadEntries(context, name).forEach { entry -> context.contentResolver.delete(entry.uri, null, null) }
        check(downloadEntries(context, name).isEmpty()) { "fixture download cleanup failed" }
        receipt.delete()
        check(!receipt.baseFile.exists()) { "fixture export receipt cleanup failed" }
    }

    /** Starts a genuine visible-tap job and waits for it to finish while the Activity is stopped. */
    private suspend fun exerciseBackgroundDownload(
        state: WhiteNoiseAppState,
        request: AttachmentTransferRequest,
        server: AttachmentRecoveryBlobServer,
    ) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            withContext(Dispatchers.Main.immediate) {
                state.setAppInForeground(true)
                AttachmentDownloadWorker.enqueue(
                    context,
                    request,
                    AttachmentDownloadPriority.Interactive,
                    userVisible = true,
                )
            }
            awaitFixtureCondition("Android did not register the user-initiated attachment job") {
                request in AttachmentUserInitiatedDownloads.pendingRequests(context)
            }
            awaitFixtureCondition("The job did not open the HTTP body") { server.requests.isNotEmpty() }
            assertNull("a held download must not be readable", state.retainedAsset(request))
            assertTrue(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressHome())
            awaitFixtureCondition("Home did not stop the Activity") { scenario.state == Lifecycle.State.CREATED }
            withContext(Dispatchers.Main.immediate) { state.setAppInForeground(false) }
            server.releaseFirstBody()
            withTimeout(60_000L) {
                while (request in AttachmentUserInitiatedDownloads.pendingRequests(context)) delay(25L)
            }
            assertEquals(
                "the fixture returned to the foreground before completion",
                Lifecycle.State.CREATED,
                scenario.state,
            )
            val retained = requireNotNull(state.retainedAsset(request)) { "background job left no retained attachment" }
            assertEquals(payload.size.toULong(), retained.byteCount)
        }
    }

    /** Gives the platform a bounded interval to publish scheduler or lifecycle state. */
    private suspend fun awaitFixtureCondition(
        failure: String,
        condition: suspend () -> Boolean,
    ) {
        val complete = withTimeoutOrNull(15_000L) { while (!condition()) delay(25L) }
        assertNotNull(failure, complete)
    }

    /** Creates disposable accounts, a real received reference and a unique filename for one test. */
    private suspend fun runFixture(
        interruptFirstBody: Boolean,
        exercise: suspend (
            WhiteNoiseAppState,
            AttachmentTransferRequest,
            MediaAttachmentReferenceFfi,
            AttachmentRecoveryBlobServer,
        ) -> Unit,
    ) {
        check(!pendingExport.baseFile.exists()) { "run cleanupInterruptedSave before starting another fixture" }
        val name = "attachment-recovery-${UUID.randomUUID()}.bin"
        MarmotAndroid.initialize(context)
        AttachmentRecoveryBlobServer(payload.size, interruptFirstBody).use { blob ->
            LoopbackNostrRelay(advertisedMaxLimit = 1000).use { relay ->
                val root = File(context.cacheDir, name).apply { check(mkdir()) }
                val relays = listOf(relay.url)
                val marmot = FixtureSession.openMarmot(root, relays, blob.port)
                val session = FixtureSession(context, root, marmot, relays, blob.port)
                withFixtureCleanup(
                    cleanup = {
                        try {
                            cleanupInterruptedSave()
                        } finally {
                            session.close(preserve = false)
                        }
                    },
                ) {
                    withTimeout(FIXTURE_TIMEOUT_MILLIS) {
                        marmot.start()
                        val peers = session.createPeers()
                        val reference = upload(session, peers, name)
                        assertEquals(name, reference.fileName)
                        marmot.catchUpAccounts()
                        val request =
                            ControlledAttachmentProbe.projectedRequest(
                                marmot,
                                peers.receiver.label,
                                peers.group,
                                reference,
                            )
                        val state = session.state(peers.receiver.label)
                        withBoundApplication(state, request) {
                            state.bootstrap()
                            assertTrue("The generated receiver did not complete app startup", state.bootstrapCompleted)
                            check(state.marmot() === marmot) { "Startup replaced the generated attachment runtime" }
                            assertEquals("Wrong receiver after startup", request.accountRef, state.activeAccountRef)
                            val received =
                                checkNotNull(state.findNativeAttachment(request.copy(sourceMessageIdHex = null))) {
                                    "The receiver's attachment is missing from native history after startup"
                                }
                            assertEquals(request.nativeTarget(), received.target)
                            assertEquals(name, received.reference.fileName)
                            exercise(state, request, received.reference, blob)
                        }
                    }
                }
            }
        }
    }

    /** Binds both the transfer job and any work queued by Save to the generated account. */
    private suspend fun withBoundApplication(
        state: WhiteNoiseAppState,
        request: AttachmentTransferRequest,
        exercise: suspend () -> Unit,
    ) {
        val restore = PlatformBackgroundAttachmentProbe.bindGeneratedApplication(context, state)
        withFixtureCleanup(
            cleanup = {
                try {
                    AttachmentUserInitiatedDownloads.cancel(context, request)
                    attachmentIntentStore(context).setInteractive(request, false)
                    withContext(Dispatchers.IO) {
                        WorkManager
                            .getInstance(context)
                            .cancelUniqueWork(attachmentDownloadWorkName(request))
                            .result
                            .get()
                    }
                    state.stopNotificationListenerForAccountTeardown()
                } finally {
                    restore()
                }
            },
            body = exercise,
        )
    }

    /** Publishes one generated attachment through the native send path. */
    private suspend fun upload(
        session: FixtureSession,
        peers: FixturePeers,
        name: String,
    ): MediaAttachmentReferenceFfi {
        val upload =
            session.marmot.uploadMedia(
                peers.sender.label,
                peers.group,
                MediaUploadRequestFfi(
                    attachments = listOf(MediaUploadAttachmentRequestFfi(name, BINARY_MIME, payload, null, null)),
                    caption = null,
                    send = true,
                    blossomServer = "http://127.0.0.1:${session.blobPort}",
                ),
            )
        assertEquals(1, requireNotNull(upload.sent).messageIds.size)
        return upload.attachments.single().reference
    }

    /** Cancels an active body and verifies the local read, native state and HTTP connection all stop. */
    private suspend fun cancelHeldDownload(
        state: WhiteNoiseAppState,
        request: AttachmentTransferRequest,
        reference: MediaAttachmentReferenceFfi,
        server: AttachmentRecoveryBlobServer,
    ) = coroutineScope {
        val firstRead =
            async {
                runCatching {
                    state
                        .downloadAttachmentPlaintextSource(request, reference, persistInteractiveIntent = false)
                        .close()
                }
            }
        withTimeout(15_000L) {
            state.nativeProgress(request).first {
                it?.phase == AttachmentTransferStateFfi.DOWNLOADING && it.received > 0uL
            }
        }
        assertNull("an incomplete download must not be readable", state.retainedAsset(request))
        val acknowledgement = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main.immediate) {
            state.cancelAttachmentDownload(request) { acknowledgement.complete(it) }
        }
        withTimeout(10_000L) {
            assertTrue(acknowledgement.await())
            assertTrue("cancelled read unexpectedly succeeded", firstRead.await().isFailure)
        }
        val target = requireNotNull(request.nativeTarget()).toFfi()
        val terminal =
            state.marmotIo {
                attachmentTransferSnapshot(request.accountRef, request.groupIdHex, listOf(target)).items.single().state
            }
        assertEquals(AttachmentTransferStateFfi.CANCELLED, terminal)
        assertTrue("Cancel left the HTTP body open", withContext(Dispatchers.IO) { server.awaitFirstDisconnect() })
    }

    /** Waits for the production Retry callback before asking for the completed plaintext. */
    private suspend fun retry(
        state: WhiteNoiseAppState,
        request: AttachmentTransferRequest,
    ) {
        val result = CompletableDeferred<Unit>()
        withContext(Dispatchers.Main.immediate) {
            assertTrue(
                state.retryAttachmentDownload(
                    request,
                    onAccepted = { result.complete(Unit) },
                    onFailure = { result.completeExceptionally(it) },
                ),
            )
        }
        withTimeout(10_000L) { result.await() }
    }

    /** Runs the conversation's Save action, then verifies one published copy with the sender's bytes. */
    private suspend fun saveAndAssertOnce(
        state: WhiteNoiseAppState,
        request: AttachmentTransferRequest,
        reference: MediaAttachmentReferenceFfi,
    ) {
        val name = requireNotNull(reference.fileName)
        assertTrue(downloadEntries(context, name).isEmpty())
        val receipt = pendingExport
        receipt.writeAtomically(name.encodeToByteArray(), sync = true) {
            check(receipt.readFully().decodeToString() == name) { "fixture export receipt was not saved" }
        }
        Log.i("AttachmentRecoveryFixture", "Pending Downloads export: $name")
        val group = state.marmotIo { groupDetails(request.accountRef, request.groupIdHex) }.group
        withContext(Dispatchers.Main.immediate) {
            val controller = ConversationController(state, group)
            withFixtureCleanup(cleanup = { controller.onCleared() }) {
                val summary =
                    saveMessageMediaAttachments(
                        context = context,
                        controller = controller,
                        messageIdHex = request.messageIdHex,
                        attachments = listOf(IndexedValue(request.attachmentIndex, reference)),
                        mine = false,
                    )
                summary.firstFailure?.let { throw it }
                assertEquals(1, summary.savedCount)
            }
        }
        val saved = downloadEntries(context, name).single()
        assertEquals(name, saved.name)
        assertEquals(DOWNLOADS_DIRECTORY, saved.directory)
        assertEquals(0, saved.pending)
        val digest = MessageDigest.getInstance("SHA-256")
        var savedBytes = 0L
        DigestInputStream(requireNotNull(context.contentResolver.openInputStream(saved.uri)), digest).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                savedBytes += read
            }
        }
        assertEquals(payload.size.toLong(), savedBytes)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(payload), digest.digest())
    }

    private data class SavedDownload(
        val uri: Uri,
        val name: String,
        val directory: String,
        val pending: Int,
    )

    /** Includes pending copies and names with MediaStore's duplicate suffix for this fixture only. */
    private fun downloadEntries(
        context: Context,
        name: String,
    ): List<SavedDownload> {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val columns =
            arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.RELATIVE_PATH,
                MediaStore.Downloads.IS_PENDING,
            )
        val namePattern = "${name.substringBeforeLast('.')}%"
        val query =
            Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(namePattern))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
        return requireNotNull(context.contentResolver.query(collection, columns, query, null)).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(
                        SavedDownload(
                            ContentUris.withAppendedId(collection, rows.getLong(0)),
                            rows.getString(1),
                            rows.getString(2),
                            rows.getInt(3),
                        ),
                    )
                }
            }
        }
    }

    private companion object {
        const val BINARY_MIME = "application/octet-stream"
        const val DOWNLOADS_DIRECTORY = "Download/White Noise/"
        const val FIXTURE_TIMEOUT_MILLIS = 150_000L
        const val CANCEL_QUIET_MILLIS = 30_000L
        val FIXTURE_FILENAME = Regex("attachment-recovery-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.bin")
        val payload by lazy { ByteArray(31 * 1024 * 1024) { (it % 251).toByte() } }
    }
}
