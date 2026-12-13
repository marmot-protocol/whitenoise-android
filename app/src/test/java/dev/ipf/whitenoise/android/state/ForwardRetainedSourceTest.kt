package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentControlFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.AttachmentTransferSubscription
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaDownloadResultFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

/** Forward materialization reads MarmotKit's retained source copy before the network, then downloads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ForwardRetainedSourceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val downloads = AtomicInteger(0)
    private val nativeExplicitRequests = AtomicInteger(0)
    private val nativeReady = AtomicInteger(0)
    private val nativeCancels = AtomicInteger(0)

    @Volatile
    private var initialNativeState: AttachmentTransferStateFfi = AttachmentTransferStateFfi.NOT_REQUESTED

    @Volatile
    private var suspendNativeTransfer = false

    @Volatile
    private var transferRequested = CompletableDeferred<Unit>()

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
                    )
                }
                "attachmentTransferSnapshot" -> {
                    val state =
                        when {
                            nativeReady.get() > 0 -> AttachmentTransferStateFfi.READY
                            nativeExplicitRequests.get() > 0 -> AttachmentTransferStateFfi.DOWNLOADING
                            else -> initialNativeState
                        }
                    val hasRef = state != AttachmentTransferStateFfi.NOT_REQUESTED
                    AttachmentTransferSnapshotFfi(
                        items =
                            listOf(
                                AttachmentTransferStatusFfi(
                                    reference = if (hasRef) "native-job-id" else null,
                                    state = state,
                                    attempt = 1u,
                                    received =
                                        if (state == AttachmentTransferStateFfi.READY) {
                                            DOWNLOADED.size.toULong()
                                        } else {
                                            0u
                                        },
                                    total = DOWNLOADED.size.toULong(),
                                    retryAt = null,
                                ),
                            ),
                    )
                }
                "requestExplicitAttachment" -> {
                    nativeExplicitRequests.incrementAndGet()
                    if (!suspendNativeTransfer) nativeReady.incrementAndGet()
                    transferRequested.complete(Unit)
                    "native-job-id"
                }
                "controlAttachment" -> {
                    if (arguments?.getOrNull(2) == AttachmentControlFfi.CANCEL) {
                        nativeCancels.incrementAndGet()
                    }
                    true
                }
                "subscribeAttachmentTransfers" -> allocateTransferFeed(suspendForever = suspendNativeTransfer)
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
        assertArrayEquals(DOWNLOADED, bytes)
        val copyThread = checkNotNull(lease.copiedOn) { "the lease was never copied" }
        assertTrue("the lease was copied on the main thread", copyThread !== Looper.getMainLooper().thread)
        assertTrue("the lease was not released", lease.closed)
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

    private class TestTransferFeed : AttachmentTransferSubscription(NoPointer) {
        @Volatile var suspendForever = false

        @Volatile var deliveredInitial = false

        override suspend fun next(): AttachmentTransferSnapshotFfi {
            if (deliveredInitial && suspendForever) awaitCancellation()
            deliveredInitial = true
            return AttachmentTransferSnapshotFfi(
                listOf(
                    AttachmentTransferStatusFfi(
                        reference = null,
                        state = AttachmentTransferStateFfi.NOT_REQUESTED,
                        attempt = 0u,
                        received = 0u,
                        total = null,
                        retryAt = null,
                    ),
                ),
            )
        }

        override fun cancel() = Unit

        override fun close() = Unit
    }

    /** Allocates [TestTransferFeed] without invoking UniFFI's Android SystemCleaner initializer on JVM. */
    private fun allocateTransferFeed(suspendForever: Boolean = false): AttachmentTransferSubscription {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val feed =
            unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(
                field.get(null),
                TestTransferFeed::class.java,
            ) as TestTransferFeed
        feed.suspendForever = suspendForever
        return feed
    }

    /** Records the thread that copied it and whether it was closed, like the lease the viewer reads. */
    private class RecordingLease(
        private val bytes: ByteArray,
        private val failCopy: Boolean = false,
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
                    appState.materializeAttachmentPlaintextIsolated(request(), reference(), diagnostics) { retained }
                },
            )
        assertArrayEquals(retained, plaintext)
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
        assertArrayEquals(DOWNLOADED, plaintext)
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
        assertArrayEquals(DOWNLOADED, plaintext)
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

    /** A missing forward source with a native target uses native transfer instead of legacy downloadMedia. */
    @Test
    fun missingSourceWithNativeTargetUsesNativeExplicitTransferInsteadOfLegacyDownloadMedia() {
        val appState = appState()
        val nativeMessageId = "0f".repeat(32)
        val nativeRequest =
            AttachmentTransferRequest(
                accountRef = ACCOUNT,
                groupIdHex = SOURCE_GROUP,
                messageIdHex = nativeMessageId,
                attachmentIndex = 0,
                sourceMessageIdHex = nativeMessageId,
            )
        val reads = AtomicInteger(0)
        val plaintext =
            await(
                appState.mutationsScope.async {
                    appState.materializeAttachmentPlaintextIsolated(nativeRequest, reference()) {
                        if (reads.incrementAndGet() == 1) null else DOWNLOADED
                    }
                },
            )
        assertArrayEquals(DOWNLOADED, plaintext)
        assertEquals("native explicit transfer must be requested once", 1, nativeExplicitRequests.get())
        assertEquals("legacy downloadMedia must not be called when native transfer succeeds", 0, downloads.get())
    }

    /** Failing to read retained bytes after native READY throws instead of duplicating via downloadMedia. */
    @Test
    fun missingRetainedBytesAfterNativeReadyThrowsWithoutCallingLegacyDownloadMedia() {
        val appState = appState()
        val nativeMessageId = "0e".repeat(32)
        val nativeRequest =
            AttachmentTransferRequest(
                accountRef = ACCOUNT,
                groupIdHex = SOURCE_GROUP,
                messageIdHex = nativeMessageId,
                attachmentIndex = 0,
                sourceMessageIdHex = nativeMessageId,
            )
        val failure =
            runCatching {
                await(
                    appState.mutationsScope.async {
                        appState.materializeAttachmentPlaintextIsolated(nativeRequest, reference()) { null }
                    },
                )
            }.exceptionOrNull()
        assertTrue("expected IOException when retained bytes are missing: $failure", failure is IOException)
        assertEquals("native explicit transfer must be requested once", 1, nativeExplicitRequests.get())
        assertEquals("legacy downloadMedia must not be called when a native target exists", 0, downloads.get())
    }

    /** Cancelling forward preparation releases the native demand it created when no other caller wants it. */
    @Test
    fun cancelledForwardReleasesNativeDemandItCreated() {
        suspendNativeTransfer = true
        val appState = appState()
        val nativeRequest = nativeRequest("0d")
        val job =
            appState.mutationsScope.async {
                appState.materializeAttachmentPlaintextIsolated(nativeRequest, reference()) { null }
            }
        awaitCondition { transferRequested.isCompleted }
        job.cancel()
        awaitCondition { job.isCompleted }
        assertEquals("cancelled forward must cancel the native demand it created", 1, nativeCancels.get())
    }

    /** Timing out forward preparation releases the native demand it created when no other caller wants it. */
    @Test
    fun timedOutForwardReleasesNativeDemandItCreated() {
        suspendNativeTransfer = true
        val appState = appState()
        val nativeRequest = nativeRequest("0c")
        val deferred =
            appState.mutationsScope.async {
                withTimeout(50L) {
                    appState.materializeAttachmentPlaintextIsolated(nativeRequest, reference()) { null }
                }
            }
        awaitCondition { transferRequested.isCompleted }
        awaitCondition {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            deferred.isCompleted
        }
        val failure = runCatching { deferred.getCompleted() }.exceptionOrNull()
        assertTrue("expected TimeoutCancellationException: $failure", failure is TimeoutCancellationException)
        assertEquals("timed-out forward must cancel the native demand it created", 1, nativeCancels.get())
    }

    /** Cancelling forward preparation preserves a native transfer that was already active before forwarding. */
    @Test
    fun cancelledForwardPreservesPreExistingNativeDemand() {
        suspendNativeTransfer = true
        initialNativeState = AttachmentTransferStateFfi.DOWNLOADING
        val appState = appState()
        val nativeRequest = nativeRequest("0b")
        val job =
            appState.mutationsScope.async {
                appState.materializeAttachmentPlaintextIsolated(nativeRequest, reference()) { null }
            }
        awaitCondition { transferRequested.isCompleted }
        job.cancel()
        awaitCondition { job.isCompleted }
        assertEquals("cancelled forward must preserve pre-existing native demand", 0, nativeCancels.get())
    }

    /** Cancelling forward preparation preserves demand once another caller registers interactive intent. */
    @Test
    fun cancelledForwardPreservesDemandJoinedByAnotherCaller() {
        suspendNativeTransfer = true
        val appState = appState()
        val nativeRequest = nativeRequest("0a")
        val job =
            appState.mutationsScope.async {
                appState.materializeAttachmentPlaintextIsolated(nativeRequest, reference()) { null }
            }
        awaitCondition { transferRequested.isCompleted }
        appState.attachmentDownloadIntents.setInteractive(nativeRequest, interactive = true)
        job.cancel()
        awaitCondition { job.isCompleted }
        assertEquals("cancelled forward must preserve demand held by another caller", 0, nativeCancels.get())
    }

    private fun nativeRequest(byteHex: String): AttachmentTransferRequest {
        val nativeMessageId = byteHex.repeat(32)
        return AttachmentTransferRequest(
            accountRef = ACCOUNT,
            groupIdHex = SOURCE_GROUP,
            messageIdHex = nativeMessageId,
            attachmentIndex = 0,
            sourceMessageIdHex = nativeMessageId,
        )
    }

    private fun awaitCondition(
        timeoutMillis: Long = 10_000,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(5)
        }
        error("condition not met within ${timeoutMillis}ms")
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
