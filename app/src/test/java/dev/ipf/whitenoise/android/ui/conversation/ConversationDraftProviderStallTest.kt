package dev.ipf.whitenoise.android.ui.conversation

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/** Verifies stalled document, photo, and video providers cannot lock Send or leak late state (#5847). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationDraftProviderStallTest {
    private var fileSeq = 0
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tempFiles = mutableListOf<File>()

    /** Registers the stallable test provider and starts from an empty staging directory. */
    @Before
    fun setUp() {
        Robolectric.setupContentProvider(StallablePickProvider::class.java, STALL_AUTHORITY)
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Releases any waiting latches and temporary files created by the test. */
    @After
    fun tearDown() {
        StallablePickProvider.releaseAll()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** A wedged document provider times out cleanly, clears isPreparing, shows feedback, and unblocks later picks. */
    @Test
    fun stalledDocumentProviderTimesOutClearsPreparingAndUnblocksNextAttachment() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, owner ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val stalledUri = registerEntry("stalled.txt", "text/plain", "slow".toByteArray(), entered, release)
            val healthyUri = registerEntry("healthy.txt", "text/plain", "fast".toByteArray())

            owner.updateInputs(emptyList(), listOf(stalledUri), ACCOUNT)
            owner.restorePersistedAttachments()
            owner.prepareMissingAttachments()
            entered.await()
            assertTrue(owner.isPreparing)

            app.awaitMutations()
            assertFalse("timed-out document must release isPreparing", owner.isPreparing)
            assertTrue(owner.preparedDocumentAttachments().isEmpty())
            assertEquals(AppText.Resource(R.string.media_file_unreadable), app.transientNotice?.title)
            assertEquals(
                ConversationNoticeDestination(ACCOUNT, controller.group.groupIdHex),
                app.transientNotice?.conversation,
            )

            owner.updateInputs(emptyList(), listOf(stalledUri, healthyUri), ACCOUNT)
            owner.prepareMissingAttachments()
            app.awaitMutations()
            assertFalse(owner.isPreparing)
            assertTrue(
                "subsequent healthy pick must prepare",
                owner.preparedDocumentAttachments().containsKey(healthyUri),
            )
            assertFalse(owner.preparedDocumentAttachments().containsKey(stalledUri))
            release.countDown()
        }

    /** Hung photo and video providers both time out cleanly, clear isPreparing, and allow sibling photos to stage. */
    @Test
    fun stalledPhotoAndVideoProvidersTimeOutAndClearPreparing() =
        withHarness(timeoutMs = SHORT_TIMEOUT_MS) { app, controller, _, owner ->
            val photoEntered = CompletableDeferred<Unit>()
            val photoRelease = CountDownLatch(1)
            val videoEntered = CompletableDeferred<Unit>()
            val videoRelease = CountDownLatch(1)
            val stalledPhotoUri = registerEntry("stalled.png", "image/png", pngBytes(), photoEntered, photoRelease)
            val stalledVideoUri =
                registerEntry("stalled.mp4", "video/mp4", byteArrayOf(1, 2, 3), videoEntered, videoRelease)
            val healthyPhotoUri = registerEntry("healthy.png", "image/png", pngBytes())
            val stalledPhoto = PendingMediaSlot("stalled-photo", stalledPhotoUri)
            val stalledVideo = PendingMediaSlot("stalled-video", stalledVideoUri)
            val healthyPhoto = PendingMediaSlot("healthy-photo", healthyPhotoUri)

            owner.updateInputs(listOf(stalledPhoto, healthyPhoto), emptyList(), ACCOUNT)
            owner.prepareMissingAttachments()
            photoEntered.await()
            app.awaitMutations()
            assertFalse(owner.isPreparing)
            assertTrue(
                "sibling healthy photo must prepare",
                owner.preparedAttachments().containsKey(healthyPhoto.id),
            )
            assertFalse(owner.preparedAttachments().containsKey(stalledPhoto.id))
            assertEquals(AppText.Resource(R.string.toast_couldnt_prepare_image), app.transientNotice?.title)
            assertEquals(
                ConversationNoticeDestination(ACCOUNT, controller.group.groupIdHex),
                app.transientNotice?.conversation,
            )

            owner.updateInputs(listOf(healthyPhoto, stalledVideo), emptyList(), ACCOUNT)
            owner.prepareMissingAttachments()
            videoEntered.await()
            app.awaitMutations()
            assertFalse(owner.isPreparing)
            assertFalse(owner.preparedAttachments().containsKey(stalledVideo.id))
            assertEquals(AppText.Resource(R.string.toast_couldnt_process_video), app.transientNotice?.title)
            photoRelease.countDown()
            videoRelease.countDown()
        }

    /** Removing a stalled document frees Send immediately without waiting for timeout and fences late completion. */
    @Test
    fun removingStalledDocumentImmediatelyClearsPreparingAndFencesLateCompletion() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, _, gateway, owner ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val finished = CompletableDeferred<Unit>()
            val stalledUri =
                registerEntry("blocked.txt", "text/plain", "late".toByteArray(), entered, release, finished)
            val healthyUri = registerEntry("next.txt", "text/plain", "ok".toByteArray())

            owner.updateInputs(emptyList(), listOf(stalledUri), ACCOUNT)
            owner.restorePersistedAttachments()
            owner.prepareMissingAttachments()
            entered.await()
            assertTrue(owner.isPreparing)

            owner.releasePreparedDocument(stalledUri)
            owner.updateInputs(emptyList(), emptyList(), ACCOUNT)
            assertFalse("removing stalled document must immediately free Send", owner.isPreparing)

            owner.updateInputs(emptyList(), listOf(healthyUri), ACCOUNT)
            owner.prepareMissingAttachments()
            app.awaitMutations()
            assertTrue(owner.preparedDocumentAttachments().containsKey(healthyUri))

            release.countDown()
            finished.await()
            testScheduler.runCurrent()
            assertFalse(owner.preparedDocumentAttachments().containsKey(stalledUri))
            assertEquals(1, gateway.current?.mediaAttachments?.size)
            assertTrue(stagedUploadFiles().isEmpty())
        }

    /** Removing a stalled photo frees Send immediately without waiting for timeout and fences late completion. */
    @Test
    fun removingStalledPhotoImmediatelyClearsPreparingAndFencesLateCompletion() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, _, gateway, owner ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val finished = CompletableDeferred<Unit>()
            val stalledUri = registerEntry("blocked.png", "image/png", pngBytes(), entered, release, finished)
            val stalledSlot = PendingMediaSlot("stalled-photo-remove", stalledUri)

            owner.updateInputs(listOf(stalledSlot), emptyList(), ACCOUNT)
            owner.prepareMissingAttachments()
            entered.await()
            assertTrue(owner.isPreparing)

            owner.releasePreparedPhoto(stalledSlot)
            assertFalse("removing stalled photo must immediately free Send", owner.isPreparing)
            app.awaitMutations()

            release.countDown()
            finished.await()
            awaitCondition { app.editorSourceStore.reconcile(emptySet()) == 0 }
            testScheduler.runCurrent()
            assertTrue(owner.preparedAttachments().isEmpty())
            assertNull(gateway.current)
            assertEquals(0, app.editorSourceStore.reconcile(emptySet()))
        }

    /** Checks that a readable photo cannot enter a draft via the fallback during teardown. */
    @Test
    fun photoFallbackCannotWriteDuringAccountTeardown() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, _, gateway, owner ->
            val opened = CompletableDeferred<Unit>()
            val uri = registerEntry("during-wipe.png", "image/png", pngBytes(), entered = opened)
            val slot = PendingMediaSlot("during-wipe", uri)

            app.accountSession.teardownSuppression.suppressing(ACCOUNT) {
                owner.updateInputs(listOf(slot), emptyList(), ACCOUNT)
                owner.prepareMissingAttachments()
                app.awaitMutations()

                assertTrue(opened.isCompleted)
                assertNull(gateway.current)
                assertFalse(owner.preparedAttachments().containsKey(slot.id))
                assertTrue(stagedUploadFiles().isEmpty())
            }
        }

    /** Account switch, remembered-owner replacement, and chat switch while stalled do not hang or leak. */
    @Test
    fun accountSwitchAndChatSwitchWhileProviderStalledDoNotHangOrLeak() =
        withHarness(timeoutMs = LONG_TIMEOUT_MS) { app, controllerA, gateway, ownerA ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val finished = CompletableDeferred<Unit>()
            val stalledUri = registerEntry("chat-a.txt", "text/plain", "a".toByteArray(), entered, release, finished)
            val replacedUri = registerEntry("chat-a-fresh.txt", "text/plain", "fresh".toByteArray())
            val chatBUri = registerEntry("chat-b.txt", "text/plain", "b".toByteArray())

            ownerA.updateInputs(emptyList(), listOf(stalledUri), ACCOUNT)
            ownerA.restorePersistedAttachments()
            ownerA.prepareMissingAttachments()
            entered.await()
            assertTrue(ownerA.isPreparing)

            // Account switch cancels in-flight preparation immediately.
            ownerA.updateInputs(emptyList(), emptyList(), OTHER_ACCOUNT)
            assertFalse(ownerA.isPreparing)

            // Replacing the remembered owner on the same chat must not hang or inherit ownerA's late result.
            ownerA.dispose()
            val ownerAReplaced =
                ConversationMediaDraftState(
                    app,
                    controllerA,
                    context,
                    backgroundScope,
                    PhotoEditorMessages("", "", "", ""),
                    providerReadTimeoutMs = LONG_TIMEOUT_MS,
                )
            ownerAReplaced.updateInputs(emptyList(), listOf(replacedUri), ACCOUNT)
            ownerAReplaced.restorePersistedAttachments()
            ownerAReplaced.prepareMissingAttachments()
            app.awaitMutations()
            assertFalse(ownerAReplaced.isPreparing)
            assertTrue(ownerAReplaced.preparedDocumentAttachments().containsKey(replacedUri))

            // Chat switch to a new conversation must not hang behind chat A's stalled provider.
            val groupB = conversationTimelineTestGroup().copy(groupIdHex = "b".repeat(64))
            val controllerB = ConversationController(app, initialGroup = groupB, startOnConstruction = false)
            val ownerB =
                ConversationMediaDraftState(
                    app,
                    controllerB,
                    context,
                    backgroundScope,
                    PhotoEditorMessages("", "", "", ""),
                    providerReadTimeoutMs = LONG_TIMEOUT_MS,
                )
            try {
                ownerB.updateInputs(emptyList(), listOf(chatBUri), ACCOUNT)
                ownerB.restorePersistedAttachments()
                ownerB.prepareMissingAttachments()
                app.awaitMutations()
                assertFalse(ownerB.isPreparing)
                assertTrue(ownerB.preparedDocumentAttachments().containsKey(chatBUri))

                release.countDown()
                finished.await()
                testScheduler.runCurrent()
                assertTrue(ownerA.preparedDocumentAttachments().isEmpty())
                assertFalse(ownerAReplaced.preparedDocumentAttachments().containsKey(stalledUri))
                assertFalse(ownerB.preparedDocumentAttachments().containsKey(stalledUri))
                assertNotNull(gateway.current)
            } finally {
                ownerAReplaced.dispose()
                controllerB.onCleared()
            }
        }

    /** A wedged read that ignores interrupts still times out on schedule and cleans up any late temporary file. */
    @Test
    fun uninterruptibleProviderReadStillTimesOutAndCleansUpLateFile() =
        runTest {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val cleanedUp = CountDownLatch(1)
            val lateFile = File(context.cacheDir, "late-provider-${fileSeq++}.part").apply { writeText("temp") }
            tempFiles += lateFile

            val result =
                runBoundedProviderRead(
                    timeoutMs = SHORT_TIMEOUT_MS,
                    onAbandoned = { file ->
                        file.delete()
                        cleanedUp.countDown()
                    },
                ) {
                    entered.countDown()
                    while (!release.awaitUninterruptibly(WAIT_SECONDS)) Unit
                    lateFile
                }

            assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(ProviderReadResult.TimedOut, result)
            release.countDown()
            assertTrue("abandoned late file must be cleaned up", cleanedUp.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertFalse("late temp file must be deleted", lateFile.exists())
        }

    /** Builds one isolated app, controller, gateway, and draft state with an injectable provider timeout. */
    private fun withHarness(
        timeoutMs: Long,
        block: suspend TestScope.(
            WhiteNoiseAppState,
            ConversationController,
            InMemoryMessageDraftGateway,
            ConversationMediaDraftState,
        ) -> Unit,
    ) = runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val gateway = InMemoryMessageDraftGateway()
        val repository = MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), dispatcher)
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = ACCOUNT,
                messageDraftRepository = repository,
            )
        val group = conversationTimelineTestGroup().copy(groupIdHex = "a".repeat(64))
        val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
        val owner =
            ConversationMediaDraftState(
                app,
                controller,
                context,
                backgroundScope,
                PhotoEditorMessages("", "", "", ""),
                providerReadTimeoutMs = timeoutMs,
                providerFirstByteTimeoutMs = timeoutMs,
            )
        try {
            block(app, controller, gateway, owner)
        } finally {
            controller.onCleared()
            withContext(NonCancellable) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
            Dispatchers.resetMain()
        }
    }

    /** Registers one test file in [StallablePickProvider] with optional blocking latches. */
    @Suppress("LongParameterList") // Test fixture helper wiring file metadata and optional stall latches.
    private fun registerEntry(
        name: String,
        mediaType: String,
        bytes: ByteArray,
        entered: CompletableDeferred<Unit>? = null,
        release: CountDownLatch? = null,
        finished: CompletableDeferred<Unit>? = null,
    ): Uri {
        val file = File(context.cacheDir, "stall-${fileSeq++}-$name").apply { writeBytes(bytes) }
        tempFiles += file
        StallablePickProvider.entries[name] = StallableEntry(file, mediaType, entered, release, finished)
        return Uri.parse("content://$STALL_AUTHORITY/$name")
    }

    /** Produces valid minimal PNG bytes for photo staging tests. */
    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** Lists any temporary upload snapshots still present in this process's upload_sources directory. */
    private fun stagedUploadFiles(): List<File> {
        val root = File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES)
        return root.walk().filter(File::isFile).toList()
    }

    /** Joins every currently active app mutation job launched by the draft owner. */
    private suspend fun WhiteNoiseAppState.awaitMutations() {
        requireNotNull(mutationsScope.coroutineContext[Job]).children.toList().joinAll()
    }
}

/** One scripted entry served by [StallablePickProvider]. */
internal data class StallableEntry(
    val file: File,
    val mediaType: String,
    val entered: CompletableDeferred<Unit>? = null,
    val release: CountDownLatch? = null,
    val finished: CompletableDeferred<Unit>? = null,
    val stallOnGetType: Boolean = false,
    val stallOnQuery: Boolean = false,
    val openDelayMs: Long = 0L,
    val getTypeCalls: java.util.concurrent.atomic.AtomicInteger? = null,
)

/** ContentProvider that can deterministically stall `getType`, `query`, or `openFile` on test latches. */
internal class StallablePickProvider : ContentProvider() {
    /** No-op creation; entries are configured per test through the companion map. */
    override fun onCreate(): Boolean = true

    /** Returns the scripted MIME type for the entry, optionally stalling when scripted to simulate wedged IPC. */
    override fun getType(uri: Uri): String? {
        val entry = entries[uri.lastPathSegment] ?: return null
        entry.getTypeCalls?.incrementAndGet()
        if (entry.stallOnGetType) awaitEntryRelease(entry)
        return entry.mediaType
    }

    /** Returns display name and size metadata for the entry, optionally stalling on query IPC. */
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val entry = entries[uri.lastPathSegment] ?: return null
        if (entry.stallOnQuery) awaitEntryRelease(entry)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(
                columns.map { column ->
                    when (column) {
                        OpenableColumns.DISPLAY_NAME -> uri.lastPathSegment
                        OpenableColumns.SIZE -> entry.file.length()
                        else -> null
                    }
                },
            )
        }
    }

    /** Signals entry, optionally delays or blocks across interrupts, then opens the file. */
    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor? {
        val entry = entries[uri.lastPathSegment] ?: return null
        if (entry.openDelayMs > 0L) Thread.sleep(entry.openDelayMs)
        if (!entry.stallOnGetType && !entry.stallOnQuery) awaitEntryRelease(entry)
        return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** Marks entry entered, blocks on its release latch ignoring interrupts, and signals completion. */
    private fun awaitEntryRelease(entry: StallableEntry) {
        entry.entered?.complete(Unit)
        entry.release?.let { latch ->
            try {
                latch.awaitUninterruptibly(WAIT_SECONDS)
            } finally {
                entry.finished?.complete(Unit)
            }
        }
    }

    /** Read-only provider. */
    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    /** Read-only provider. */
    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    /** Read-only provider. */
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        val entries = mutableMapOf<String, StallableEntry>()

        /** Releases every latched entry and clears the map between tests. */
        fun releaseAll() {
            entries.values.forEach { it.release?.countDown() }
            entries.clear()
        }
    }
}

/** Waits on [this] latch up to [timeout] in [unit], ignoring interrupts to simulate an uninterruptible provider. */
internal fun CountDownLatch.awaitUninterruptibly(
    timeout: Long,
    unit: TimeUnit = TimeUnit.SECONDS,
): Boolean {
    val deadline = System.nanoTime() + unit.toNanos(timeout)
    var done = false
    var expired = false
    while (!done && !expired) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) {
            expired = true
        } else {
            try {
                done = await(remaining, TimeUnit.NANOSECONDS)
                if (!done) expired = true
            } catch (_: InterruptedException) {
                // Simulate a wedged provider that ignores thread interruption.
            }
        }
    }
    return done
}

/** Polls [predicate] briefly on real wall time for background local-cleanup executors to finish. */
internal fun awaitCondition(
    timeoutMs: Long = 3_000L,
    predicate: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    var met = predicate()
    while (!met && System.nanoTime() < deadline) {
        Thread.sleep(10L)
        met = predicate()
    }
    return met
}

internal const val STALL_AUTHORITY = "dev.ipf.whitenoise.test.stalledpicks"
private const val ACCOUNT = "account"
private const val OTHER_ACCOUNT = "other-account"
private const val SHORT_TIMEOUT_MS = 400L
private const val LONG_TIMEOUT_MS = 10_000L
internal const val WAIT_SECONDS = 5L

/** A provider limit that still ends quickly but gives a read's thread time to start on a slow machine. */
internal const val PATIENT_TIMEOUT_MS = 2_000L
private const val HARNESS_TIMEOUT_SECONDS = 15L
