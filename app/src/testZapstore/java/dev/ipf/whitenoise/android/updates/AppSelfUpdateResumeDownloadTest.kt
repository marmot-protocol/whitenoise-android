package dev.ipf.whitenoise.android.updates

import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** Continuing an interrupted update download through the real downloader, HTTP stack and file boundary. */
@Suppress("TooManyFunctions") // Each resume contract is its own case beside the shared server fixture.
class AppSelfUpdateResumeDownloadTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var httpClient: OkHttpClient
    private val body = ByteArray(BODY_SIZE) { (it * 7).toByte() }
    private val asset =
        ZapstoreApkAsset(
            eventId = "a".repeat(SHA256_HEX_LENGTH),
            appId = "org.parres.darkmatter",
            version = "2026.6.20",
            sha256Hex = sha256(body).toHex(),
            downloadUrl = "https://cdn.example.invalid/app.apk",
            sizeBytes = BODY_SIZE.toLong(),
            platformIds = setOf("android-arm64-v8a"),
        )
    private val destination get() = File(tempDir, "darkmatter.apk")
    private val partial get() = File(tempDir, "darkmatter.apk.part")

    /** Starts a local server behind an interceptor that maps the signed HTTPS address onto it. */
    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        httpClient =
            OkHttpClient
                .Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(rewriteHttpsToLocalHttpInterceptor())
                .build()
        tempDir = Files.createTempDirectory("app-self-update-resume-").toFile()
    }

    /** Stops the server and removes this case's files. */
    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    /** After a connection loss at 60%, the next try asks only for the remaining 40% and the whole file checks out. */
    @Test
    fun interruptedDownloadContinuesWithRemainingRange() =
        runBlocking {
            interruptAt(KEPT_BYTES)
            server.enqueue(partialAnswer(start = KEPT_BYTES))
            val progress = mutableListOf<Long>()

            val result = download(onProgress = { bytes -> progress += bytes })

            assertTrue(result.isSuccess)
            assertTrue(destination.readBytes().contentEquals(body))
            assertNull(server.takeRequest().getHeader("Range"))
            assertEquals("bytes=$KEPT_BYTES-", server.takeRequest().getHeader("Range"))
            assertTrue(progress.first() > KEPT_BYTES)
            assertEquals(BODY_SIZE.toLong(), progress.last())
            assertFalse(partial.exists())
            assertEquals(listOf("darkmatter.apk"), tempDir.list()?.toList())
        }

    /** A 206 naming a different range than the kept bytes need is discarded for a clean full download. */
    @Test
    fun wrongRangeFallsBackToCleanFullDownload() =
        runBlocking {
            interruptAt(KEPT_BYTES)
            server.enqueue(
                MockResponse()
                    .setResponseCode(HTTP_PARTIAL_CONTENT)
                    .setHeader("Content-Range", "bytes 0-${BODY_SIZE - 1}/$BODY_SIZE")
                    .setBody(Buffer().write(body)),
            )
            server.enqueue(MockResponse().setBody(Buffer().write(body)))

            val result = download()

            assertTrue(result.isSuccess)
            assertTrue(destination.readBytes().contentEquals(body))
            server.takeRequest()
            assertEquals("bytes=$KEPT_BYTES-", server.takeRequest().getHeader("Range"))
            assertNull(server.takeRequest().getHeader("Range"))
        }

    /** A refused range (416) also restarts the download from the first byte. */
    @Test
    fun refusedRangeFallsBackToCleanFullDownload() =
        runBlocking {
            interruptAt(KEPT_BYTES)
            server.enqueue(MockResponse().setResponseCode(HTTP_RANGE_NOT_SATISFIABLE))
            server.enqueue(MockResponse().setBody(Buffer().write(body)))

            val result = download()

            assertTrue(result.isSuccess)
            assertTrue(destination.readBytes().contentEquals(body))
            assertEquals(INTERRUPTED_THEN_RANGE_THEN_FULL_REQUESTS, server.requestCount)
        }

    /** A full 200 answer to a range request replaces the kept bytes instead of being appended to them. */
    @Test
    fun fullAnswerToRangeRequestReplacesKeptBytes() =
        runBlocking {
            interruptAt(KEPT_BYTES)
            server.enqueue(MockResponse().setBody(Buffer().write(body)))

            val result = download()

            assertTrue(result.isSuccess)
            assertTrue(destination.readBytes().contentEquals(body))
            assertEquals(2, server.requestCount)
        }

    /** A part kept for a different signed file is deleted, and the new file downloads whole without a range. */
    @Test
    fun changedSignedFileDiscardsKeptPartAndDownloadsWhole() =
        runBlocking {
            interruptAt(KEPT_BYTES)
            val changed = body.copyOf().also { it[0] = (it[0] + 1).toByte() }
            val changedAsset = asset.copy(sha256Hex = sha256(changed).toHex())
            server.enqueue(MockResponse().setBody(Buffer().write(changed)))

            val result = download(target = changedAsset)

            assertTrue(result.isSuccess)
            assertTrue(destination.readBytes().contentEquals(changed))
            server.takeRequest()
            assertNull(server.takeRequest().getHeader("Range"))
        }

    /** One changed byte in the kept part fails the whole-file check, and the part and its record are deleted. */
    @Test
    fun damagedKeptPartFailsHashAndIsDeleted() =
        runBlocking {
            interruptAt(KEPT_BYTES)
            val damaged = partial.readBytes().also { it[1] = (it[1] + 1).toByte() }
            partial.writeBytes(damaged)
            server.enqueue(partialAnswer(start = KEPT_BYTES))

            val result = download()

            assertTrue(result.exceptionOrNull() is AppSelfUpdateDownloader.HashMismatchException)
            assertFalse(destination.exists())
            assertEquals(emptyList<String>(), tempDir.list()?.toList())
        }

    /** A part that can no longer be written on this device (full disk, no permission) is deleted, not kept. */
    @Test
    fun failedLocalWriteDeletesPartInsteadOfKeepingIt() =
        runBlocking {
            interruptAt(KEPT_BYTES)
            assertTrue(partial.setWritable(false))
            server.enqueue(partialAnswer(start = KEPT_BYTES))

            val result = download()

            assertTrue(result.isFailure)
            assertEquals(emptyList<String>(), tempDir.list()?.toList())
        }

    /** An asset without a signed size cannot be continued, so its interrupted part is not kept. */
    @Test
    fun unsizedAssetDoesNotKeepPart() =
        runBlocking {
            interruptAt(KEPT_BYTES, target = asset.copy(sizeBytes = null), keeps = false)

            assertEquals(emptyList<String>(), tempDir.list()?.toList())
        }

    /** A slow download that keeps the minimum progress runs across many windows and completes. */
    @Test
    fun steadySlowDownloadOutlastsManyProgressWindows() =
        runBlocking {
            val largeBody = ByteArray(DEFAULT_BUFFER_SIZE * WINDOWS_CROSSED) { (it * 7).toByte() }
            val largeAsset =
                asset.copy(sha256Hex = sha256(largeBody).toHex(), sizeBytes = largeBody.size.toLong())
            server.enqueue(MockResponse().setBody(Buffer().write(largeBody)))
            val windowOpened = Channel<Unit>()
            val windowEnded = Channel<Unit>()
            val downloader =
                AppSelfUpdateDownloader(
                    httpClient,
                    awaitProgressWindow = {
                        windowOpened.send(Unit)
                        windowEnded.receive()
                    },
                    minimumBytesPerWindow = 1L,
                )
            var windows = 0
            // Every read ends one window and waits for the next, so no clock decides the result.
            val endWindow: suspend (Long, Long?) -> Unit = { _, _ ->
                if (windows == 0) windowOpened.receive()
                windowEnded.send(Unit)
                windowOpened.receive()
                windows += 1
            }

            val result = downloader.downloadVerifiedApk(largeAsset, destination, onProgress = endWindow)

            assertTrue(result.isSuccess)
            assertTrue("$windows windows", windows >= WINDOWS_CROSSED)
        }

    /** A server that trickles fewer bytes than the minimum per window is cut off and keeps what arrived. */
    @Test
    fun tricklingServerIsCutOff() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setBody(Buffer().write(body))
                    .throttleBody(1, TRICKLE_DELAY_MS, TimeUnit.MILLISECONDS),
            )

            val result = download(downloader = windowedDownloader())

            assertTrue(result.exceptionOrNull() is AppSelfUpdateDownloader.TooLittleProgressException)
            assertFalse(destination.exists())
        }

    /** Loses the connection after [keptBytes] of [target] arrived and checks whether the part was kept. */
    private suspend fun interruptAt(
        keptBytes: Int,
        target: ZapstoreApkAsset = asset,
        keeps: Boolean = true,
    ) {
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(body.copyOf(keptBytes)))
                .setHeader("Content-Length", BODY_SIZE)
                .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
        )
        assertTrue(download(target = target).isFailure)
        assertEquals(keeps, partial.isFile)
        if (keeps) assertEquals(keptBytes.toLong(), partial.length())
    }

    /** A correct 206 answer with the bytes from [start] to the end of the signed size. */
    private fun partialAnswer(start: Int): MockResponse =
        MockResponse()
            .setResponseCode(HTTP_PARTIAL_CONTENT)
            .setHeader("Content-Range", "bytes $start-${BODY_SIZE - 1}/$BODY_SIZE")
            .setBody(Buffer().write(body.copyOfRange(start, BODY_SIZE)))

    /** Downloads [target] into [destination] with the real downloader. */
    private suspend fun download(
        target: ZapstoreApkAsset = asset,
        downloader: AppSelfUpdateDownloader = AppSelfUpdateDownloader(httpClient),
        onProgress: (Long) -> Unit = {},
    ): Result<Unit> {
        val reportBytes: suspend (Long, Long?) -> Unit = { bytes, _ -> onProgress(bytes) }
        return downloader.downloadVerifiedApk(target, destination, onProgress = reportBytes)
    }

    /** A downloader with a short progress window, so the minimum-progress rule runs in test time. */
    private fun windowedDownloader() =
        AppSelfUpdateDownloader(
            httpClient,
            awaitProgressWindow = { delay(TEST_WINDOW_MS) },
            minimumBytesPerWindow = TEST_MINIMUM_BYTES,
        )

    /** Sends the signed HTTPS request to the local server while reporting the original address back. */
    private fun rewriteHttpsToLocalHttpInterceptor(): Interceptor =
        Interceptor { chain ->
            val httpsRequest = chain.request()
            val localUrl =
                httpsRequest.url
                    .newBuilder()
                    .scheme("http")
                    .host("127.0.0.1")
                    .port(server.port)
                    .build()
            chain
                .proceed(httpsRequest.newBuilder().url(localUrl).build())
                .newBuilder()
                .request(httpsRequest)
                .build()
        }

    private companion object {
        private const val SHA256_HEX_LENGTH = 64
        private const val BODY_SIZE = 1_000
        private const val KEPT_BYTES = 600
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val TEST_WINDOW_MS = 150L
        private const val TEST_MINIMUM_BYTES = 32L
        private const val TRICKLE_DELAY_MS = 400L
        private const val INTERRUPTED_THEN_RANGE_THEN_FULL_REQUESTS = 3
        private const val WINDOWS_CROSSED = 5
    }
}
