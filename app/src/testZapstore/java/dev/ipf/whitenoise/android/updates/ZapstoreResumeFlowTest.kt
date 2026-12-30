package dev.ipf.whitenoise.android.updates

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

private const val RESUME_TIMEOUT_MS = 5_000L
private const val KEPT_BYTES = 4
private const val HTTP_PARTIAL_CONTENT = 206
private const val MEBIBYTE = 1024 * 1024
private const val LARGE_APK_BYTES = 10 * MEBIBYTE

/** The opening state plus one for each whole percent from 0 to 100. */
private const val MAX_PROGRESS_STATES = 102

/** The opening state plus one for each whole mebibyte from 0 to the last. */
private const val MAX_MEBIBYTE_STATES = LARGE_APK_BYTES / MEBIBYTE + 2

/** Retry and cancel of an interrupted download through the real flow, downloader and update storage. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("TooManyFunctions") // Each retry, dismiss and cancel contract sits beside the shared transport fixture.
class ZapstoreResumeFlowTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var scope: CoroutineScope
    private val states = CopyOnWriteArrayList<AppSelfUpdateState>()
    private val updates = Channel<AppSelfUpdateState>(Channel.UNLIMITED)
    private val requests = CopyOnWriteArrayList<Request>()
    private var wholeBody: () -> ResponseBody = ::droppingBody
    private val destination get() = AppSelfUpdateStorage.apkFileForVersion(context, verificationAsset().version)
    private val partial get() = AppSelfUpdatePartialDownload.partialFile(destination)

    /** Uses a controlled Main dispatcher and allows installs, so a trusted download reaches Verified. */
    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
        AppSelfUpdatePartialDownload.discard(partial)
    }

    /** Stops owned work and removes this case's files. */
    @After fun tearDown() {
        scope.cancel()
        AppSelfUpdateStorage.deleteFile(destination)
        AppSelfUpdatePartialDownload.discard(partial)
        updates.close()
        Dispatchers.resetMain()
    }

    /** Retry of a confirmed, unchanged file continues the kept part at once, without a second confirmation. */
    @Test fun retryContinuesConfirmedDownloadWithoutAskingAgain() =
        runBlocking {
            val flow = createFlow { verificationAsset() }
            failFirstDownload(flow)
            states.clear()

            flow.retry(scope, verificationAsset().version, ::record)
            awaitState { it is AppSelfUpdateState.Verified }

            assertFalse(states.any { it is AppSelfUpdateState.Confirming })
            assertEquals("bytes=$KEPT_BYTES-", requests.last().header("Range"))
            assertTrue(destination.readBytes().contentEquals(VERIFICATION_BYTES))
        }

    /** When the release now names a different file, retry asks the person to confirm it again. */
    @Test fun retryWithChangedFileAsksForConfirmationAgain() =
        runBlocking {
            var resolved = verificationAsset()
            val flow = createFlow { resolved }
            failFirstDownload(flow)
            resolved = verificationAsset().copy(downloadUrl = "https://example.invalid/other.apk")

            flow.retry(scope, verificationAsset().version, ::record)

            val confirming = awaitState { it is AppSelfUpdateState.Confirming } as AppSelfUpdateState.Confirming
            assertEquals(resolved, confirming.asset)
        }

    /** Cancel after a failed try deletes the kept part, and the update is offered again with confirmation. */
    @Test fun cancelDeletesKeptPartAndOffersUpdateAgain() =
        runBlocking {
            val flow = createFlow { verificationAsset() }
            failFirstDownload(flow)

            flow.cancel(deleteVerifiedApk = true, onStateChanged = ::record)

            assertFalse(partial.exists())
            flow.start(scope, verificationAsset().version, ::record)
            assertTrue(awaitState { it is AppSelfUpdateState.Confirming } is AppSelfUpdateState.Confirming)
        }

    /** Back, a tap outside or Remind me later on the failure keeps the part, and the next start continues it. */
    @Test fun dismissedFailureKeepsPartAndNextStartContinuesIt() =
        runBlocking {
            val flow = createFlow { verificationAsset() }
            failFirstDownload(flow)

            flow.dismiss(::record)
            assertEquals(KEPT_BYTES.toLong(), partial.length())
            flow.start(scope, verificationAsset().version, ::record)
            awaitState { it is AppSelfUpdateState.Confirming }
            flow.confirmDownload(scope, ::record)
            awaitState { it is AppSelfUpdateState.Verified }

            assertEquals("bytes=$KEPT_BYTES-", requests.last().header("Range"))
            assertTrue(destination.readBytes().contentEquals(VERIFICATION_BYTES))
        }

    /** Closing the check that Retry started ends it, so its late answer neither asks again nor downloads. */
    @Test fun dismissedRetryCheckIgnoresItsLateAnswer() =
        runBlocking {
            var gate = CompletableDeferred(Unit)
            val flow =
                createFlow {
                    withContext(NonCancellable) { gate.await() }
                    verificationAsset()
                }
            failFirstDownload(flow)
            gate = CompletableDeferred()
            flow.retry(scope, verificationAsset().version, ::record)
            assertEquals(AppSelfUpdateState.Resolving, flow.state)
            states.clear()

            flow.dismiss(::record)
            gate.complete(Unit)
            scope.coroutineContext.job.children
                .forEach { it.join() }

            assertEquals(listOf(AppSelfUpdateState.Idle), states.toList())
            assertEquals(1, requests.size)
        }

    /** A part this phone cannot write asks for free space instead of promising to continue. */
    @Test fun failedPartWriteAsksForStorage() =
        runBlocking {
            val flow = createFlow { verificationAsset() }
            failFirstDownload(flow)
            assertTrue(partial.setWritable(false))

            flow.retry(scope, verificationAsset().version, ::record)

            assertStorageError()
        }

    /** A phone too full for even the part's small binding record gets the same storage message. */
    @Test fun failedPartRecordWriteAsksForStorage() =
        runBlocking {
            val flow = createFlow { verificationAsset() }
            val directory = checkNotNull(destination.parentFile)
            flow.start(scope, verificationAsset().version, ::record)
            awaitState { it is AppSelfUpdateState.Confirming }
            assertTrue(directory.setWritable(false))
            try {
                flow.confirmDownload(scope, ::record)
                assertStorageError()
            } finally {
                directory.setWritable(true)
            }
        }

    /** A large download publishes each whole percent once, not every piece read from the network. */
    @Test fun progressIsPublishedOncePerWholePercent() =
        runBlocking {
            val progress = downloadLargeFile(LARGE_APK_BYTES.toLong())

            assertTrue("published ${progress.size} states", progress.size <= MAX_PROGRESS_STATES)
            assertEquals(LARGE_APK_BYTES.toLong(), progress.last().bytesRead)
        }

    /** Without a known size there is no percent, so progress is published once per mebibyte. */
    @Test fun progressWithoutKnownSizeIsPublishedOncePerMebibyte() =
        runBlocking {
            val progress = downloadLargeFile(sizeBytes = null)

            assertTrue("published ${progress.size} states", progress.size <= MAX_MEBIBYTE_STATES)
            assertEquals(LARGE_APK_BYTES.toLong(), progress.last().bytesRead)
        }

    /** Downloads [LARGE_APK_BYTES] through the flow and returns every progress state it published. */
    private suspend fun downloadLargeFile(sizeBytes: Long?): List<AppSelfUpdateState.Downloading> {
        val bytes = ByteArray(LARGE_APK_BYTES)
        val asset = verificationAsset().copy(sha256Hex = sha256(bytes).toHex(), sizeBytes = sizeBytes)
        wholeBody = { Buffer().write(bytes).asResponseBody(contentLength = sizeBytes ?: -1L) }
        val flow = createFlow { asset }
        flow.start(scope, asset.version, ::record)
        awaitState { it is AppSelfUpdateState.Confirming }
        flow.confirmDownload(scope, ::record)
        awaitState { it is AppSelfUpdateState.Verified }
        return states.filterIsInstance<AppSelfUpdateState.Downloading>()
    }

    /** Awaits the failure and expects the storage message with Retry still offered. */
    private suspend fun assertStorageError() {
        val error = awaitState { it is AppSelfUpdateState.Error }
        assertEquals(AppSelfUpdateState.Error(R.string.error_storage_full, retryable = true), error)
    }

    /** Confirms the download, loses the connection after [KEPT_BYTES], and checks the part survived the failure. */
    private suspend fun failFirstDownload(flow: ZapstoreAppSelfUpdateFlow) {
        flow.start(scope, verificationAsset().version, ::record)
        awaitState { it is AppSelfUpdateState.Confirming }
        flow.confirmDownload(scope, ::record)
        val error = awaitState { it is AppSelfUpdateState.Error } as AppSelfUpdateState.Error
        assertEquals(R.string.app_self_update_download_failed, error.messageRes)
        assertEquals(KEPT_BYTES.toLong(), partial.length())
    }

    /** The real flow with an in-process transport: whole-file requests drop mid-body, range requests answer 206. */
    private fun createFlow(resolve: suspend () -> ZapstoreApkAsset): ZapstoreAppSelfUpdateFlow =
        ZapstoreAppSelfUpdateFlow(
            context,
            downloader =
                AppSelfUpdateDownloader(
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain -> answer(chain.request()) }
                        .build(),
                ),
            primaryAbiProvider = { "arm64-v8a" },
            resolveAsset = { _, _ -> resolve() },
            verifyPackage = { _, _ -> true },
        )

    /** Records [request] and answers it like a server that supports byte ranges over a dropping connection. */
    private fun answer(request: Request): Response {
        requests += request
        val builder =
            Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .message("OK")
        if (request.header("Range") == null) {
            return builder.code(java.net.HttpURLConnection.HTTP_OK).body(wholeBody()).build()
        }
        val size = VERIFICATION_BYTES.size
        return builder
            .code(HTTP_PARTIAL_CONTENT)
            .header("Content-Range", "bytes $KEPT_BYTES-${size - 1}/$size")
            .body(VERIFICATION_BYTES.copyOfRange(KEPT_BYTES, size).toResponseBody())
            .build()
    }

    /** A body that declares the whole file but loses the connection after [KEPT_BYTES]. */
    private fun droppingBody(): ResponseBody =
        object : ResponseBody() {
            private val source =
                object : ForwardingSource(Buffer().write(VERIFICATION_BYTES.copyOf(KEPT_BYTES))) {
                    /** Reads the kept bytes, then fails like a dropped connection instead of ending cleanly. */
                    override fun read(
                        sink: Buffer,
                        byteCount: Long,
                    ): Long {
                        val read = super.read(sink, byteCount)
                        if (read == -1L) throw IOException("connection lost")
                        return read
                    }
                }.buffer()

            /** No media type, like a bare file server. */
            override fun contentType(): MediaType? = null

            /** Declares the whole file, as the server did before the connection dropped. */
            override fun contentLength(): Long = VERIFICATION_BYTES.size.toLong()

            /** The kept bytes followed by the dropped connection. */
            override fun source(): BufferedSource = source
        }

    /** Captures the real callback sequence. */
    private fun record(state: AppSelfUpdateState) {
        states += state
        updates.trySend(state)
    }

    /** Awaits a real callback matching [matches] with a bounded timeout. */
    private suspend fun awaitState(matches: (AppSelfUpdateState) -> Boolean): AppSelfUpdateState =
        withTimeout(RESUME_TIMEOUT_MS) {
            var next = updates.receive()
            while (!matches(next)) next = updates.receive()
            next
        }
}
