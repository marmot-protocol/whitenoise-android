package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.core.SafeHttpsGet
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
import java.io.SequenceInputStream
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
    ) = runBlocking { fetchHtmlPicture(request(url, maxBytes), dependencies(connection)) }

    /** A request for the picture at [url], as on a page that names one website. */
    private fun request(
        url: String,
        maxBytes: Int = 100,
    ) = HtmlPictureRequest(url, maxBytes, setOf("a.example", "xn--bcher-kva.example"))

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

    /** A website may name itself in Unicode. The request still goes to the name the user was shown. */
    @Test fun unicodeHostNamesKeepTheirAsciiForm() {
        val shown =
            fetch("https://xn--bcher-kva.example/x") {
                if (it.path == "/x") Reply(it, 302, "https://B\u00fccher.example/y") else Reply(it)
            }
        assertArrayEquals(byteArrayOf(1), shown)
        assertEquals(List(2) { "xn--bcher-kva.example" }, requested)
        assertNull(fetch("https://a.example/x") { Reply(it, 302, "https://\u00fc.example/y") })
    }

    /** A picture past the byte limit is not kept, and is told apart from one that failed. */
    @Test fun oversizedBodiesAreDropped() {
        for (length in listOf(-1L, 3L)) {
            val request = request("https://a.example/x", maxBytes = 2)
            val reply = { url: URL -> Reply(url, body = ByteArray(3), length = length) }
            assertNull(runBlocking { fetchHtmlPicture(request, dependencies(reply)) })
            assertTrue("length $length", request.tooLarge)
        }
        val missing = request("https://a.example/x")
        assertNull(runBlocking { fetchHtmlPicture(missing, dependencies { Reply(it, 404) }) })
        assertTrue(!missing.tooLarge && missing.transferred == 0)
    }

    /** What arrived before a failure is counted. */
    @Test fun brokenTransfersAreCounted() {
        val request = request("https://a.example/x")
        val broken = { url: URL ->
            object : Reply(url) {
                override fun getInputStream() =
                    SequenceInputStream(
                        ByteArrayInputStream(ByteArray(7)),
                        object : InputStream() {
                            override fun read(): Int = throw IOException("cut off")
                        },
                    )
            }
        }
        assertNull(runBlocking { fetchHtmlPicture(request, dependencies(broken)) })
        assertEquals(7, request.transferred)
        assertTrue(!request.tooLarge)
    }

    /** Cancelling closes a connection that is still waiting for its answer, which only closing it can end. */
    @Test fun cancellingClosesTheConnection() =
        runBlocking {
            val reached = CountDownLatch(1)
            val reply = BlockedReply(URL("https://a.example/x"), reached)
            var result: ByteArray? = byteArrayOf(9)
            val job =
                launch(Dispatchers.Default) {
                    result = fetchHtmlPicture(request("https://a.example/x"), dependencies { reply })
                }
            try {
                assertTrue(reached.await(5, TimeUnit.SECONDS))
                job.cancel()
                withTimeout(5_000) { job.join() }
            } finally {
                // Frees the thread when nothing closed the connection.
                if (job.isActive) reply.disconnect()
            }
            assertTrue("the connection is closed", reply.closed.await(5, TimeUnit.SECONDS))
            assertArrayEquals("a late result must not arrive", byteArrayOf(9), result)
        }

    /** Nothing can stop the system's search for a name. Cancelling does not wait for it, and no request follows it. */
    @Test fun cancellingDoesNotWaitForANameLookup() =
        runBlocking {
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val slow =
                SafeHttpsGetDependencies(
                    resolve = {
                        reached.countDown()
                        release.await()
                        // The answer is read next, and with it whether the request may go on.
                        arrayOf(InetAddress.getByName("8.8.8.8")).also { finished.countDown() }
                    },
                    openPinnedConnection = { request ->
                        SafeHttpsGet.openPinnedConnection(request) { parsed, _, _, _, _ ->
                            requested += parsed.host
                            null
                        }
                    },
                )
            val job = launch(Dispatchers.Default) { fetchHtmlPicture(request("https://a.example/x"), slow) }
            try {
                assertTrue(reached.await(5, TimeUnit.SECONDS))
                job.cancel()
                withTimeout(5_000) { job.join() }
            } finally {
                release.countDown()
            }
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            Thread.sleep(200)
            assertTrue("no request may follow", requested.isEmpty())
        }

    private open class Reply(
        url: URL,
        private val code: Int = 200,
        private val location: String? = null,
        private val body: ByteArray = byteArrayOf(1),
        private val length: Long = -1,
    ) : HttpURLConnection(url) {
        override fun connect() = Unit

        override fun disconnect() = Unit

        override fun usingProxy() = false

        override fun getResponseCode() = code

        override fun getHeaderField(name: String?): String? = location.takeIf { name == "Location" }

        override fun getContentLengthLong() = length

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
            closed.await()
            throw IOException("closed")
        }
    }
}
