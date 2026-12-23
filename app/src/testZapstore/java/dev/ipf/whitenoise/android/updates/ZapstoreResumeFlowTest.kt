package dev.ipf.whitenoise.android.updates

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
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
    private fun createFlow(resolve: () -> ZapstoreApkAsset): ZapstoreAppSelfUpdateFlow =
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
            return builder.code(java.net.HttpURLConnection.HTTP_OK).body(droppingBody()).build()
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
