package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaDownloadResultFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.DiskByteCacheLease
import dev.ipf.whitenoise.android.media.UnverifiedForwardException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

/** Forward materialization reads MarmotKit's retained source copy before the network, then downloads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ForwardRetainedSourceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val downloads = AtomicInteger(0)

    @Suppress("UNCHECKED_CAST")
    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "downloadMedia" -> {
                    downloads.incrementAndGet()
                    MediaDownloadResultFfi(
                        plaintext = DOWNLOADED,
                        fileName = "notes.txt",
                        mediaType = "text/plain",
                        sizeBytes = DOWNLOADED.size.toULong(),
                        verification = verifiedTestText("notes.txt"),
                    )
                }
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "toString" -> "ForwardRetainedSourceMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else ->
                    if (arguments?.lastOrNull() is Continuation<*>) {
                        error("Unexpected Marmot call: ${method.name}")
                    } else {
                        throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                    }
            }
        } as MarmotInterface

    private data class Recorded(
        val phase: PerformancePhase,
        val result: PerformanceResult,
        val layer: PerformanceLayer,
    )

    /** The whole-file read of a retained lease must not run on the main thread a forward session starts on. */
    @Test
    fun retainedLeaseIsCopiedOffTheMainThreadAndReleased() {
        val lease = RecordingLease(DOWNLOADED)
        val bytes = runBlocking { readRetainedForwardPlaintext { lease } }
        assertArrayEquals(DOWNLOADED, bytes?.bytes)
        val copyThread = checkNotNull(lease.copiedOn) { "the lease was never copied" }
        assertTrue("the lease was copied on the main thread", copyThread !== Looper.getMainLooper().thread)
        assertTrue("the lease was not released", lease.closed)
    }

    /** Non-decodable content can travel only as a generic file, with no sender-provided preview metadata. */
    @Test
    fun unrecognizedVideoForwardsOnlyAsOpaqueBytes() {
        val verdict =
            verifiedTestText("clip.webm").copy(
                kind = AttachmentKindFfi.UNKNOWN,
                declaredMediaType = "video/webm",
                declaredMatch = AttachmentDeclaredMatchFfi.UNRECOGNIZED,
            )
        val lease = RecordingLease(DOWNLOADED, verification = verdict)
        val source = runBlocking { readRetainedForwardPlaintext { lease } }
        val reference = reference().copy(mediaType = "video/webm", dim = "42x42", thumbhash = "fake")
        val prepared = checkNotNull(source).prepare(reference)
        assertEquals("application/octet-stream", prepared.mediaType)
        assertEquals("clip.webm", prepared.fileName)
        assertNull(prepared.dim)
        assertNull(prepared.thumbhash)
        assertArrayEquals(DOWNLOADED, prepared.plaintextBytes)
    }

    /** A recorded voice note is MP4 to MDK. Forwarding it as `video/mp4` would show the recipient a video. */
    @Test
    fun verifiedVoiceNoteForwardsAsAudio() {
        val verdict =
            AttachmentVerificationFfi(
                AttachmentKindFfi.MP4,
                "audio/mp4",
                AttachmentDeclaredMatchFfi.MATCHES,
                AttachmentOpenClassFfi.MEDIA,
                "voice.mp4",
            )
        val lease = RecordingLease(DOWNLOADED, verification = verdict)
        val source = runBlocking { readRetainedForwardPlaintext { lease } }
        val prepared = checkNotNull(source).prepare(reference().copy(fileName = "voice.m4a", mediaType = "audio/mp4"))
        assertEquals("audio/mp4", prepared.mediaType)
        assertEquals("voice.m4a", prepared.fileName)

        val video = verdict.copy(declaredMediaType = "video/mp4")
        val clip = ForwardPlaintext(DOWNLOADED, video).prepare(reference().copy(mediaType = "video/mp4"))
        assertEquals("video/mp4", clip.mediaType)
        assertEquals("voice.mp4", clip.fileName)
    }

    /** An unavailable verdict, a mismatch and active content all stop before any copy or network fallback. */
    @Test
    fun unsafeRetainedFilesNeverFallBackToANetworkDownload() {
        val appState = appState()
        val file = verifiedTestText("unsafe.txt")
        val mismatch = file.copy(declaredMatch = AttachmentDeclaredMatchFfi.DIFFERS)
        val active = file.copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)
        for (verification in listOf(null, mismatch, active)) {
            val lease = RecordingLease(DOWNLOADED, verification = verification)
            val failure =
                runCatching {
                    await(
                        appState.mutationsScope.async {
                            appState.materializeAttachmentPlaintextIsolated(request(), reference()) {
                                readRetainedForwardPlaintext { lease }
                            }
                        },
                    )
                }.exceptionOrNull()
            assertTrue(failure is UnverifiedForwardException)
            assertTrue(lease.closed)
            assertNull(lease.copiedOn)
            assertEquals(0, downloads.get())
        }
    }

    /** A retained lease above the forward's cap fails as a too-large forward before any copy and is still released. */
    @Test
    fun retainedLeaseAboveTheCapIsRejectedBeforeAnyCopyAndReleased() {
        val lease = RecordingLease(DOWNLOADED)
        val failure =
            runCatching { runBlocking { readRetainedForwardPlaintext(maxBytes = DOWNLOADED.size - 1L) { lease } } }
                .exceptionOrNull()
        assertTrue("the over-cap lease was not rejected: $failure", failure is ForwardPayloadTooLargeException)
        assertNull("an over-cap lease was copied", lease.copiedOn)
        assertTrue("the rejected lease was not released", lease.closed)
    }

    /** An absent lease reads as null, and a copy that fails still releases the lease. */
    @Test
    fun absentOrFailingRetainedLeaseIsNullOrReleased() {
        assertNull(runBlocking { readRetainedForwardPlaintext { null } })
        val failing = RecordingLease(DOWNLOADED, failCopy = true)
        runCatching { runBlocking { readRetainedForwardPlaintext { failing } } }
        assertTrue("a failed copy left the lease open", failing.closed)
    }

    /** Records the thread that copied it and whether it was closed, like the lease the viewer reads. */
    private class RecordingLease(
        private val bytes: ByteArray,
        private val failCopy: Boolean = false,
        override val verification: AttachmentVerificationFfi? = verifiedTestText("notes.txt"),
    ) : AttachmentPlaintext {
        @Volatile var copiedOn: Thread? = null

        @Volatile var closed = false

        override val size: Long = bytes.size.toLong()

        /** Notes the copying thread, then streams the bytes or fails as scripted. */
        override fun copyTo(output: OutputStream) {
            copiedOn = Thread.currentThread()
            check(!failCopy) { "scripted copy failure" }
            output.write(bytes)
        }

        override fun close() {
            closed = true
        }
    }

    /** A retained copy is served without any network download and the lookup is attributed to MarmotKit. */
    @Test
    fun retainedSourceIsReadFromNativeRetentionInsteadOfDownloading() {
        val appState = appState()
        val events = mutableListOf<Recorded>()
        val diagnostics = diagnostics(events)
        val retained = byteArrayOf(9, 8, 7)
        val plaintext =
            await(
                appState.mutationsScope.async {
                    appState.materializeAttachmentPlaintextIsolated(request(), reference(), diagnostics) {
                        ForwardPlaintext(retained)
                    }
                },
            )
        assertArrayEquals(retained, plaintext.bytes)
        assertEquals(0, downloads.get())
        assertEquals(
            listOf(Recorded(PerformancePhase.FORWARD_SOURCE_LOOKUP, PerformanceResult.SUCCESS, PerformanceLayer.MDK)),
            events,
        )
    }

    /** With no cached or retained copy the forward still downloads, and the lookup closes as a miss. */
    @Test
    fun missingSourceFallsBackToTheNativeDownload() {
        val appState = appState()
        val events = mutableListOf<Recorded>()
        val diagnostics = diagnostics(events)
        val plaintext =
            await(
                appState.mutationsScope.async {
                    appState.materializeAttachmentPlaintextIsolated(request(), reference(), diagnostics) { null }
                },
            )
        assertArrayEquals(DOWNLOADED, plaintext.bytes)
        assertEquals(1, downloads.get())
        assertEquals(
            listOf(
                Recorded(PerformancePhase.FORWARD_SOURCE_LOOKUP, PerformanceResult.PENDING, PerformanceLayer.STORAGE),
                Recorded(
                    PerformancePhase.FORWARD_SOURCE_DOWNLOAD_START,
                    PerformanceResult.PENDING,
                    PerformanceLayer.MDK,
                ),
                Recorded(
                    PerformancePhase.FORWARD_SOURCE_DOWNLOAD_RETURN,
                    PerformanceResult.SUCCESS,
                    PerformanceLayer.MDK,
                ),
            ),
            events,
        )
    }

    /** A failing retained read never fails the forward; it falls back to the download. */
    @Test
    fun failingRetainedReadFallsBackToTheNativeDownload() {
        val appState = appState()
        val plaintext =
            await(
                appState.mutationsScope.async {
                    appState.materializeAttachmentPlaintextIsolated(request(), reference()) {
                        error("retained read failed")
                    }
                },
            )
        assertArrayEquals(DOWNLOADED, plaintext.bytes)
        assertEquals(1, downloads.get())
    }

    /** An over-cap retained source ends the forward as too large without ever downloading the same attachment. */
    @Test
    fun overCapRetainedSourceFailsTheForwardWithoutDownloading() {
        val appState = appState()
        val lease = RecordingLease(DOWNLOADED)
        val failure =
            runCatching {
                await(
                    appState.mutationsScope.async {
                        appState.materializeAttachmentPlaintextIsolated(request(), reference()) {
                            readRetainedForwardPlaintext(maxBytes = DOWNLOADED.size - 1L) { lease }
                        }
                    },
                )
            }.exceptionOrNull()
        assertTrue("not rejected as too large: $failure", failure is ForwardPayloadTooLargeException)
        assertEquals("an over-cap retained source was downloaded", 0, downloads.get())
        assertNull("an over-cap lease was copied", lease.copiedOn)
        assertTrue("the rejected lease was not released", lease.closed)
    }

    /** A file-backed retained lease never calls File.length() on Main and still rejects over-cap files off Main. */
    @Test
    fun fileBackedRetainedLeaseReadsSizeOffMainAndRejectsOverCap() {
        val withinCap = SizeRecordingFile(File.createTempFile("forward-fit", ".lease", context.cacheDir).path)
        withinCap.writeBytes(DOWNLOADED)
        val withinCapResult =
            runBlocking {
                readRetainedForwardPlaintext {
                    AttachmentPlaintext.Lease(DiskByteCacheLease(withinCap), verifiedTestText("notes.txt"))
                }
            }
        assertArrayEquals(DOWNLOADED, withinCapResult?.bytes)
        assertTrue(
            "Lease.size ran on the main thread",
            withinCap.lengthThreads.all { it !== Looper.getMainLooper().thread },
        )
        assertTrue("Lease file was not released", !withinCap.exists())

        val overCap = SizeRecordingFile(File.createTempFile("forward-big", ".lease", context.cacheDir).path)
        overCap.writeBytes(DOWNLOADED)
        val failure =
            runCatching {
                runBlocking {
                    readRetainedForwardPlaintext(maxBytes = DOWNLOADED.size - 1L) {
                        AttachmentPlaintext.Lease(DiskByteCacheLease(overCap), verifiedTestText("notes.txt"))
                    }
                }
            }.exceptionOrNull()
        assertTrue("over-cap file lease was not rejected: $failure", failure is ForwardPayloadTooLargeException)
        assertTrue(
            "Over-cap Lease.size ran on the main thread",
            overCap.lengthThreads.all { it !== Looper.getMainLooper().thread },
        )
        assertTrue("Over-cap lease file was not released", !overCap.exists())
    }

    private class SizeRecordingFile(
        path: String,
    ) : File(path) {
        val lengthThreads = java.util.concurrent.CopyOnWriteArrayList<Thread>()

        override fun length(): Long {
            lengthThreads += Thread.currentThread()
            return super.length()
        }
    }

    /** Builds a diagnostics owner whose recorder appends only phase, result and layer. */
    private fun diagnostics(events: MutableList<Recorded>): ForwardDiagnostics =
        requireNotNull(
            ForwardDiagnostics.begin(
                nowMs = { 0L },
                begin = {
                    PerformanceTrace(
                        PerformanceOperation.MESSAGE_FORWARD,
                        sessionGeneration = 1L,
                        operationId = 1L,
                        startedAtMs = 0L,
                    )
                },
                record = { _, phase, _, _, result, layer, _ -> events += Recorded(phase, result, layer) },
            ),
        )

    /** Pumps the main looper until the main-confined materialization finishes. */
    private fun <T> await(
        deferred: Deferred<T>,
        timeoutMillis: Long = 20_000,
    ): T {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (deferred.isCompleted) return deferred.getCompleted()
            Thread.sleep(5)
        }
        error("materialization did not finish")
    }

    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account()),
            activeAccountRef = ACCOUNT,
        ).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }

    private fun account() = stateBAccount(ACCOUNT, "ab".repeat(32))

    /** The forward's source request, without a source id, exactly as the production transport builds it. */
    private fun request() = AttachmentTransferRequest(ACCOUNT, SOURCE_GROUP, SOURCE_MESSAGE, 0)

    private fun reference() =
        MediaAttachmentReferenceFfi(
            locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://media.example/notes.txt")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = "notes.txt",
            mediaType = "text/plain",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 4uL,
            dim = null,
            thumbhash = null,
        )

    private companion object {
        const val ACCOUNT = "forward-retained-account"
        const val SOURCE_GROUP = "f1e2d3c4b5a69788"
        const val SOURCE_MESSAGE = "0f1e2d3c4b5a6978"
        val DOWNLOADED = byteArrayOf(1, 2, 3, 4)
    }
}
