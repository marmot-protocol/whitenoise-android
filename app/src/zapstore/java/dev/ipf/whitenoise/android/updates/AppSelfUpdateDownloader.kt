package dev.ipf.whitenoise.android.updates

import dev.ipf.whitenoise.android.core.HostSafety
import dev.ipf.whitenoise.android.core.applyAppNetworkPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

class AppSelfUpdateDownloader(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val awaitProgressWindow: suspend () -> Unit = {
        delay(TimeUnit.SECONDS.toMillis(PROGRESS_WINDOW_SECONDS))
    },
    private val minimumBytesPerWindow: Long = MINIMUM_BYTES_PER_WINDOW,
) {
    private val downloadClient: OkHttpClient =
        httpClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    /**
     * Streams and hashes the bounded asset, continuing a kept part of the same signed asset with an HTTP range
     * when it can, then announces the real comparison before publishing the final file. The SHA-256 always
     * covers the whole file, kept bytes included. A transport interruption keeps the part for the next try,
     * while cancellation, a rejected answer or a hash mismatch deletes it.
     */
    suspend fun downloadVerifiedApk(
        asset: ZapstoreApkAsset,
        destination: File,
        onVerificationStarted: suspend () -> Unit = {},
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            val partial = AppSelfUpdatePartialDownload.partialFile(destination)
            AppSelfUpdateStorage.deleteFile(destination)
            var published = false
            var keepPart = false
            try {
                requireApkLengthWithinLimit(asset.sizeBytes, "published asset")
                val initialUrl =
                    AppSelfUpdateUrlPolicy.parseTrustedDownloadUrl(asset.downloadUrl)
                        ?: throw RejectedDownloadException("Untrusted download URL")
                val target =
                    DownloadTarget(
                        asset = asset,
                        partial = partial,
                        destination = destination,
                        maximumBytes = asset.sizeBytes ?: MAX_APK_BYTES,
                    )
                continueOrDownloadWhole(initialUrl, target, onVerificationStarted, onProgress)
                coroutineContext.ensureActive()
                published = true
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                keepPart = keepsPartAfter(error, partial)
                Result.failure(error)
            } finally {
                // Cancellation and every failure remove the destination, and only a transport failure keeps the part.
                if (!published) {
                    if (!keepPart) AppSelfUpdatePartialDownload.discard(partial)
                    AppSelfUpdateStorage.deleteFile(destination)
                }
            }
        }

    /**
     * Continues the kept part of [target]'s asset when one matches, or starts a fresh part. A wrong or refused
     * range deletes the part and downloads the whole file once more in the same try.
     */
    private suspend fun continueOrDownloadWhole(
        initialUrl: HttpUrl,
        target: DownloadTarget,
        onVerificationStarted: suspend () -> Unit,
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ) {
        val kept = AppSelfUpdatePartialDownload.resumableBytes(target.partial, target.asset)
        if (kept > 0L) {
            try {
                downloadWithValidatedRedirects(initialUrl, target, kept, onVerificationStarted, onProgress)
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RangeNotHonouredException) {
                // Fall through to a clean full download below.
            }
        }
        writingPart { AppSelfUpdatePartialDownload.beginFresh(target.partial, target.asset) }
        downloadWithValidatedRedirects(initialUrl, target, 0L, onVerificationStarted, onProgress)
    }

    /** Only a transport failure keeps a bound, non-empty part, and every rejection deletes it. */
    private fun keepsPartAfter(
        error: Exception,
        partial: File,
    ): Boolean =
        error is IOException &&
            error !is RejectedDownloadException &&
            AppSelfUpdatePartialDownload.isKeepable(partial)

    /**
     * Follows validated HTTPS redirect hops up to [MAX_REDIRECT_HOPS] before streaming the response. Every hop
     * passes the same URL checks, and asks for the bytes from [rangeStart] on when it is above zero.
     */
    private suspend fun downloadWithValidatedRedirects(
        initialUrl: HttpUrl,
        target: DownloadTarget,
        rangeStart: Long,
        onVerificationStarted: suspend () -> Unit,
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ) {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            coroutineContext.ensureActive()
            val request =
                Request
                    .Builder()
                    .url(currentUrl)
                    .apply { if (rangeStart > 0L) header("Range", "bytes=$rangeStart-") }
                    .build()
            var nextRedirectUrl: HttpUrl? = null
            var computed: ByteArray? = null
            val call = downloadClient.newCall(request)
            withMinimumProgress(call) { received ->
                call.execute().use { response ->
                    if (response.code in REDIRECT_STATUS_CODES) {
                        nextRedirectUrl = nextValidatedRedirectUrl(currentUrl, response, redirects)
                    } else {
                        computed = streamResponse(ResponseStream(response, rangeStart, received), target, onProgress)
                    }
                }
            }
            val redirectTarget = nextRedirectUrl
            if (redirectTarget == null) {
                verifyAndPublish(checkNotNull(computed), target, onVerificationStarted)
                return
            }
            currentUrl = redirectTarget
            redirects += 1
        }
    }

    /**
     * Runs [block] for [call] while a watchdog cancels the call when fewer than [minimumBytesPerWindow] body
     * bytes arrive in any window that [awaitProgressWindow] waits out, waiting for headers included. This
     * replaces a total time limit, so a slow download with steady progress may take as long as it needs, while
     * a server that trickles almost nothing is still cut off. The per-read timeout separately stops a silent
     * server.
     */
    private suspend fun <T> withMinimumProgress(
        call: Call,
        block: suspend (received: AtomicLong) -> T,
    ): T =
        coroutineScope {
            val received = AtomicLong(0L)
            val stalled = AtomicBoolean(false)
            val watchdog =
                launch {
                    var counted = 0L
                    while (true) {
                        awaitProgressWindow()
                        val now = received.get()
                        if (now - counted < minimumBytesPerWindow) {
                            stalled.set(true)
                            call.cancel()
                            return@launch
                        }
                        counted = now
                    }
                }
            try {
                block(received)
            } catch (error: IOException) {
                if (stalled.get() && error !is RejectedDownloadException) throw TooLittleProgressException(error)
                throw error
            } finally {
                watchdog.cancel()
            }
        }

    /** Resolves and validates one redirect hop's Location header against [AppSelfUpdateUrlPolicy]. */
    private fun nextValidatedRedirectUrl(
        currentUrl: HttpUrl,
        response: Response,
        redirects: Int,
    ): HttpUrl {
        val failureReason =
            when {
                redirects >= MAX_REDIRECT_HOPS -> "Too many redirects"
                response.header("Location").isNullOrBlank() -> "Redirect response missing Location header"
                else -> null
            }
        if (failureReason != null) {
            throw RejectedDownloadException(failureReason)
        }
        val location = response.header("Location").orEmpty()
        return AppSelfUpdateUrlPolicy.resolveTrustedRedirectUrl(currentUrl, location)
            ?: throw RejectedDownloadException("Untrusted redirect URL")
    }

    /**
     * Streams and digests a validated download response into the part file and returns the SHA-256. A continued
     * answer first feeds the kept bytes into the digest, so the result always covers the complete file.
     */
    @Suppress("MissingUseCall") // the caller's use block closes the response
    private suspend fun streamResponse(
        stream: ResponseStream,
        target: DownloadTarget,
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ): ByteArray {
        val offset = continuationOffset(stream, target)
        val body = validatedResponseBody(stream.response, target.maximumBytes - offset)
        val responseBytes = body.contentLength().takeIf { it >= 0L }
        val totalBytes = target.asset.sizeBytes ?: responseBytes?.takeIf { it > 0L }
        val digest = MessageDigest.getInstance("SHA-256")
        if (offset > 0L) AppSelfUpdatePartialDownload.digestKeptBytes(target.partial, offset, digest)
        streamAndDigestBody(body, target, offset, digest, stream.received, totalBytes, onProgress)
        return digest.digest()
    }

    /** Announces the real comparison, checks the whole-file SHA-256, then atomically publishes the final file. */
    private suspend fun verifyAndPublish(
        computed: ByteArray,
        target: DownloadTarget,
        onVerificationStarted: suspend () -> Unit,
    ) {
        coroutineContext.ensureActive()
        onVerificationStarted()
        coroutineContext.ensureActive()
        if (!constantTimeEqualsHex(computed, target.asset.sha256Hex)) {
            throw HashMismatchException()
        }
        coroutineContext.ensureActive()
        if (!target.partial.renameTo(target.destination)) {
            writingPart { target.partial.copyTo(target.destination, overwrite = true) }
            AppSelfUpdateStorage.deleteFile(target.partial)
        }
        AppSelfUpdatePartialDownload.discard(target.partial)
    }

    /**
     * Returns the byte offset this answer continues from. Only a 206 whose Content-Range names exactly the
     * remaining bytes of the signed size continues the kept part. A full 200 answer starts over from zero.
     * A wrong range or a refused range throws [RangeNotHonouredException], so the caller downloads it all.
     */
    private fun continuationOffset(
        stream: ResponseStream,
        target: DownloadTarget,
    ): Long {
        val response = stream.response
        val start = stream.rangeStart
        val size = target.asset.sizeBytes
        val partial = response.code == HTTP_PARTIAL_CONTENT
        val exactRange = size != null && response.header("Content-Range") == "bytes $start-${size - 1}/$size"
        val refused = response.code == HTTP_RANGE_NOT_SATISFIABLE
        return when {
            start == 0L && partial -> throw RejectedDownloadException("Unrequested partial response")
            start == 0L -> 0L
            refused || (partial && !exactRange) -> throw RangeNotHonouredException()
            partial -> start
            else -> 0L
        }
    }

    /** Checks response status, final URL safety, and declared length bounds before streaming. */
    private fun validatedResponseBody(
        response: Response,
        maximumDownloadBytes: Long,
    ): ResponseBody {
        if (!AppSelfUpdateUrlPolicy.isTrustedDownloadUrl(response.request.url)) {
            throw RejectedDownloadException("Untrusted download URL")
        }
        if (!response.isSuccessful) {
            throw IOException("HTTP ${response.code}")
        }
        val body = response.body
        requireResponseLengthWithin(body.contentLength().takeIf { it >= 0L }, maximumDownloadBytes)
        return body
    }

    /**
     * Streams bounded APK bytes into the partial file from [offset] on while updating [digest]. A fresh answer
     * truncates the part, and a continued one appends to the kept bytes.
     */
    @Suppress("LongParameterList") // One streaming step needs the answer, its file, its digest and both counters.
    private suspend fun streamAndDigestBody(
        body: ResponseBody,
        target: DownloadTarget,
        offset: Long,
        digest: MessageDigest,
        received: AtomicLong,
        totalBytes: Long?,
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ) {
        body.byteStream().use { input ->
            openPart(target.partial, offset > 0L).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var downloaded = offset
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    downloaded = checkedDownloadedApkBytes(downloaded, read.toLong(), target.maximumBytes)
                    received.addAndGet(read.toLong())
                    digest.update(buffer, 0, read)
                    writingPart { output.write(buffer, 0, read) }
                    onProgress(downloaded, totalBytes)
                }
                if (target.asset.sizeBytes != null && downloaded != target.asset.sizeBytes) {
                    throw RejectedDownloadException("Downloaded size mismatch")
                }
            }
        }
    }

    /** One non-redirect answer, the range it was asked for, and the body bytes counted for the watchdog. */
    private class ResponseStream(
        val response: Response,
        val rangeStart: Long,
        val received: AtomicLong,
    )

    private data class DownloadTarget(
        val asset: ZapstoreApkAsset,
        val partial: File,
        val destination: File,
        val maximumBytes: Long,
    )

    /** A failure that condemns the bytes or the answer itself, so the kept part is deleted, not continued. */
    open class RejectedDownloadException(
        detail: String,
        cause: Throwable? = null,
    ) : IOException(detail, cause)

    class HashMismatchException : RejectedDownloadException("APK hash mismatch")

    class ApkTooLargeException(
        detail: String = "APK exceeds the download size limit",
    ) : RejectedDownloadException(detail)

    /** The server answered a continue request with a wrong or refused range, so the file is fetched whole. */
    private class RangeNotHonouredException : RejectedDownloadException("Server did not honour the requested range")

    /** Writing the part on this device failed, for example on a full disk, so the part is deleted to free it. */
    class PartWriteException(
        cause: IOException,
    ) : RejectedDownloadException("Could not write the update part", cause)

    /** Fewer than the minimum bytes arrived within one progress window, so the call was cut off. */
    class TooLittleProgressException(
        cause: Throwable? = null,
    ) : IOException("Update download made too little progress", cause)

    companion object {
        internal const val MAX_APK_BYTES: Long = 256L * 1024L * 1024L
        internal const val MAX_REDIRECT_HOPS = 5
        internal const val CONNECT_TIMEOUT_SECONDS = 30L
        internal const val READ_TIMEOUT_SECONDS = 30L
        internal const val PROGRESS_WINDOW_SECONDS = 120L
        internal const val MINIMUM_BYTES_PER_WINDOW: Long = 32L * 1024L
        private const val HTTP_PARTIAL_CONTENT = 206
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val HTTP_TEMPORARY_REDIRECT = 307
        private const val HTTP_PERMANENT_REDIRECT = 308
        private val REDIRECT_STATUS_CODES =
            setOf(
                HttpURLConnection.HTTP_MOVED_PERM,
                HttpURLConnection.HTTP_MOVED_TEMP,
                HttpURLConnection.HTTP_SEE_OTHER,
                HTTP_TEMPORARY_REDIRECT,
                HTTP_PERMANENT_REDIRECT,
            )

        /** Reject nonpositive or oversized signed/server lengths before writing the response. */
        internal fun requireApkLengthWithinLimit(
            bytes: Long?,
            source: String,
        ) {
            if (bytes != null && (bytes <= 0L || bytes > MAX_APK_BYTES)) {
                throw ApkTooLargeException("Invalid $source length: $bytes")
            }
        }

        /** Opens the part for writing, treating a local failure (no space, no permission) as a rejection. */
        private fun openPart(
            partial: File,
            append: Boolean,
        ): FileOutputStream =
            try {
                FileOutputStream(partial, append)
            } catch (error: IOException) {
                throw PartWriteException(error)
            }

        /** Runs one local write of the update, so a full disk is never taken for a lost connection. */
        private inline fun <T> writingPart(write: () -> T): T =
            try {
                write()
            } catch (error: IOException) {
                throw PartWriteException(error)
            }

        /** Reject a declared response length that is invalid or longer than the bytes still expected. */
        private fun requireResponseLengthWithin(
            responseBytes: Long?,
            maximumDownloadBytes: Long,
        ) {
            requireApkLengthWithinLimit(responseBytes, "HTTP response")
            if (responseBytes != null && responseBytes > maximumDownloadBytes) {
                throw ApkTooLargeException("HTTP response exceeds the signed asset length")
            }
        }

        /** Bound each byte-counter addition without overflow, including bodies with no declared length. */
        internal fun checkedDownloadedApkBytes(
            downloaded: Long,
            nextChunkBytes: Long,
            maximumBytes: Long = MAX_APK_BYTES,
        ): Long {
            if (
                maximumBytes <= 0L ||
                maximumBytes > MAX_APK_BYTES ||
                downloaded < 0L ||
                nextChunkBytes < 0L ||
                downloaded > maximumBytes ||
                nextChunkBytes > maximumBytes - downloaded
            ) {
                throw ApkTooLargeException()
            }
            return downloaded + nextChunkBytes
        }

        // Enforce strict HTTPS/port-443/non-private host checks inside the HTTP client
        // BEFORE OkHttp route selection skips Dns.lookup() for literal IP addresses.
        @Suppress("MissingUseCall") // OkHttp owns the returned response
        private val strictDownloadUrlInterceptor =
            Interceptor { chain ->
                val request = chain.request()
                if (!AppSelfUpdateUrlPolicy.isTrustedDownloadUrl(request.url)) {
                    throw IOException("Refusing untrusted download URL")
                }
                chain.proceed(request)
            }

        // Reject any host that resolves to a private/loopback/link-local address
        // before a byte is fetched — defence in depth, even though the download
        // URL is publisher-signed. Catches public names that resolve inward
        // (DNS rebinding). Literal IP addresses are already rejected above.
        private val ssrfSafeDns =
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = Dns.SYSTEM.lookup(hostname)
                    if (addresses.isEmpty() || addresses.any(HostSafety::isPrivateOrLoopbackAddress)) {
                        throw UnknownHostException("Refusing private/loopback host: $hostname")
                    }
                    return addresses
                }
            }

        /**
         * Require no proxy, disabled auto-redirects, strict URL checks, safe DNS, and bounded waits. There is no
         * total call limit: the downloader's minimum-progress rule bounds a slow transfer instead.
         */
        internal fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(strictDownloadUrlInterceptor)
                .applyAppNetworkPolicy(ssrfSafeDns, allowSystemProxy = false)
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
    }
}
