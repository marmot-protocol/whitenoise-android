package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.core.SafeHttpsBodyMeter
import dev.ipf.whitenoise.android.core.SafeHttpsGet
import dev.ipf.whitenoise.android.core.SafeHttpsGetDependencies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.URL
import java.util.Locale

/** The most the linked pictures of one page may download. */
internal const val HTML_LINKED_MAX_BYTES = 32 * 1024 * 1024

private const val CONNECT_TIMEOUT_MILLIS = 10_000
private const val READ_TIMEOUT_MILLIS = 20_000

/** One picture to fetch, at most [maxBytes] of it, from [websites] only. It also tells what the request came to. */
internal class HtmlPictureRequest(
    val url: String,
    val maxBytes: Int,
    val websites: Set<String>,
) {
    /** The bytes that arrived, whether or not the picture did. */
    @Volatile var transferred = 0

    /** True when the picture is larger than [maxBytes], so that asking again cannot help. */
    @Volatile var tooLarge = false
}

/** Fetches a picture, or gives null when it did not arrive in full. */
internal typealias HtmlPictureFetch = suspend (HtmlPictureRequest) -> ByteArray?

/** True for a website the user was shown, or one under it. */
internal fun isNamedWebsite(
    url: URL,
    websites: Set<String>,
): Boolean {
    val host = url.host.lowercase(Locale.ROOT)
    return websites.any { host == it || host.endsWith(".$it") }
}

/**
 * Downloads one picture over the app's checked HTTPS path, with no cookies, referrer or account data. Every redirect is
 * held to the named websites again. Cancelling the caller closes the connection and returns at once, even while the
 * system still looks up a name, which nothing can stop. No request follows such a lookup. Null on any failure.
 */
internal suspend fun fetchHtmlPicture(
    request: HtmlPictureRequest,
    dependencies: SafeHttpsGetDependencies = SafeHttpsGet.defaultDependencies,
): ByteArray? =
    suspendCancellableCoroutine { continuation ->
        Dispatchers.IO.asExecutor().execute {
            val result =
                runCatching {
                    SafeHttpsGet.get(
                        url = request.url,
                        maxBodyBytes = request.maxBytes,
                        connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS,
                        readTimeoutMillis = READ_TIMEOUT_MILLIS,
                        requestHeaders = mapOf("Accept" to "image/*", "Cache-Control" to "no-store"),
                        hostAllowed = { isNamedWebsite(it, request.websites) },
                        registerCancellation = { cancelRequest ->
                            continuation.invokeOnCancellation { cancelRequest() }
                        },
                        meter =
                            SafeHttpsBodyMeter(
                                onBytes = { request.transferred += it },
                                onTooLarge = { request.tooLarge = true },
                            ),
                        dependencies = dependencies,
                    )
                }
            continuation.resumeWith(result)
        }
    }
