package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.core.DirectoryLookupCache
import dev.ipf.whitenoise.android.core.Lud16Resolver
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.core.NostrEventReference
import dev.ipf.whitenoise.android.core.SniPinningSocketFactoryCache
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.core.nostr.NostrRelayQueryClient
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardResolver
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.PublicEventCardRefreshThrottle
import dev.ipf.whitenoise.android.ui.conversation.nostr.toCardModel
import dev.ipf.whitenoise.android.updates.AppUpdateRepository
import dev.ipf.whitenoise.android.updates.ZapstoreReleaseClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocketFactory

/**
 * Regression invariants for Android control-plane, relay, and directory bandwidth reductions:
 * profile freshness/backoff, event-card refresh throttling, NIP-05/LUD-16 caching, TLS socket
 * factory reuse, foreground brief-switch cooldown, exact-ID relay hedging, and incremental
 * Zapstore update checks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BandwidthControlPlaneInvariantsTest {
    @Test
    fun profileRefreshGateAppliesHydratedCooldownAndExponentialMissingBackoff() {
        val gate = ProfileRefreshPolicy.createGate()
        val alice = "a".repeat(64)
        val ghost = "b".repeat(64)
        var now = 1_000L

        assertTrue(gate.tryStart(alice, now))
        gate.finish(alice, now, hydrated = true)
        assertFalse(gate.tryStart(alice, now + 29L * 60_000L))
        assertTrue(gate.tryStart(alice, now + 30L * 60_000L))

        val expectedBackoffs = listOf(120_000L, 300_000L, 900_000L, 1_800_000L, 1_800_000L)
        expectedBackoffs.forEach { expected ->
            assertTrue(gate.tryStart(ghost, now))
            gate.finish(ghost, now, hydrated = false)
            assertFalse(gate.tryStart(ghost, now + expected - 1L))
            now += expected
        }

        // Hydrating resets backoff and applies the standard hydrated cooldown.
        assertTrue(gate.tryStart(ghost, now))
        gate.finish(ghost, now, hydrated = true)
        assertFalse(gate.tryStart(ghost, now + 29L * 60_000L))
        assertTrue(gate.tryStart(ghost, now + 30L * 60_000L))
    }

    @Test
    fun activeAccountRelayCacheReusesWithinTtlAndInvalidatesOnAccountSwitchOrClear() =
        runBlocking {
            var now = 1_000L
            val reads = AtomicInteger()
            val cache = ActiveAccountRelayCache(ttlMillis = 60_000L, nowMillis = { now })

            val first =
                cache.getOrRead("acct-a") {
                    reads.incrementAndGet()
                    listOf("wss://relay-a.example")
                }
            val second =
                cache.getOrRead("acct-a") {
                    reads.incrementAndGet()
                    listOf("wss://relay-a2.example")
                }
            assertEquals(listOf("wss://relay-a.example"), first)
            assertEquals(first, second)
            assertEquals(1, reads.get())

            val switched =
                cache.getOrRead("acct-b") {
                    reads.incrementAndGet()
                    listOf("wss://relay-b.example")
                }
            assertEquals(listOf("wss://relay-b.example"), switched)
            assertEquals(2, reads.get())

            cache.clear()
            cache.getOrRead("acct-b") {
                reads.incrementAndGet()
                listOf("wss://relay-b.example")
            }
            assertEquals(3, reads.get())

            // Transient read failure (null) falls back to emptyList without poisoning the cache.
            assertEquals(emptyList<String>(), cache.getOrRead("acct-c") { null })
            assertEquals(
                listOf("wss://relay-c.example"),
                cache.getOrRead("acct-c") {
                    reads.incrementAndGet()
                    listOf("wss://relay-c.example")
                },
            )
            assertEquals(4, reads.get())

            // A read in flight across clear() must not repopulate the cache.
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val inFlight =
                async {
                    cache.getOrRead("acct-d") {
                        started.complete(Unit)
                        release.await()
                        listOf("wss://stale.example")
                    }
                }
            started.await()
            cache.clear()
            release.complete(Unit)
            assertEquals(listOf("wss://stale.example"), inFlight.await())
            assertEquals(
                listOf("wss://fresh.example"),
                cache.getOrRead("acct-d") { listOf("wss://fresh.example") },
            )
        }

    @Test
    fun eventCardThrottleSkipsRepeatedLoadedRefreshesAcrossReopensWhileRetryBypasses() =
        runTest {
            var nowNanos = 1_000L
            val throttle =
                PublicEventCardRefreshThrottle(
                    immutableLoadedIntervalNanos = 60L * 60L * 1_000_000_000L,
                    addressableLoadedIntervalNanos = 15L * 60L * 1_000_000_000L,
                    nanoTime = { nowNanos },
                )
            val noteRef = NostrEventReference.Event("a".repeat(64))
            val addrRef = NostrEventReference.Address(30_023u, "b".repeat(64), "article-1")
            val noteLoaded = NostrEventCardState.Loaded(sampleEvent("a".repeat(64)).toCardModel())
            val addrLoaded = NostrEventCardState.Loaded(sampleEvent("c".repeat(64)).toCardModel())
            val refreshes = AtomicInteger()

            val sharedSnapshots =
                dev.ipf.whitenoise.android.ui.conversation.nostr
                    .NostrEventCardSnapshots()
            repeat(12) {
                val resolver =
                    NostrEventCardResolver(
                        parentScope = this,
                        readCached = { refs ->
                            refs.map { if (it == noteRef.stableId) noteLoaded else addrLoaded }
                        },
                        refresh = { raw ->
                            refreshes.incrementAndGet()
                            if (raw == noteRef.stableId) noteLoaded else addrLoaded
                        },
                        snapshots = sharedSnapshots,
                    ).apply {
                        refreshThrottle = throttle
                        refreshThrottleScope = "acct-1:1"
                    }
                resolver.state(noteRef)
                resolver.state(addrRef)
                runCurrent()
                resolver.close()
            }
            assertEquals(2, refreshes.get())

            // A different conversation (distinct snapshots store) still refreshes addressable cards,
            // while a different account refreshes both immutable and addressable cards.
            val otherConversation =
                NostrEventCardResolver(
                    parentScope = this,
                    readCached = { refs -> refs.map { if (it == noteRef.stableId) noteLoaded else addrLoaded } },
                    refresh = { raw ->
                        refreshes.incrementAndGet()
                        if (raw == noteRef.stableId) noteLoaded else addrLoaded
                    },
                ).apply {
                    refreshThrottle = throttle
                    refreshThrottleScope = "acct-1:1"
                }
            otherConversation.state(noteRef)
            otherConversation.state(addrRef)
            runCurrent()
            assertEquals(3, refreshes.get())
            otherConversation.close()

            // Advancing 20 minutes refreshes the addressable naddr card, while immutable note stays throttled.
            nowNanos += 20L * 60L * 1_000_000_000L
            val reopened =
                NostrEventCardResolver(
                    parentScope = this,
                    readCached = { refs -> refs.map { if (it == noteRef.stableId) noteLoaded else addrLoaded } },
                    refresh = { raw ->
                        refreshes.incrementAndGet()
                        if (raw == noteRef.stableId) noteLoaded else addrLoaded
                    },
                    snapshots = sharedSnapshots,
                ).apply {
                    refreshThrottle = throttle
                    refreshThrottleScope = "acct-1:1"
                }
            val noteState = reopened.state(noteRef)
            reopened.state(addrRef)
            runCurrent()
            assertEquals(4, refreshes.get())

            // Explicit retry always bypasses the throttle.
            reopened.retry(noteRef, noteState)
            runCurrent()
            assertEquals(5, refreshes.get())
            reopened.close()
        }

    @Test
    fun eventCardThrottleNeverSuppressesOverlappingUnresolvedCard() =
        runTest {
            val throttle = PublicEventCardRefreshThrottle(nanoTime = { 1_000L })
            val noteRef = NostrEventReference.Event("d".repeat(64))
            val loaded = NostrEventCardState.Loaded(sampleEvent("d".repeat(64)).toCardModel())
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val refreshes = AtomicInteger()

            val firstResolver =
                NostrEventCardResolver(
                    parentScope = this,
                    readCached = { listOf(loaded) },
                    refresh = {
                        refreshes.incrementAndGet()
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                        loaded
                    },
                ).apply {
                    refreshThrottle = throttle
                    refreshThrottleScope = "acct-1:1"
                }
            firstResolver.state(noteRef)
            runCurrent()
            firstStarted.await()

            // A second resolver with an uncached Loading card must refresh immediately even while first is in flight.
            val secondResolver =
                NostrEventCardResolver(
                    parentScope = this,
                    readCached = { listOf(null) },
                    refresh = {
                        refreshes.incrementAndGet()
                        loaded
                    },
                ).apply {
                    refreshThrottle = throttle
                    refreshThrottleScope = "acct-1:1"
                }
            val secondState = secondResolver.state(noteRef)
            runCurrent()
            assertEquals(loaded, secondState.value)
            assertEquals(2, refreshes.get())

            releaseFirst.complete(Unit)
            runCurrent()
            firstResolver.close()
            secondResolver.close()
        }

    @Test
    fun directoryLookupCacheDeduplicatesConcurrentAndRepeatedNip05AndLud16Lookups() =
        runBlocking {
            var now = 10_000L
            val nip05Fetches = AtomicInteger()
            val nip05Cache = DirectoryLookupCache<String?>(isPositive = { it != null }, nowMillis = { now })
            val gate = CompletableDeferred<Unit>()
            val expectedHex = "d".repeat(64)
            val nip05Body = """{"names":{"alice":"$expectedHex"}}"""

            val concurrent =
                (1..5).map {
                    async {
                        Nip05Resolver.resolveWithCache("alice@example.com", nip05Cache) {
                            nip05Fetches.incrementAndGet()
                            gate.await()
                            nip05Body
                        }
                    }
                }
            gate.complete(Unit)
            assertEquals(List(5) { expectedHex }, concurrent.awaitAll())
            assertEquals(1, nip05Fetches.get())

            // Repeated lookup within positive TTL serves from cache.
            repeat(5) {
                assertEquals(
                    expectedHex,
                    Nip05Resolver.resolveWithCache("ALICE@EXAMPLE.COM", nip05Cache) {
                        nip05Fetches.incrementAndGet()
                        nip05Body
                    },
                )
            }
            assertEquals(1, nip05Fetches.get())

            // LUD-16 negative result caches for negative TTL then re-fetches.
            val lud16Fetches = AtomicInteger()
            val lud16Cache = DirectoryLookupCache<Boolean>(isPositive = { it }, nowMillis = { now })
            assertFalse(
                Lud16Resolver.resolveWithCache("bob@example.com", lud16Cache) {
                    lud16Fetches.incrementAndGet()
                    null
                },
            )
            assertFalse(
                Lud16Resolver.resolveWithCache("bob@example.com", lud16Cache) {
                    lud16Fetches.incrementAndGet()
                    null
                },
            )
            assertEquals(1, lud16Fetches.get())
            now += DirectoryLookupCache.DEFAULT_NEGATIVE_TTL_MILLIS + 1L
            assertTrue(
                Lud16Resolver.resolveWithCache("bob@example.com", lud16Cache) {
                    lud16Fetches.incrementAndGet()
                    """{"tag":"payRequest","callback":"https://example.com/cb",""" +
                        """"minSendable":1000,"maxSendable":5000}"""
                },
            )
            assertEquals(2, lud16Fetches.get())
        }

    @Test
    fun sniPinningSocketFactoryCacheReusesInstancePerDelegateAndHost() {
        SniPinningSocketFactoryCache.clearForTests()
        val delegate = SSLSocketFactory.getDefault() as SSLSocketFactory
        val first = SniPinningSocketFactoryCache.forHost(delegate, "Example.COM")
        val second = SniPinningSocketFactoryCache.forHost(delegate, "example.com")
        val other = SniPinningSocketFactoryCache.forHost(delegate, "other.example.com")

        assertSame(first, second)
        assertNotSame(first, other)
    }

    @Test
    fun foregroundCatchUpCooldownSkipsBriefSwitchUnlessStateChanged() {
        var now = 5_000L
        val cooldown = ForegroundCatchUpCooldown(cooldownMillis = 15_000L, elapsedRealtimeMs = { now })
        val key = AccountCatchUpKey(accountRef = "acct-1", runtimeGeneration = 1, networkGeneration = 1L)

        assertFalse(cooldown.shouldSkip(key, pendingPushWakeGeneration = 0L))
        cooldown.recordSuccess(key)

        now += 8_000L
        assertTrue(cooldown.shouldSkip(key, pendingPushWakeGeneration = 0L))
        assertFalse(cooldown.shouldSkip(key, pendingPushWakeGeneration = null))
        assertFalse(cooldown.shouldSkip(key, pendingPushWakeGeneration = 2L))
        assertFalse(cooldown.shouldSkip(key.copy(networkGeneration = 2L), pendingPushWakeGeneration = 0L))
        assertFalse(cooldown.shouldSkip(key.copy(accountRef = "acct-2"), pendingPushWakeGeneration = 0L))

        now += 7_000L
        assertFalse(cooldown.shouldSkip(key, pendingPushWakeGeneration = 0L))
    }

    @Test
    fun exactIdRelayQueryOpensOnlyPrimarySocketOnFastHit() =
        runTest {
            val eventId = "e".repeat(64)
            val openedSockets = AtomicInteger()
            val factory =
                HedgedTestRelayFactory(
                    scope = this,
                    relayCount = 4,
                    delayByRelayMs = listOf(0L, 0L, 0L, 0L),
                    eventIdByRelay = listOf(eventId, eventId, eventId, eventId),
                    openedSockets = openedSockets,
                )
            val result =
                NostrRelayQueryClient(factory).query(
                    relayUrls = factory.urls,
                    filter = JSONObject().put("ids", JSONArray().put(eventId)),
                    maxEvents = 1,
                )

            assertEquals(listOf(eventId), result.events.map(NostrEvent::id))
            assertEquals(1, openedSockets.get())
        }

    @Test
    fun exactIdRelayQueryHedgesWhenPrimaryMissesOrIsSlow() =
        runTest {
            val eventId = "f".repeat(64)
            val openedSockets = AtomicInteger()
            val factory =
                HedgedTestRelayFactory(
                    scope = this,
                    relayCount = 4,
                    delayByRelayMs = listOf(5_000L, 10L, 5_000L, 5_000L),
                    eventIdByRelay = listOf(null, eventId, eventId, eventId),
                    openedSockets = openedSockets,
                )
            val result =
                NostrRelayQueryClient(factory).query(
                    relayUrls = factory.urls,
                    filter = JSONObject().put("ids", JSONArray().put(eventId)),
                    timeoutMillis = 10_000L,
                    maxEvents = 1,
                )

            assertEquals(listOf(eventId), result.events.map(NostrEvent::id))
            assertTrue(openedSockets.get() >= 2)
        }

    @Test
    fun exactIdRelayQueryHedgesWhenPrimaryReturnsRejectedEvent() =
        runTest {
            val eventId = "9".repeat(64)
            val openedSockets = AtomicInteger()
            val factory =
                HedgedTestRelayFactory(
                    scope = this,
                    relayCount = 3,
                    delayByRelayMs = listOf(0L, 10L, 5_000L),
                    eventIdByRelay = listOf(eventId, eventId, eventId),
                    openedSockets = openedSockets,
                    contentByRelay = listOf("spoofed", "authentic", "authentic"),
                )
            val result =
                NostrRelayQueryClient(factory).query(
                    relayUrls = factory.urls,
                    filter = JSONObject().put("ids", JSONArray().put(eventId)),
                    timeoutMillis = 10_000L,
                    maxEvents = 1,
                    acceptEvent = { it.content == "authentic" },
                )

            assertEquals(listOf("authentic"), result.events.map(NostrEvent::content))
            assertTrue(openedSockets.get() >= 2)
        }

    @Test
    fun zapstoreIncrementalQuerySendsSinceWatermarkAndPreservesReleasesBehind() =
        runTest {
            val receivedFilters = mutableListOf<JSONObject>()
            val eventsSent = AtomicInteger()
            val releases = mutableListOf(1_700_000_100L to "2026.5.1", 1_700_000_200L to "2026.5.2")
            val factory =
                IncrementalZapstoreRelayFactory(
                    scope = this,
                    releaseTimestamps = releases,
                    receivedFilters = receivedFilters,
                    eventsSent = eventsSent,
                )
            val client =
                ZapstoreReleaseClient(
                    httpClient = factory,
                    relayUrl = "wss://zapstore-test.example/",
                    publisherPubkey = "c".repeat(64),
                    verifyEvent = { true },
                )

            val context = RuntimeEnvironment.getApplication().applicationContext
            context
                .getSharedPreferences("darkmatter_app_updates", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            var nowMs = 1_700_000_500_000L
            val repository =
                AppUpdateRepository(
                    context = context,
                    fetchLatestRelease = null,
                    currentTimeMillis = { nowMs },
                    selfUpdateEnabled = true,
                    automaticNetworkAllowed = { true },
                    ioDispatcher = Dispatchers.Unconfined,
                ).apply { fetchIncrementalReleaseOverride = client::fetchLatestIncremental }

            val day1 = requireNotNull(repository.refreshAutomatically("2026.5.0"))
            assertEquals("2026.5.2", day1.latestVersion)
            assertEquals(2, day1.releasesBehind)
            assertFalse(receivedFilters.last().has("since"))
            assertEquals(2, eventsSent.get())

            // Day 2 automatic check sends inclusive since = 1_700_000_200 and discovers a same-second release.
            releases += 1_700_000_200L to "2026.5.3"
            nowMs += AppUpdateRepository.CHECK_INTERVAL_MS
            val day2 = requireNotNull(repository.refreshAutomatically("2026.5.0"))
            assertEquals("2026.5.3", day2.latestVersion)
            assertEquals(3, day2.releasesBehind)
            assertEquals(1_700_000_200L, receivedFilters.last().getLong("since"))
            assertEquals(4, eventsSent.get())

            // Manual Check now bypasses watermark and performs a full authoritative check.
            val manual = repository.refresh("2026.5.0")
            assertEquals("2026.5.3", manual.latestVersion)
            assertFalse(receivedFilters.last().has("since"))
            assertEquals(7, eventsSent.get())

            // After the 7-day full reconciliation interval, automatic check performs a full check again.
            nowMs += AppUpdateRepository.FULL_RECONCILE_INTERVAL_MS
            val day9 = requireNotNull(repository.refreshAutomatically("2026.5.0"))
            assertEquals("2026.5.3", day9.latestVersion)
            assertFalse(receivedFilters.last().has("since"))
        }

    private fun sampleEvent(id: String): NostrEvent =
        NostrEvent(
            id = id,
            pubkey = "1".repeat(64),
            createdAt = 1_700_000_000L,
            kind = 1,
            tags = emptyList(),
            content = "Note content",
            sig = "0".repeat(128),
        )

    private class HedgedTestRelayFactory(
        private val scope: CoroutineScope,
        relayCount: Int,
        private val delayByRelayMs: List<Long>,
        private val eventIdByRelay: List<String?>,
        private val openedSockets: AtomicInteger,
        private val contentByRelay: List<String>? = null,
    ) : WebSocket.Factory {
        val urls = (0 until relayCount).map { "wss://hedge-$it.example/" }

        override fun newWebSocket(
            request: Request,
            listener: WebSocketListener,
        ): WebSocket {
            openedSockets.incrementAndGet()
            val index =
                request.url.host
                    .removePrefix("hedge-")
                    .removeSuffix(".example")
                    .toInt()
            val socket =
                object : WebSocket {
                    override fun request(): Request = request

                    override fun queueSize(): Long = 0

                    override fun send(text: String): Boolean {
                        val self = this
                        val msg = JSONArray(text)
                        if (msg.optString(0) == "REQ") {
                            val subId = msg.getString(1)
                            scope.launch {
                                val waitMs = delayByRelayMs[index]
                                if (waitMs > 0L) delay(waitMs)
                                eventIdByRelay[index]?.let { id ->
                                    val event =
                                        JSONObject()
                                            .put("id", id)
                                            .put("pubkey", "1".repeat(64))
                                            .put("created_at", 1L)
                                            .put("kind", 1)
                                            .put("tags", JSONArray())
                                            .put("content", contentByRelay?.get(index) ?: "ok")
                                            .put("sig", "0".repeat(128))
                                    val frame =
                                        JSONArray()
                                            .put("EVENT")
                                            .put(subId)
                                            .put(event)
                                            .toString()
                                    listener.onMessage(self, frame)
                                }
                                listener.onMessage(self, JSONArray().put("EOSE").put(subId).toString())
                            }
                        }
                        return true
                    }

                    override fun send(bytes: ByteString): Boolean = true

                    override fun close(
                        code: Int,
                        reason: String?,
                    ): Boolean = true

                    override fun cancel() = Unit
                }
            scope.launch {
                val upgrade =
                    Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .build()
                listener.onOpen(socket, upgrade)
            }
            return socket
        }
    }

    private class IncrementalZapstoreRelayFactory(
        private val scope: CoroutineScope,
        private val releaseTimestamps: List<Pair<Long, String>>,
        private val receivedFilters: MutableList<JSONObject>,
        private val eventsSent: AtomicInteger,
    ) : WebSocket.Factory {
        override fun newWebSocket(
            request: Request,
            listener: WebSocketListener,
        ): WebSocket {
            val socket =
                object : WebSocket {
                    override fun request(): Request = request

                    override fun queueSize(): Long = 0

                    override fun send(text: String): Boolean {
                        val msg = JSONArray(text)
                        if (msg.optString(0) == "REQ") {
                            val subId = msg.getString(1)
                            val filter = msg.getJSONObject(2)
                            receivedFilters += filter
                            val since = filter.optLong("since", 0L)
                            releaseTimestamps.forEachIndexed { idx, (ts, ver) ->
                                if (since == 0L || ts >= since) {
                                    eventsSent.incrementAndGet()
                                    val event =
                                        JSONObject()
                                            .put("id", "%064x".format(idx + 1))
                                            .put("pubkey", "c".repeat(64))
                                            .put("created_at", ts)
                                            .put("kind", 30063)
                                            .put(
                                                "tags",
                                                JSONArray()
                                                    .put(JSONArray().put("i").put("dev.ipf.whitenoise.android"))
                                                    .put(JSONArray().put("version").put(ver)),
                                            ).put("content", "")
                                            .put("sig", "d".repeat(128))
                                    listener.onMessage(
                                        this,
                                        JSONArray()
                                            .put("EVENT")
                                            .put(subId)
                                            .put(event)
                                            .toString(),
                                    )
                                }
                            }
                            listener.onMessage(this, JSONArray().put("EOSE").put(subId).toString())
                        }
                        return true
                    }

                    override fun send(bytes: ByteString): Boolean = true

                    override fun close(
                        code: Int,
                        reason: String?,
                    ): Boolean = true

                    override fun cancel() = Unit
                }
            scope.launch {
                val upgrade =
                    Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .build()
                listener.onOpen(socket, upgrade)
            }
            return socket
        }
    }
}
