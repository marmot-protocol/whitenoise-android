package dev.ipf.whitenoise.android.core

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
import java.util.concurrent.TimeUnit

/**
 * Behaviour coverage for the absolute request deadline around the response-header read and between pinned
 * address attempts. The injected transport is already connected, so these are the only guards that spend real
 * budget; each wait is bounded by the request's own short deadline. A runner stall that spends the budget early
 * meets an earlier deadline check, so each test accepts that outcome instead of timing out.
 */
class SafeHttpsGetDeadlineTest {
    /** A header read that starts late in the budget gets only the remaining time, not the full read timeout. */
    @Test
    fun responseHeaderReadTimeoutIsClampedToTheRemainingRequestDeadline() {
        val response = DeadlineHttpConnection(URL(TEST_URL))

        val result =
            SafeHttpsGet.get(
                url = TEST_URL,
                maxBodyBytes = 32,
                connectTimeoutMillis = READ_TIMEOUT_MILLIS,
                readTimeoutMillis = READ_TIMEOUT_MILLIS,
                dependencies =
                    SafeHttpsGetDependencies(
                        resolve = { PUBLIC_ADDRESSES },
                        openPinnedConnection = { request ->
                            awaitRemainingBelow(request.requestDeadlineNanos, READ_TIMEOUT_MILLIS - CLAMP_MARGIN_MILLIS)
                            response
                        },
                    ),
            )

        val observed = response.readTimeoutAtResponseRead
        if (observed == null) {
            // A stalled runner spent the whole budget before the header read; the clamp rejects that too.
            assertNull(result)
        } else {
            assertTrue(
                "header read timeout $observed must be clamped below the configured $READ_TIMEOUT_MILLIS ms",
                observed in 1 until READ_TIMEOUT_MILLIS,
            )
        }
    }

    /** A deadline spent while the response headers arrive rejects the hop before content checks or body reads. */
    @Test
    fun deadlineSpentDuringTheResponseHeaderReadRejectsBeforeTheBody() {
        var contentTypeChecks = 0
        var response: DeadlineHttpConnection? = null

        val result =
            SafeHttpsGet.get(
                url = TEST_URL,
                maxBodyBytes = 32,
                connectTimeoutMillis = READ_TIMEOUT_MILLIS,
                readTimeoutMillis = READ_TIMEOUT_MILLIS,
                contentTypeAllowed = {
                    contentTypeChecks += 1
                    true
                },
                dependencies =
                    SafeHttpsGetDependencies(
                        resolve = { PUBLIC_ADDRESSES },
                        openPinnedConnection = { request ->
                            DeadlineHttpConnection(URL(TEST_URL)) {
                                awaitRemainingBelow(request.requestDeadlineNanos, belowMillis = 0)
                            }.also { response = it }
                        },
                    ),
            )

        // A stalled runner can spend the budget before the header read; an earlier deadline check rejects that too.
        assertNull(result)
        assertEquals("content type must not be consulted after the deadline", 0, contentTypeChecks)
        response?.let { hop ->
            assertEquals("the body must not be opened after the deadline", 0, hop.inputStreamOpens)
            assertTrue(hop.disconnected)
        }
    }

    /** A connect attempt that outlives the request deadline ends address fallback instead of trying the next IP. */
    @Test
    fun pinnedAddressFallbackStopsOnceTheRequestDeadlineIsSpent() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ADDRESS_BUDGET_MILLIS.toLong())
        val first = DeadlineHttpConnection(URL(TEST_URL), connectUntilDeadline = deadline)
        val attempts = mutableListOf<InetAddress>()

        val result =
            SafeHttpsGet.openPinnedConnection(
                request =
                    SafeHttpsPinnedRequest(
                        parsed = URL(TEST_URL),
                        addresses = DUAL_ADDRESSES,
                        requestDeadlineNanos = deadline,
                        connectTimeoutMillis = 5_000,
                        readTimeoutMillis = 5_000,
                        requestHeaders = emptyMap(),
                    ),
                connectionFactory = { _, address, connectTimeout, readTimeout, _ ->
                    attempts += address
                    assertTrue("connect timeout must fit the deadline", connectTimeout <= ADDRESS_BUDGET_MILLIS)
                    assertTrue("read timeout must fit the deadline", readTimeout <= ADDRESS_BUDGET_MILLIS)
                    if (attempts.size == 1) first else DeadlineHttpConnection(URL(TEST_URL))
                },
            )

        assertNull(result)
        // A stalled runner can spend the budget before the first attempt, which the same check also stops.
        assertTrue("no address may be tried after the deadline: $attempts", attempts.size <= 1)
        if (attempts.isNotEmpty()) {
            assertEquals(DUAL_ADDRESSES.first(), attempts.single())
            assertTrue(first.disconnected)
        }
    }

    /**
     * A connected hop that records the timeout in force when headers are read. [beforeResponse] stands in for a
     * slow server; [connectUntilDeadline] makes connect fail only once that deadline has passed.
     */
    private class DeadlineHttpConnection(
        url: URL,
        private val connectUntilDeadline: Long? = null,
        private val beforeResponse: () -> Unit = {},
    ) : HttpURLConnection(url) {
        var readTimeoutAtResponseRead: Int? = null
        var inputStreamOpens = 0
        var disconnected = false

        override fun connect() {
            val deadline = connectUntilDeadline ?: return
            awaitRemainingBelow(deadline, belowMillis = 0)
            throw IOException("connect timed out")
        }

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun getResponseCode(): Int {
            readTimeoutAtResponseRead = readTimeout
            beforeResponse()
            return HttpURLConnection.HTTP_OK
        }

        override fun getContentType(): String = "application/json"

        override fun getContentLengthLong(): Long = BODY.size.toLong()

        override fun getInputStream(): InputStream {
            inputStreamOpens += 1
            return ByteArrayInputStream(BODY)
        }
    }

    private companion object {
        const val TEST_URL = "https://example.test/path"

        // Equal connect and read timeouts give a request budget of twice the read timeout.
        const val READ_TIMEOUT_MILLIS = 250
        const val CLAMP_MARGIN_MILLIS = 20
        const val ADDRESS_BUDGET_MILLIS = 200
        val BODY = "{}".toByteArray()
        val PUBLIC_ADDRESSES: Array<InetAddress> = arrayOf(InetAddress.getByName("8.8.8.8"))
        val DUAL_ADDRESSES: Array<InetAddress> =
            arrayOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("1.1.1.1"))

        /** Sleeps until less than [belowMillis] of the request budget remains; bounded by the deadline itself. */
        fun awaitRemainingBelow(
            deadlineNanos: Long,
            belowMillis: Int,
        ) {
            val threshold = TimeUnit.MILLISECONDS.toNanos(belowMillis.toLong())
            while (deadlineNanos - System.nanoTime() >= threshold) Thread.sleep(1)
        }
    }
}
