package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.core.SafeHttpsGetDependencies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Picture requests stay on the websites the user was shown, carry nothing about the user and stop when cancelled. */
class HtmlPictureDownloadTest {
    private val requested = mutableListOf<String>()
    private val headers = mutableListOf<Map<String, String>>()

    /** A network that resolves every name to a public address, except one inside, and opens [connection]. */
    private fun dependencies(connection: (URL) -> HttpURLConnection) =
        SafeHttpsGetDependencies(
            resolve = { arrayOf(InetAddress.getByName(if (it == "inside.a.example") "10.0.0.5" else "8.8.8.8")) },
            openPinnedConnection = { request ->
                requested += request.parsed.host
                headers += request.requestHeaders
                connection(request.parsed)
            },
        )

    /** Downloads one picture as the reader does. */
    private fun fetch(
        url: String,
        maxBytes: Int = 100,
        connection: (URL) -> HttpURLConnection,
    ) = runBlocking { fetchHtmlPicture(url, maxBytes, setOf("a.example"), dependencies(connection)) }

    /** Every hop must stay on a named website or below it. */
    @Test fun redirectsStayOnTheNamedWebsites() {
        val body = byteArrayOf(1, 2, 3)
        val shown =
            fetch("https://a.example/x") {
                if (it.host == "a.example") Reply(it, 302, "https://cdn.a.example/y") else Reply(it, body = body)
            }
        assertArrayEquals(body, shown)
        assertEquals(listOf("a.example", "cdn.a.example"), requested)
        val targets =
            listOf("https://evil.example/", "http://a.example/", "https://inside.a.example/", "//b.example/")
        for (target in targets) {
            requested.clear()
            assertNull(target, fetch("https://a.example/x") { Reply(it, 302, target) })
            assertEquals(target, listOf("a.example"), requested)
        }
        requested.clear()
        assertNull(fetch("https://b.example/x") { error("never contacted") })
        assertTrue(requested.isEmpty())
    }

    /** A request tells the website nothing beyond the address. */
    @Test fun requestsCarryNoCookieReferrerOrAccount() {
        fetch("https://a.example/x") { Reply(it) }
        assertEquals(mapOf("Accept" to "image/*", "Cache-Control" to "no-store"), headers.single())
    }

    /** A picture past the byte limit is not kept. */
    @Test fun oversizedBodiesAreDropped() {
        assertNull(fetch("https://a.example/x", maxBytes = 2) { Reply(it, body = ByteArray(3)) })
    }

    /** Cancelling closes a connection that is still waiting for its answer. */
    @Test fun cancellingClosesTheConnection() =
        runBlocking {
            val reached = CountDownLatch(1)
            val reply = BlockedReply(URL("https://a.example/x"), reached)
            var result: ByteArray? = byteArrayOf(9)
            val job =
                launch(Dispatchers.Default) {
                    result = fetchHtmlPicture("https://a.example/x", 10, setOf("a.example"), dependencies { reply })
                }
            assertTrue(reached.await(5, TimeUnit.SECONDS))
            job.cancel()
            withTimeout(5_000) { job.join() }
            assertEquals(0L, reply.closed.count)
            assertArrayEquals("a late result must not arrive", byteArrayOf(9), result)
        }

    private open class Reply(
        url: URL,
        private val code: Int = 200,
        private val location: String? = null,
        private val body: ByteArray = byteArrayOf(1),
    ) : HttpURLConnection(url) {
        override fun connect() = Unit

        override fun disconnect() = Unit

        override fun usingProxy() = false

        override fun getResponseCode() = code

        override fun getHeaderField(name: String?): String? = location.takeIf { name == "Location" }

        override fun getContentLengthLong() = -1L

        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }

    private class BlockedReply(
        url: URL,
        private val reached: CountDownLatch,
    ) : Reply(url) {
        val closed = CountDownLatch(1)

        override fun disconnect() = closed.countDown()

        override fun getResponseCode(): Int {
            reached.countDown()
            closed.await(5, TimeUnit.SECONDS)
            throw IOException("closed")
        }
    }
}
