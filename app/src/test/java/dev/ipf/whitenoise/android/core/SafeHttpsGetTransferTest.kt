package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/** What one request transfers: no more of a body than allowed, and private headers only to the website it is for. */
class SafeHttpsGetTransferTest {
    /** A body of unknown length costs at most one byte more than the caller allows. */
    @Test
    fun aBodyIsReadOneByteBeyondTheLimitAtMost() {
        for ((size, fits) in listOf(LIMIT to true, LIMIT + 1 to false, 60_000 to false)) {
            var transferred = 0
            var tooLarge = false
            val body =
                get(
                    url = "https://example.test/x",
                    meter = SafeHttpsBodyMeter(onBytes = { transferred += it }, onTooLarge = { tooLarge = true }),
                ) { Reply(it.parsed, body = ByteArray(size)) }
            assertEquals(size.takeIf { fits }, body?.size)
            assertEquals(minOf(size, LIMIT + 1), transferred)
            assertEquals(!fits, tooLarge)
        }
    }

    /** A host written in Unicode is its ASCII form from the first request on, so only a real change drops headers. */
    @Test
    fun aUnicodeHostKeepsPrivateHeadersUntilTheWebsiteChanges() {
        val opened = mutableListOf<SafeHttpsPinnedRequest>()
        val locations =
            listOf("https://xn--bcher-kva.test/b", "https://b\u00fccher.test/c", "https://other.test/", null)
        get("https://B\u00fccher.test/a", mapOf("Authorization" to "Bearer secret")) { request ->
            val location = locations[opened.size]
            opened += request
            Reply(request.parsed, location)
        }
        assertEquals(List(3) { "xn--bcher-kva.test" } + "other.test", opened.map { it.parsed.host })
        assertEquals(List(3) { "Bearer secret" } + null, opened.map { it.requestHeaders["Authorization"] })
    }

    /** Requests [url] with every name resolving to a public address and [open] as the network. */
    private fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        meter: SafeHttpsBodyMeter = SafeHttpsBodyMeter(),
        open: (SafeHttpsPinnedRequest) -> HttpURLConnection,
    ) = SafeHttpsGet.get(
        url = url,
        maxBodyBytes = LIMIT,
        connectTimeoutMillis = 1_000,
        readTimeoutMillis = 1_000,
        requestHeaders = headers,
        meter = meter,
        dependencies = SafeHttpsGetDependencies({ arrayOf(InetAddress.getByName("8.8.8.8")) }, open),
    )

    /** An answer of undeclared length, or a redirect to [location]. */
    private class Reply(
        url: URL,
        private val location: String? = null,
        private val body: ByteArray = ByteArray(1),
    ) : HttpURLConnection(url) {
        override fun connect() = Unit

        override fun disconnect() = Unit

        override fun usingProxy() = false

        override fun getResponseCode() = if (location == null) HTTP_OK else HTTP_MOVED_TEMP

        override fun getHeaderField(name: String?): String? = location.takeIf { name == "Location" }

        override fun getContentLengthLong() = -1L

        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }

    private companion object {
        const val LIMIT = 10_000
    }
}
