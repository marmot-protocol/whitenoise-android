package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.state.ConversationController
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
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

/**
 * Composer provider reads give a slow cloud open its own longer limit, keep the idle limit for a stream that stops
 * after it started, and count each photo's source bytes until it commits (#5847 review).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerProviderReadLimitsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tempFiles = mutableListOf<File>()

    /** Registers the scripted provider and starts from an empty staging directory. */
    @Before
    fun setUp() {
        Robolectric.setupContentProvider(StallablePickProvider::class.java, STALL_AUTHORITY)
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** Releases held provider calls and removes the files the test wrote. */
    @After
    fun tearDown() {
        StallablePickProvider.releaseAll()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        File(context.cacheDir, MediaCacheDirs.UPLOAD_SOURCES).deleteRecursively()
    }

    /** A provider that downloads inside its open for longer than the idle limit still attaches a photo and a file. */
    @Test
    fun slowCloudOpenWithinFirstByteLimitStillAttaches() =
        withOwner(idleTimeoutMs = IDLE_TIMEOUT_MS) { app, owner ->
            val photo = PendingMediaSlot("slow-photo", register("slow.png", "image/png", pngBytes(), SLOW_OPEN_MS))
            val document = register("slow.txt", "text/plain", "cloud file".toByteArray(), SLOW_OPEN_MS)

            owner.updateInputs(listOf(photo), listOf(document), ACCOUNT)
            owner.restorePersistedAttachments()
            owner.prepareMissingAttachments()
            app.awaitMutations()

            assertTrue("a slow open must still prepare the photo", owner.preparedAttachments().containsKey(photo.id))
            val documents = owner.preparedDocumentAttachments()
            assertTrue("a slow open must still prepare the file", documents.containsKey(document))
            assertNull("a slow open is not a failure", app.transientNotice)
        }

    /** A stream that delivered bytes and then stops times out at the idle limit, not the first-byte limit. */
    @Test
    fun streamThatStopsAfterStartingTimesOutAtIdleLimit() =
        runBlocking {
            val release = CountDownLatch(1)
            val started = System.nanoTime()
            val result =
                runBoundedProviderRead(
                    timeoutMs = IDLE_TIMEOUT_MS,
                    firstByteTimeoutMs = IDLE_TIMEOUT_MS * FIRST_BYTE_MULTIPLE_IN_TEST,
                ) { handle ->
                    handle.beginOpen()
                    handle.markByteRead()
                    release.awaitUninterruptibly(WAIT_SECONDS)
                }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            release.countDown()

            assertEquals(ProviderReadResult.TimedOut, result)
            assertTrue("a started stream must stop at the idle limit, took $elapsedMs ms", elapsedMs < IDLE_BOUND_MS)
        }

    /** Before the first byte the read waits past the idle limit, and a later byte ends that longer wait. */
    @Test
    fun openWaitsPastIdleLimitUntilFirstByte() =
        runBlocking {
            val result =
                runBoundedProviderRead(
                    timeoutMs = IDLE_TIMEOUT_MS,
                    firstByteTimeoutMs = IDLE_TIMEOUT_MS * FIRST_BYTE_MULTIPLE_IN_TEST,
                ) { handle ->
                    handle.beginOpen()
                    Thread.sleep(SLOW_OPEN_MS)
                    handle.markByteRead()
                    "opened"
                }

            assertEquals(ProviderReadResult.Completed("opened"), result)
        }

    /** A provider call outside an open, such as a type or size query, keeps the idle limit. */
    @Test
    fun stalledQueryOutsideAnOpenKeepsIdleLimit() =
        runBlocking {
            val release = CountDownLatch(1)
            val started = System.nanoTime()
            val result =
                runBoundedProviderRead(
                    timeoutMs = IDLE_TIMEOUT_MS,
                    firstByteTimeoutMs = IDLE_TIMEOUT_MS * FIRST_BYTE_MULTIPLE_IN_TEST,
                ) { release.awaitUninterruptibly(WAIT_SECONDS) }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            release.countDown()

            assertEquals(ProviderReadResult.TimedOut, result)
            assertTrue("a stalled query must stop at the idle limit, took $elapsedMs ms", elapsedMs < IDLE_BOUND_MS)
        }

    /**
     * Photos behind a stalled first photo reserve their source bytes until they commit, so only as many as the
     * budget holds are read into memory, and every photo still commits once the first one is released.
     */
    @Test
    fun photosBehindStalledFirstPhotoStayWithinByteBudget() {
        val bytes = pngBytes()
        withOwner(idleTimeoutMs = LONG_TIMEOUT_MS, maxPendingCommitBytes = bytes.size * 2L) { app, owner ->
            val headEntered = CompletableDeferred<Unit>()
            val releaseHead = CountDownLatch(1)
            val head = PendingMediaSlot("head", register("head.png", "image/png", bytes, 0L, headEntered, releaseHead))
            val followerEntries = (1..FOLLOWERS).map { CompletableDeferred<Unit>() }
            val followers =
                followerEntries.mapIndexed { index, entered ->
                    val uri = register("follower-$index.png", "image/png", bytes, 0L, entered)
                    PendingMediaSlot("follower-$index", uri)
                }

            owner.updateInputs(listOf(head) + followers, emptyList(), ACCOUNT)
            owner.prepareMissingAttachments()
            headEntered.await()
            repeat(SETTLE_STEPS) { withContext(Dispatchers.IO) { Thread.sleep(SETTLE_STEP_MS) } }

            val read = followerEntries.count { it.isCompleted }
            assertTrue("photos behind a stalled first photo must stop at the byte budget, $read read", read <= 2)

            releaseHead.countDown()
            app.awaitMutations()
            assertEquals(FOLLOWERS + 1, owner.preparedAttachments().size)
        }
    }

    /** Runs [block] against a composer whose reads use [idleTimeoutMs] and the default first-byte limit. */
    private fun withOwner(
        idleTimeoutMs: Long,
        maxPendingCommitBytes: Long = MAX_PENDING_COMMIT_BYTES,
        block: suspend TestScope.(WhiteNoiseAppState, ConversationMediaDraftState) -> Unit,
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
        val group = conversationTimelineTestGroup().copy(groupIdHex = "c".repeat(64))
        val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
        val owner =
            ConversationMediaDraftState(
                app,
                controller,
                context,
                backgroundScope,
                PhotoEditorMessages("", "", "", ""),
                providerReadTimeoutMs = idleTimeoutMs,
                maxPendingCommitBytes = maxPendingCommitBytes,
            )
        try {
            block(app, owner)
        } finally {
            controller.onCleared()
            withContext(NonCancellable) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
            Dispatchers.resetMain()
        }
    }

    /** Registers one provider entry whose open waits [openDelayMs], optionally held on [release]. */
    @Suppress("LongParameterList") // Name, type, body, open delay, and optional entry and release signals.
    private fun register(
        name: String,
        mediaType: String,
        bytes: ByteArray,
        openDelayMs: Long,
        entered: CompletableDeferred<Unit>? = null,
        release: CountDownLatch? = null,
    ): Uri {
        val file = File(context.cacheDir, "limits-$name").apply { writeBytes(bytes) }
        tempFiles += file
        StallablePickProvider.entries[name] =
            StallableEntry(file, mediaType, entered = entered, release = release, openDelayMs = openDelayMs)
        return Uri.parse("content://$STALL_AUTHORITY/$name")
    }

    /** Encodes a small PNG the photo stager accepts. */
    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    /** Joins every app mutation the composer launched. */
    private suspend fun WhiteNoiseAppState.awaitMutations() {
        requireNotNull(mutationsScope.coroutineContext[Job]).children.toList().joinAll()
    }

    private companion object {
        const val ACCOUNT = "account"
        const val IDLE_TIMEOUT_MS = 300L
        const val SLOW_OPEN_MS = 900L
        const val FIRST_BYTE_MULTIPLE_IN_TEST = 8L
        const val IDLE_BOUND_MS = 1_500L
        const val LONG_TIMEOUT_MS = 10_000L
        const val FOLLOWERS = 6
        const val SETTLE_STEPS = 30
        const val SETTLE_STEP_MS = 50L
        const val HARNESS_TIMEOUT_SECONDS = 30L
    }
}
