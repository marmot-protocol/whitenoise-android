package dev.ipf.whitenoise.android.updates

import dev.ipf.whitenoise.android.core.HostSafety
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class AppSelfUpdateDownloader(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {
    private val downloadClient: OkHttpClient =
        httpClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    /** Streams and hashes the bounded asset, then announces the real comparison before publishing the final file. */
    suspend fun downloadVerifiedApk(
        asset: ZapstoreApkAsset,
        destination: File,
        onVerificationStarted: suspend () -> Unit = {},
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            val partial = File(destination.parentFile, "${destination.name}.part")
            AppSelfUpdateStorage.deleteFile(destination)
            AppSelfUpdateStorage.deleteFile(partial)
            try {
                requireApkLengthWithinLimit(asset.sizeBytes, "published asset")
                val initialUrl =
                    AppSelfUpdateUrlPolicy.parseTrustedDownloadUrl(asset.downloadUrl)
                        ?: throw IOException("Untrusted download URL")
                val target =
                    DownloadTarget(
                        asset = asset,
                        partial = partial,
                        destination = destination,
                        maximumBytes = asset.sizeBytes ?: MAX_APK_BYTES,
                    )
                downloadWithValidatedRedirects(
                    initialUrl = initialUrl,
                    target = target,
                    onVerificationStarted = onVerificationStarted,
                    onProgress = onProgress,
                )
                coroutineContext.ensureActive()
                Result.success(Unit)
            } catch (error: CancellationException) {
                AppSelfUpdateStorage.deleteFile(partial)
                AppSelfUpdateStorage.deleteFile(destination)
                throw error
            } catch (error: HashMismatchException) {
                AppSelfUpdateStorage.deleteFile(partial)
                AppSelfUpdateStorage.deleteFile(destination)
                Result.failure(error)
            } catch (error: Exception) {
                AppSelfUpdateStorage.deleteFile(partial)
                AppSelfUpdateStorage.deleteFile(destination)
                Result.failure(error)
            }
        }

    /** Follows validated HTTPS redirect hops up to [MAX_REDIRECT_HOPS] before streaming the response. */
    private suspend fun downloadWithValidatedRedirects(
        initialUrl: HttpUrl,
        target: DownloadTarget,
        onVerificationStarted: suspend () -> Unit,
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ) {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            coroutineContext.ensureActive()
            val request = Request.Builder().url(currentUrl).build()
            var nextRedirectUrl: HttpUrl? = null
            downloadClient.newCall(request).execute().use { response ->
                if (response.code in REDIRECT_STATUS_CODES) {
                    nextRedirectUrl = nextValidatedRedirectUrl(currentUrl, response, redirects)
                } else {
                    streamAndVerifyResponse(response, target, onVerificationStarted, onProgress)
                }
            }
            val redirectTarget = nextRedirectUrl ?: return
            currentUrl = redirectTarget
            redirects += 1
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
            throw IOException(failureReason)
        }
        val location = response.header("Location").orEmpty()
        return AppSelfUpdateUrlPolicy.resolveTrustedRedirectUrl(currentUrl, location)
            ?: throw IOException("Untrusted redirect URL")
    }

    /** Streams, digests, verifies, and atomically publishes a validated download response. */
    @Suppress("MissingUseCall") // the caller's use block closes the response
    private suspend fun streamAndVerifyResponse(
        response: Response,
        target: DownloadTarget,
        onVerificationStarted: suspend () -> Unit,
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ) {
        val body = validatedResponseBody(response, target.maximumBytes)
        val responseBytes = body.contentLength().takeIf { it >= 0L }
        val totalBytes = target.asset.sizeBytes ?: responseBytes?.takeIf { it > 0L }
        val computed = streamAndDigestBody(body, target, totalBytes, onProgress)
        coroutineContext.ensureActive()
        onVerificationStarted()
        coroutineContext.ensureActive()
        if (!constantTimeEqualsHex(computed, target.asset.sha256Hex)) {
            throw HashMismatchException()
        }
        coroutineContext.ensureActive()
        if (!target.partial.renameTo(target.destination)) {
            target.partial.copyTo(target.destination, overwrite = true)
            AppSelfUpdateStorage.deleteFile(target.partial)
        }
    }

    /** Checks response status, final URL safety, and declared length bounds before streaming. */
    private fun validatedResponseBody(
        response: Response,
        maximumDownloadBytes: Long,
    ): ResponseBody {
        val failureReason =
            when {
                !response.isSuccessful -> "HTTP ${response.code}"
                !AppSelfUpdateUrlPolicy.isTrustedDownloadUrl(response.request.url) -> "Untrusted download URL"
                else -> null
            }
        if (failureReason != null) {
            throw IOException(failureReason)
        }
        val body = response.body
        val responseBytes = body.contentLength().takeIf { it >= 0L }
        requireApkLengthWithinLimit(responseBytes, "HTTP response")
        if (responseBytes != null && responseBytes > maximumDownloadBytes) {
            throw ApkTooLargeException("HTTP response exceeds the signed asset length")
        }
        return body
    }

    /** Streams bounded APK bytes into the partial file while computing its SHA-256 digest. */
    private suspend fun streamAndDigestBody(
        body: ResponseBody,
        target: DownloadTarget,
        totalBytes: Long?,
        onProgress: suspend (bytesRead: Long, totalBytes: Long?) -> Unit,
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        body.byteStream().use { input ->
            target.partial.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var downloaded = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    downloaded = checkedDownloadedApkBytes(downloaded, read.toLong(), target.maximumBytes)
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    onProgress(downloaded, totalBytes)
                }
                if (target.asset.sizeBytes != null && downloaded != target.asset.sizeBytes) {
                    throw IOException("Downloaded size mismatch")
                }
            }
        }
        return digest.digest()
    }

    private data class DownloadTarget(
        val asset: ZapstoreApkAsset,
        val partial: File,
        val destination: File,
        val maximumBytes: Long,
    )

    class HashMismatchException : IOException("APK hash mismatch")

    class ApkTooLargeException(
        detail: String = "APK exceeds the download size limit",
    ) : IOException(detail)

    companion object {
        internal const val MAX_APK_BYTES: Long = 256L * 1024L * 1024L
        internal const val MAX_REDIRECT_HOPS = 5
        internal const val CONNECT_TIMEOUT_SECONDS = 30L
        internal const val READ_TIMEOUT_SECONDS = 30L
        internal const val CALL_TIMEOUT_MINUTES = 30L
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

        /** Require no proxy, disabled auto-redirects, strict URL checks, safe DNS, and bounded waits. */
        internal fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(strictDownloadUrlInterceptor)
                .dns(ssrfSafeDns)
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                .build()
    }
}
