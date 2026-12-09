package dev.ipf.whitenoise.android.core.nostr

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

class NostrRelayQueryClientTest {
    @Test
    fun publicRelayDnsRejectsUnsafeHostsAndRebindingAnswers() {
        val publicAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val privateAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))

        assertEquals(
            listOf(publicAddress),
            PublicRelayDns { listOf(publicAddress) }.lookup("relay.example"),
        )
        assertThrows(UnknownHostException::class.java) {
            PublicRelayDns { listOf(publicAddress) }.lookup("127.0.0.1")
        }
        assertThrows(UnknownHostException::class.java) {
            PublicRelayDns { listOf(privateAddress) }.lookup("rebind.example")
        }
        assertThrows(UnknownHostException::class.java) {
            PublicRelayDns { listOf(publicAddress, privateAddress) }.lookup("mixed.example")
        }
    }

    @Test
    fun endpointCapLimitsOneQueryToFourConfiguredRelays() =
        runTest {
            val relays = ScriptedRelays(this, List(5) { Relay.Eose })

            val result = NostrRelayQueryClient(relays).query(relays.urls, idsFilter(EVENT_ID), timeoutMillis = 2_000)

            assertEquals(4, result.completedRelayCount)
            assertEquals(0, result.failedRelayCount)
            assertEquals(listOf(1, 1, 1, 1, 0), relays.urls.indices.map(relays::requestCount))
        }

    @Test
    fun oneFailedRelayDoesNotDiscardACompletedRelay() =
        runTest {
            val relays = ScriptedRelays(this, listOf(Relay.Eose, Relay.Unreachable))

            val result = NostrRelayQueryClient(relays).query(relays.urls, KINDS_FILTER, timeoutMillis = 2_000)

            assertEquals(1, result.completedRelayCount)
            assertEquals(1, result.failedRelayCount)
            assertEquals(emptyList<NostrEvent>(), result.events)
        }

    @Test
    fun eoseWithoutEventsCompletesAndClosesTheSocket() =
        runTest {
            val relays = ScriptedRelays(this, listOf(Relay.Eose))

            val result = NostrRelayQueryClient(relays).query(relays.urls, KINDS_FILTER, timeoutMillis = 2_000)

            assertTrue(result.events.isEmpty())
            assertEquals(1, result.completedRelayCount)
            assertEquals(1, relays.socket(0).closeCalls)
            assertEquals(0, relays.socket(0).cancelCalls)
        }

    @Test
    fun closedBeforeEoseWithoutEventsReportsFailure() =
        runTest {
            val relays = ScriptedRelays(this, listOf(Relay.Closed))

            val error = queryFailure { NostrRelayQueryClient(relays).query(relays.urls, KINDS_FILTER, 2_000) }

            assertEquals("Public relay query failed", error.message)
            assertTrue(causes(error).mapNotNull(Throwable::message).any { it.contains("rate-limited") })
        }

    @Test
    fun reachingTheEventLimitCompletesWithoutWaitingForEose() =
        runTest {
            val relays = ScriptedRelays(this, listOf(Relay.EventOnly))

            val result =
                NostrRelayQueryClient(relays)
                    .query(relays.urls, idsFilter(EVENT_ID), timeoutMillis = 2_000, maxEvents = 1)

            assertEquals(listOf(EVENT_ID), result.events.map(NostrEvent::id))
            assertEquals(1, result.completedRelayCount)
        }

    @Test
    fun timeoutCancelsTheSocketAndReportsFailure() =
        runTest {
            val relays = ScriptedRelays(this, listOf(Relay.Silent))

            val error = queryFailure { NostrRelayQueryClient(relays).query(relays.urls, KINDS_FILTER, 100) }

            assertEquals("Public relay query failed", error.message)
            assertTrue(causes(error).mapNotNull(Throwable::message).contains("Relay request timed out"))
            assertTrue(causes(error).any { it is NostrRelayTimeoutException })
            assertEquals(0, relays.socket(0).closeCalls)
            assertEquals(1, relays.socket(0).cancelCalls)
        }

    @Test
    fun queuedRelayGetsItsOwnSocketTimeoutAfterAcquiringPermit() =
        runTest {
            val relays = ScriptedRelays(this, List(3) { Relay.Silent } + Relay.Eose)

            val result =
                NostrRelayQueryClient(relays, maxConcurrentSockets = 1)
                    .query(relays.urls, KINDS_FILTER, timeoutMillis = 100)

            assertEquals(1, result.completedRelayCount)
            assertEquals(3, result.failedRelayCount)
            assertEquals(1, relays.requestCount(3))
            assertEquals("each queued relay's 100 ms starts only once it holds the single permit", 300L, currentTime)
        }

    @Test
    fun coroutineCancellationCancelsOnceAndIgnoresLateEose() =
        runTest {
            val relays = ScriptedRelays(this, listOf(Relay.Silent))
            val query =
                async(start = CoroutineStart.UNDISPATCHED) {
                    NostrRelayQueryClient(relays).query(relays.urls, KINDS_FILTER, timeoutMillis = 10_000)
                }
            runCurrent()
            val socket = relays.socket(0)
            val subscriptionId = checkNotNull(socket.subscriptionId) { "relay did not receive REQ" }

            query.cancel()
            try {
                query.await()
                fail("cancelled query resumed")
            } catch (_: CancellationException) {
                // A late terminal relay message must not revive this coroutine.
            }

            socket.deliver("EOSE", subscriptionId)
            assertTrue(query.isCancelled)
            assertEquals(0, socket.closeCalls)
            assertEquals(1, socket.cancelCalls)
        }

    private suspend fun queryFailure(query: suspend () -> Unit): IOException =
        try {
            query()
            throw AssertionError("query unexpectedly succeeded")
        } catch (error: IOException) {
            error
        }

    private fun causes(error: Throwable): List<Throwable> = generateSequence(error) { it.cause }.toList()

    private fun idsFilter(id: String): JSONObject = JSONObject().put("ids", JSONArray().put(id))

    private enum class Relay { Silent, Eose, Closed, EventOnly, Unreachable }

    /**
     * In-memory relays keyed by host. Connection callbacks run as coroutines on the test scheduler, so they arrive
     * after `newWebSocket` returns, as OkHttp delivers them; each relay answers a REQ from inside `send`.
     */
    private class ScriptedRelays(
        private val scope: CoroutineScope,
        private val relays: List<Relay>,
    ) : WebSocket.Factory {
        val urls = relays.indices.map { "wss://relay$it.example/" }
        private val sockets = mutableMapOf<Int, ScriptedSocket>()

        fun socket(index: Int): ScriptedSocket = sockets.getValue(index)

        fun requestCount(index: Int): Int = if (sockets[index]?.subscriptionId != null) 1 else 0

        override fun newWebSocket(
            request: Request,
            listener: WebSocketListener,
        ): WebSocket {
            val index =
                request.url.host
                    .removePrefix("relay")
                    .removeSuffix(".example")
                    .toInt()
            val socket = ScriptedSocket(request, listener, relays[index])
            check(sockets.put(index, socket) == null) { "relay $index opened twice" }
            scope.launch { socket.connect() }
            return socket
        }
    }

    private class ScriptedSocket(
        private val request: Request,
        private val listener: WebSocketListener,
        private val relay: Relay,
    ) : WebSocket {
        var subscriptionId: String? = null
        var closeCalls = 0
        var cancelCalls = 0

        fun connect() {
            if (relay == Relay.Unreachable) {
                listener.onFailure(this, IOException("connection refused"), null)
                return
            }
            val upgrade =
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(101)
                    .message("Switching Protocols")
                    .build()
            listener.onOpen(this, upgrade)
        }

        fun deliver(vararg frame: Any) {
            listener.onMessage(this, JSONArray(frame.toList()).toString())
        }

        override fun send(text: String): Boolean {
            val message = JSONArray(text)
            if (message.optString(0) != "REQ") return true
            val id = message.getString(1)
            subscriptionId = id
            when (relay) {
                Relay.Eose -> deliver("EOSE", id)
                Relay.Closed -> deliver("CLOSED", id, "rate-limited")
                Relay.EventOnly -> deliver("EVENT", id, event(EVENT_ID))
                Relay.Silent, Relay.Unreachable -> Unit
            }
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean {
            closeCalls++
            return true
        }

        override fun cancel() {
            cancelCalls++
        }

        override fun queueSize(): Long = 0

        override fun request(): Request = request

        private fun event(id: String): JSONObject =
            JSONObject()
                .put("id", id)
                .put("pubkey", "b".repeat(64))
                .put("created_at", 1)
                .put("kind", 1)
                .put("tags", JSONArray())
                .put("content", "event")
                .put("sig", "c".repeat(128))
    }

    private companion object {
        val EVENT_ID = "a".repeat(64)
        val KINDS_FILTER: JSONObject get() = JSONObject().put("kinds", JSONArray().put(1))
    }
}
