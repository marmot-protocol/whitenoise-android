package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.core.SafeHttpsGet
import dev.ipf.whitenoise.android.core.SafeHttpsGetDependencies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.URL
import java.util.Locale
import kotlin.coroutines.resume

/** The most the linked pictures of one page may download. */
internal const val HTML_LINKED_MAX_BYTES = 32 * 1024 * 1024

private const val CONNECT_TIMEOUT_MILLIS = 10_000
private const val READ_TIMEOUT_MILLIS = 20_000

/** Fetches at most `maxBytes` of a picture, whose request and redirects stay on `websites`. */
internal typealias HtmlPictureFetch = suspend (url: String, maxBytes: Int, websites: Set<String>) -> ByteArray?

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
 * held to [websites] again. Cancelling the caller closes the connection. Null on any failure.
 */
internal suspend fun fetchHtmlPicture(
    url: String,
    maxBytes: Int,
    websites: Set<String>,
    dependencies: SafeHttpsGetDependencies = SafeHttpsGet.defaultDependencies,
): ByteArray? =
    withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val result =
                SafeHttpsGet.get(
                    url = url,
                    maxBodyBytes = maxBytes,
                    connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS,
                    readTimeoutMillis = READ_TIMEOUT_MILLIS,
                    requestHeaders = mapOf("Accept" to "image/*", "Cache-Control" to "no-store"),
                    hostAllowed = { isNamedWebsite(it, websites) },
                    registerCancellation = { cancelRequest ->
                        continuation.invokeOnCancellation { cancelRequest() }
                    },
                    dependencies = dependencies,
                )
            continuation.resume(result)
        }
    }
