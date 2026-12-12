package dev.ipf.whitenoise.android.core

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
import java.util.concurrent.TimeUnit

/**
 * Behaviour coverage for the absolute request deadline around the response-header read and between pinned
 * address attempts. A fake monotonic clock spends the budget inside the transport call under test, so each
 * test proves that call ran and that the deadline check after it, not an earlier one, stopped the request.
 */
class SafeHttpsGetDeadlineTest {
    private val clock = FakeClock()

    /** A header read that starts late in the budget gets only the remaining time, not the full read timeout. */
    @Test
    fun responseHeaderReadTimeoutIsClampedToTheRemainingRequestDeadline() {
        val response = DeadlineHttpConnection(URL(TEST_URL))

        val result =
            get(
                openPinnedConnection = {
                    clock.advanceMillis(REQUEST_BUDGET_MILLIS - REMAINING_MILLIS)
                    response
                },
            )

        assertArrayEquals(BODY, result)
        assertEquals(REMAINING_MILLIS.toInt(), response.readTimeoutAtResponseRead)
    }

    /** A deadline spent while the response headers arrive rejects the hop before content checks or body reads. */
    @Test
    fun deadlineSpentDuringTheResponseHeaderReadRejectsBeforeTheBody() {
        var contentTypeChecks = 0
        val response = DeadlineHttpConnection(URL(TEST_URL)) { clock.advanceMillis(REQUEST_BUDGET_MILLIS) }

        val result =
            get(
                contentTypeAllowed = {
                    contentTypeChecks += 1
                    true
                },
                openPinnedConnection = { response },
            )

        assertNull(result)
        val headerReadTimeout = response.readTimeoutAtResponseRead
        assertEquals("the header read must start inside the budget", READ_TIMEOUT_MILLIS, headerReadTimeout)
        assertEquals("content type must not be consulted after the deadline", 0, contentTypeChecks)
        assertEquals("the body must not be opened after the deadline", 0, response.inputStreamOpens)
        assertTrue(response.disconnected)
    }

    /** A connect attempt that outlives the request deadline ends address fallback instead of trying the next IP. */
    @Test
    fun pinnedAddressFallbackStopsOnceTheRequestDeadlineIsSpent() {
        val deadline = clock.nanos + TimeUnit.MILLISECONDS.toNanos(ADDRESS_BUDGET_MILLIS)
        val first = DeadlineHttpConnection(URL(TEST_URL), onConnect = { clock.advanceMillis(ADDRESS_BUDGET_MILLIS) })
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
                        nanoTime = clock::nanos,
                    ),
                connectionFactory = { _, address, connectTimeout, readTimeout, _ ->
                    attempts += address
                    assertEquals("connect timeout must fit the deadline", ADDRESS_BUDGET_MILLIS.toInt(), connectTimeout)
                    assertEquals("read timeout must fit the deadline", ADDRESS_BUDGET_MILLIS.toInt(), readTimeout)
                    if (attempts.size == 1) first else DeadlineHttpConnection(URL(TEST_URL))
                },
            )

        assertNull(result)
        assertEquals("no address may be tried after the deadline", listOf(DUAL_ADDRESSES.first()), attempts)
        assertEquals(1, first.connects)
        assertTrue(first.disconnected)
    }

    /** A deadline spent during the final EOF body read rejects the response and disconnects. */
    @Test
    fun deadlineSpentDuringFinalBodyReadRejectsResponseAndDisconnects() {
        val response =
            DeadlineHttpConnection(
                url = URL(TEST_URL),
                bodyStream = {
                    eofHookStream { clock.advanceMillis(REQUEST_BUDGET_MILLIS) }
                },
            )

        val result = get(openPinnedConnection = { response })

        assertNull(result)
        assertTrue(response.disconnected)
    }

    /** A final EOF body read completing within the monotonic budget returns the body and disconnects. */
    @Test
    fun finalBodyReadCompletingWithinBudgetReturnsBodyAndDisconnects() {
        val response =
            DeadlineHttpConnection(
                url = URL(TEST_URL),
                bodyStream = {
                    eofHookStream { clock.advanceMillis(REQUEST_BUDGET_MILLIS - 1L) }
                },
            )

        val result = get(openPinnedConnection = { response })

        assertArrayEquals(BODY, result)
        assertTrue(response.disconnected)
    }

    /** Cancellation arriving during the final EOF body read rejects the response and disconnects. */
    @Test
    fun cancellationDuringFinalBodyReadRejectsResponseAndDisconnects() {
        var cancelRequest: (() -> Unit)? = null
        val response =
            DeadlineHttpConnection(
                url = URL(TEST_URL),
                bodyStream = {
                    eofHookStream { cancelRequest?.invoke() }
                },
            )

        val result =
            get(
                registerCancellation = { cancelRequest = it },
                openPinnedConnection = { response },
            )

        assertNull(result)
        assertTrue(response.disconnected)
    }

    private fun eofHookStream(onEofRead: () -> Unit): InputStream =
        object : InputStream() {
            private var servedBody = false

            override fun read(): Int = -1

            override fun read(
                b: ByteArray,
                off: Int,
                len: Int,
            ): Int =
                if (!servedBody) {
                    servedBody = true
                    BODY.copyInto(b, off, 0, minOf(len, BODY.size))
                    minOf(len, BODY.size)
                } else {
                    onEofRead()
                    -1
                }
        }

    /** Runs [SafeHttpsGet.get] for [TEST_URL] on the fake clock with the given pinned transport. */
    private fun get(
        contentTypeAllowed: (String?) -> Boolean = { true },
        registerCancellation: (onCancelled: () -> Unit) -> Unit = {},
        openPinnedConnection: (SafeHttpsPinnedRequest) -> HttpURLConnection?,
    ): ByteArray? =
        SafeHttpsGet.get(
            url = TEST_URL,
            maxBodyBytes = 32,
            connectTimeoutMillis = READ_TIMEOUT_MILLIS,
            readTimeoutMillis = READ_TIMEOUT_MILLIS,
            contentTypeAllowed = contentTypeAllowed,
            registerCancellation = registerCancellation,
            dependencies = SafeHttpsGetDependencies({ PUBLIC_ADDRESSES }, openPinnedConnection, clock::nanos),
        )

    /** A monotonic clock that moves only when a test advances it. */
    private class FakeClock {
        var nanos = 1_000_000_000L
            private set

        fun advanceMillis(millis: Long) {
            nanos += TimeUnit.MILLISECONDS.toNanos(millis)
        }
    }

    /**
     * A hop that records the timeout in force when headers are read. [beforeResponse] stands in for a slow
     * server; [onConnect] runs before each connect attempt, which then fails when [onConnect] is set.
     */
    private class DeadlineHttpConnection(
        url: URL,
        private val onConnect: (() -> Unit)? = null,
        private val bodyStream: () -> InputStream = { ByteArrayInputStream(BODY) },
        private val beforeResponse: () -> Unit = {},
    ) : HttpURLConnection(url) {
        var readTimeoutAtResponseRead: Int? = null
        var inputStreamOpens = 0
        var connects = 0
        var disconnected = false

        override fun connect() {
            connects += 1
            val slowConnect = onConnect ?: return
            slowConnect()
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
            return bodyStream()
        }
    }

    private companion object {
        const val TEST_URL = "https://example.test/path"

        // Equal connect and read timeouts give a request budget of twice the read timeout.
        const val READ_TIMEOUT_MILLIS = 250
        const val REQUEST_BUDGET_MILLIS = 2L * READ_TIMEOUT_MILLIS
        const val REMAINING_MILLIS = 100L
        const val ADDRESS_BUDGET_MILLIS = 200L
        val BODY = "{}".toByteArray()
        val PUBLIC_ADDRESSES: Array<InetAddress> = arrayOf(InetAddress.getByName("8.8.8.8"))
        val DUAL_ADDRESSES: Array<InetAddress> =
            arrayOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("1.1.1.1"))
    }
}
