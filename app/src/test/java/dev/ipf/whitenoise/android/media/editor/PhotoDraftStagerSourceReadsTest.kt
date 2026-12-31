package dev.ipf.whitenoise.android.media.editor

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.MediaQuality
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Issue #5965: every encrypted-store read decrypts the whole photo through the Keystore key, so preparing a pick
 * must work from the bytes it just stored instead of reading them back. Issue #5944: inspecting a photo is a full
 * trip to the isolated decoder, so the render reuses the inspection staging already made of the same bytes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class PhotoDraftStagerSourceReadsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val payloads = CountingEditorPayloads()
    private val sources =
        EditorSourceStore(
            payloads = payloads,
            records = InMemoryEditorStrings(),
            newId = { "lease-${payloads.values.size}" },
        )
    private val gateway = InMemoryMessageDraftGateway()
    private val dispatcher = UnconfinedTestDispatcher()
    private val sessions = EditorSessionStore(InMemoryEditorStrings())
    private val stager = photoStager(dispatcher)

    /** Uses the same source store with the dispatcher supplied by the test. */
    private fun photoStager(io: CoroutineDispatcher): PhotoDraftStager =
        PhotoDraftStager(
            contentResolver = app.contentResolver,
            sources = sources,
            sessions = sessions,
            renderer =
                PhotoEditorRenderer(
                    renderDispatcher = dispatcher,
                    memoryBudgetBytes = { Long.MAX_VALUE },
                ),
            drafts = MessageDraftRepository(gateway, sessions, io),
            ioDispatcher = io,
        )

    /** Starts every test with no registered picker streams. */
    @Before
    fun resetResolver() = ShadowContentResolver.reset()

    /** Leaves no registered picker streams behind for later tests. */
    @After
    fun clearResolver() = ShadowContentResolver.reset()

    /** A new pick stores its source once and prepares it without reading the store back. */
    @Test
    fun newPickStoresOnceAndReadsNothingBack() =
        runTest {
            val uri = register("new", pngBytes())

            val staged = stager.stage(uri, "slot-a", ACCOUNT, GROUP, MediaQuality.Standard)

            assertTrue(staged is PhotoDraftStageResult.Success)
            assertEquals(1, payloads.puts)
            assertEquals(0, payloads.gets)
        }

    /** Picking the same photo into another slot shares its stored source and still reads nothing back. */
    @Test
    fun repeatedPhotoInANewSlotSharesItsSourceAndReadsNothingBack() =
        runTest {
            val uri = register("repeated", pngBytes())

            val first = stager.stage(uri, "slot-a", ACCOUNT, GROUP, MediaQuality.Standard)
            val second = stager.stage(uri, "slot-b", ACCOUNT, GROUP, MediaQuality.Standard)

            val firstLease = (first as PhotoDraftStageResult.Success).photo.sourceLeaseId
            assertEquals(firstLease, (second as PhotoDraftStageResult.Success).photo.sourceLeaseId)
            assertEquals(2, sources.lease(firstLease)?.references)
            assertEquals(1, payloads.puts)
            assertEquals(0, payloads.gets)
        }

    /** Runs two picks while the encrypted source write holds its store lock and checks composer responsiveness. */
    @Test
    fun aSecondPickDoesNotBlockTheComposerDuringAnEncryptedWrite() =
        runBlocking {
            val firstWrite = CompletableDeferred<Unit>()
            val allowWrite = CountDownLatch(1)
            val secondAtReservation = CompletableDeferred<Unit>()
            val bytes = pngBytes()
            val firstUri = register("held-write", bytes)
            val secondUri = register("second-pick", bytes)
            val stager = photoStager(Dispatchers.IO)
            payloads.beforePut = {
                firstWrite.complete(Unit)
                check(allowWrite.await(10, TimeUnit.SECONDS)) { "The test did not release the encrypted write" }
            }
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { composer ->
                val first =
                    launch(composer) {
                        val result = stager.stage(firstUri, "first", ACCOUNT, GROUP, MediaQuality.Standard)
                        assertTrue(result is PhotoDraftStageResult.Success)
                    }
                try {
                    withTimeout(5_000) { firstWrite.await() }
                    var admissions = 0
                    val second =
                        launch(composer) {
                            stager.stage(
                                secondUri,
                                "second",
                                ACCOUNT,
                                GROUP,
                                MediaQuality.Standard,
                                canCommit = {
                                    if (++admissions == 2) secondAtReservation.complete(Unit)
                                    true
                                },
                            )
                        }
                    withTimeout(5_000) {
                        secondAtReservation.await()
                        withContext(composer) { assertEquals(1L, allowWrite.count) }
                    }
                    second.cancel()
                    allowWrite.countDown()
                    second.cancelAndJoin()
                    first.join()
                    assertEquals(1, payloads.puts)
                    assertTrue(sources.reconcileAfterAccountWipe(ACCOUNT, sessions))
                } finally {
                    allowWrite.countDown()
                }
            }
        }

    /** A slot already in the draft recovers its editor source with one read, as before. */
    @Test
    fun restagingACommittedSlotReadsItsSourceOnce() =
        runTest {
            val uri = register("committed", pngBytes())
            stager.stage(uri, "slot-a", ACCOUNT, GROUP, MediaQuality.Standard)

            val restaged = stager.stage(uri, "slot-a", ACCOUNT, GROUP, MediaQuality.Standard)

            assertTrue((restaged as PhotoDraftStageResult.Success).photo.restoredFromNative)
            assertEquals(1, payloads.puts)
            assertEquals(1, payloads.gets)
        }

    /** A pick cancelled while its source is read neither reads the store back nor keeps the source. */
    @Test
    fun cancelledPickReadsNothingBackAndReleasesItsSource() =
        runTest {
            val bytes = pngBytes()
            val uri = Uri.parse("content://photo-editor/cancelled")
            lateinit var pick: Job
            shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
                pick.cancel()
                ByteArrayInputStream(bytes)
            }

            pick = launch { stager.stage(uri, "slot-a", ACCOUNT, GROUP, MediaQuality.Standard) }
            pick.join()

            assertTrue(pick.isCancelled)
            assertEquals(0, payloads.gets)
            assertTrue(payloads.values.isEmpty())
            assertNull(gateway.current)
        }

    /** A photo the store could not keep still fails, although its bytes were in memory. */
    @Test
    fun pickTheStoreCannotKeepStillFails() =
        runTest {
            payloads.failPuts = true
            val uri = register("unstored", pngBytes())

            val staged = stager.stage(uri, "slot-a", ACCOUNT, GROUP, MediaQuality.Standard)

            assertEquals(PhotoDraftStageResult.SourceUnavailable, staged)
            assertNull(gateway.current)
        }

    /** Each rendered pick is inspected once, and never through the inspection of another pick. */
    @Test
    fun everyRenderedPickIsInspectedOnce() =
        runTest {
            val wide = pngBytes(width = 80, height = 60)
            val tall = pngBytes(width = 40, height = 90)
            val inspected = mutableListOf<ByteArray>()
            IsolatedMediaDecoder.installTestTransport(
                object : MediaDecodeTransport by TestMediaDecodeTransport {
                    /** Records the photo it is asked about, then answers like the plain test codec. */
                    override fun inspect(bytes: ByteArray): ImageInspection? {
                        inspected += bytes
                        return TestMediaDecodeTransport.inspect(bytes)
                    }
                },
            )
            try {
                val dimensions =
                    listOf("wide" to wide, "tall" to tall).map { (name, bytes) ->
                        val staged = stager.stage(register(name, bytes), name, ACCOUNT, GROUP, MediaQuality.Standard)
                        (staged as PhotoDraftStageResult.Success).photo.attachment.dim
                    }

                assertEquals(listOf("80x60", "40x90"), dimensions)
                assertEquals(listOf(wide.size, tall.size), inspected.map { it.size })
            } finally {
                IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
            }
        }

    /** Serves [bytes] at a fresh picker URI named [path]. */
    private fun register(
        path: String,
        bytes: ByteArray,
    ): Uri {
        val uri = Uri.parse("content://photo-editor/$path")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
        return uri
    }

    /** A small PNG every quality can prepare. */
    private fun pngBytes(
        width: Int = 80,
        height: Int = 60,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xFF336699.toInt())
            ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group"
    }
}

/** [InMemoryEditorPayloads] that counts the encrypted writes and reads a real store pays a Keystore pass for. */
private class CountingEditorPayloads : EditorEncryptedPayloadStore {
    private val delegate = InMemoryEditorPayloads()
    val values: Map<String, ByteArray> get() = delegate.values
    var puts = 0
    var gets = 0
    var failPuts = false
    var beforePut = {}

    /** Prepares the in-memory delegate. */
    override fun prepare() = delegate.prepare()

    /** Answers from the index without counting a read, as the disk store does. */
    override fun contains(key: String): Boolean = delegate.contains(key)

    /** Counts one decrypting read, then returns the stored copy. */
    override fun get(key: String): ByteArray? {
        gets += 1
        return delegate.get(key)
    }

    /** Counts one encrypting write, which fails while [failPuts] is set. */
    override fun put(
        key: String,
        bytes: ByteArray,
    ): Boolean {
        beforePut()
        puts += 1
        return !failPuts && delegate.put(key, bytes)
    }

    /** Removes the stored payload. */
    override fun remove(key: String): Boolean = delegate.remove(key)

    /** Forwards retention to the same payload store used by the staged writes. */
    override fun retainOnly(keys: Set<String>): Boolean = delegate.retainOnly(keys)

    /** Removes every stored payload. */
    override fun clear() = delegate.clear()
}
