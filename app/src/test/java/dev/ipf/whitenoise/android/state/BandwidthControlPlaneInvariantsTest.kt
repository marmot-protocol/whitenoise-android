package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.core.DirectoryLookupCache
import dev.ipf.whitenoise.android.core.DirectoryLookupOutcome
import dev.ipf.whitenoise.android.core.Lud16Resolver
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.updates.AppUpdateRepository
import dev.ipf.whitenoise.android.updates.ZapstoreReleaseClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression invariants for control-plane bandwidth reductions: hydrated profile cooldown and
 * missing-profile exponential backoff (without penalizing offline failures), foreground catch-up
 * cooldown, NIP-05/LUD-16 directory lookup caching with transient-failure bypass and cancellation
 * handoff, and incremental Zapstore update checks with weekly full reconciliation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BandwidthControlPlaneInvariantsTest {
    /** Verifies hydrated profiles use the 30-minute cooldown while missing profiles back off exponentially. */
    @Test
    fun profileRefreshGateAppliesHydratedCooldownAndExponentialMissingBackoff() {
        val gate = ProfileRefreshPolicy.createGate()
        val hydratedPubkey = "a".repeat(64)
        val missingPubkey = "b".repeat(64)
        var now = 1_000_000L

        assertTrue(gate.tryStart(hydratedPubkey, now))
        gate.finish(hydratedPubkey, now, hydrated = true)
        assertFalse(gate.tryStart(hydratedPubkey, now + 29L * 60L * 1_000L))
        assertTrue(gate.tryStart(hydratedPubkey, now + ProfileRefreshPolicy.HYDRATED_PROFILE_REFRESH_COOLDOWN_MILLIS))

        for (stepMs in ProfileRefreshPolicy.MISSING_PROFILE_BACKOFF_MILLIS) {
            assertTrue("expected retry allowed at $now", gate.tryStart(missingPubkey, now))
            gate.finish(missingPubkey, now, hydrated = false)
            assertFalse("expected blocked before $stepMs ms", gate.tryStart(missingPubkey, now + stepMs - 1L))
            now += stepMs
        }
        assertTrue(gate.tryStart(missingPubkey, now))
        gate.finish(missingPubkey, now, hydrated = true)
        assertFalse(gate.tryStart(missingPubkey, now + 29L * 60L * 1_000L))
    }

    /** Verifies offline or cancelled refresh failures keep the current backoff step instead of escalating it. */
    @Test
    fun profileRefreshGateDoesNotAdvanceMissingBackoffOnTransientFailure() {
        val gate = ProfileRefreshPolicy.createGate()
        val pubkey = "d".repeat(64)
        val baselineStep = ProfileRefreshPolicy.MISSING_PROFILE_BACKOFF_MILLIS.first()
        var now = 1_000_000L

        repeat(4) {
            assertTrue(gate.tryStart(pubkey, now))
            gate.finish(pubkey, now, hydrated = false, failed = true)
            assertFalse(gate.tryStart(pubkey, now + baselineStep - 1L))
            now += baselineStep
        }
        assertTrue(gate.tryStart(pubkey, now))
    }

    /** Verifies brief foreground switches skip catch-up unless push, account, runtime, or network changed. */
    @Test
    fun foregroundCatchUpCooldownSkipsBriefSwitchAndBypassesOnPushOrStateChange() {
        var nowMs = 10_000L
        val cooldown = ForegroundCatchUpCooldown(cooldownMillis = 15_000L, elapsedRealtimeMs = { nowMs })
        val keyA = AccountCatchUpKey("acct-a", runtimeGeneration = 1, networkGeneration = 1L)

        assertFalse(cooldown.shouldSkip(keyA, pendingPushWakeGeneration = 0L))
        cooldown.recordSuccess(keyA)

        nowMs += 5_000L
        assertTrue(cooldown.shouldSkip(keyA, pendingPushWakeGeneration = 0L))
        assertFalse(cooldown.shouldSkip(keyA, pendingPushWakeGeneration = null))
        assertFalse(cooldown.shouldSkip(keyA, pendingPushWakeGeneration = 1L))
        assertFalse(cooldown.shouldSkip(keyA.copy(networkGeneration = 2L), pendingPushWakeGeneration = 0L))
        assertFalse(cooldown.shouldSkip(keyA.copy(accountRef = "acct-b"), pendingPushWakeGeneration = 0L))
        assertFalse(cooldown.shouldSkip(keyA.copy(runtimeGeneration = 2), pendingPushWakeGeneration = 0L))

        nowMs += 10_000L
        assertFalse(cooldown.shouldSkip(keyA, pendingPushWakeGeneration = 0L))
    }

    /** Verifies concurrent NIP-05/LUD-16 lookups coalesce and transient null fetches are never cached. */
    @Test
    fun directoryLookupLeavesTransientFailuresUncachedWhileCachingDefinitiveResults() =
        runTest {
            var nowMs = 100_000L
            val nip05Cache =
                DirectoryLookupCache<String>(positiveTtlMillis = 60_000L, negativeTtlMillis = 10_000L) {
                    nowMs
                }
            val lud16Cache =
                DirectoryLookupCache<Unit>(positiveTtlMillis = 60_000L, negativeTtlMillis = 10_000L) {
                    nowMs
                }
            val pubkey = "e".repeat(64)
            val validLud16 =
                """{"tag":"payRequest","callback":"https://pay.example/cb","minSendable":1000,"maxSendable":5000}"""

            // Transient fetch failure (null body) must never poison subsequent retries inside negative TTL.
            val lud16Fetches = AtomicInteger()
            assertFalse(
                Lud16Resolver.resolveWithCache("alice@pay.example", lud16Cache) {
                    if (lud16Fetches.incrementAndGet() == 1) null else validLud16
                },
            )
            assertTrue(
                Lud16Resolver.resolveWithCache("alice@pay.example", lud16Cache) {
                    if (lud16Fetches.incrementAndGet() == 1) null else validLud16
                },
            )
            assertEquals(2, lud16Fetches.get())
            // Cached positive answer serves with zero additional fetches until TTL expires.
            assertTrue(Lud16Resolver.resolveWithCache("alice@pay.example", lud16Cache) { error("cached") })

            // Definitive negative (valid HTTP 200 body without the user) IS cached for negativeTtlMillis.
            val nip05Fetches = AtomicInteger()
            assertNull(
                Nip05Resolver.resolveWithCache("bob@nostr.example", nip05Cache) {
                    nip05Fetches.incrementAndGet()
                    """{"names":{"alice":"$pubkey"}}"""
                },
            )
            assertNull(Nip05Resolver.resolveWithCache("bob@nostr.example", nip05Cache) { error("cached") })
            assertEquals(1, nip05Fetches.get())
            nowMs += 10_000L
            assertEquals(
                pubkey,
                Nip05Resolver.resolveWithCache("bob@nostr.example", nip05Cache) {
                    nip05Fetches.incrementAndGet()
                    """{"names":{"bob":"$pubkey"}}"""
                },
            )
            assertEquals(2, nip05Fetches.get())
        }

    /** Verifies cancelling the owner of an in-flight directory lookup hands off cleanly to joined callers. */
    @Test
    fun directoryLookupHandsOffJoinedWaiterWhenOwnerIsCancelled() =
        runTest {
            val cache = DirectoryLookupCache<String>(nowMillis = { 1_000L })
            val firstStarted = CompletableDeferred<Unit>()
            val firstHold = CompletableDeferred<Unit>()
            val calls = AtomicInteger()

            val owner =
                launch {
                    cache.getOrResolve("alice@example.com") {
                        calls.incrementAndGet()
                        firstStarted.complete(Unit)
                        firstHold.await()
                        DirectoryLookupOutcome.Found("owner-result")
                    }
                }
            firstStarted.await()

            val joiner =
                async {
                    cache.getOrResolve("alice@example.com") {
                        calls.incrementAndGet()
                        DirectoryLookupOutcome.Found("joiner-result")
                    }
                }
            owner.cancelAndJoin()

            assertEquals(DirectoryLookupOutcome.Found("joiner-result"), joiner.await())
            assertEquals(2, calls.get())
        }

    /** Verifies an in-flight directory lookup finishing after clear() does not refill the cache. */
    @Test
    fun directoryLookupClearPreventsInFlightRefill() =
        runTest {
            val cache = DirectoryLookupCache<String>(nowMillis = { 1_000L })
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = AtomicInteger()

            val inFlight =
                async {
                    cache.getOrResolve("bob@example.com") {
                        calls.incrementAndGet()
                        started.complete(Unit)
                        release.await()
                        DirectoryLookupOutcome.Found("stale-result")
                    }
                }
            started.await()
            cache.clear()
            release.complete(Unit)
            assertEquals(DirectoryLookupOutcome.Found("stale-result"), inFlight.await())

            val fresh =
                cache.getOrResolve("bob@example.com") {
                    calls.incrementAndGet()
                    DirectoryLookupOutcome.Found("fresh-result")
                }
            assertEquals(DirectoryLookupOutcome.Found("fresh-result"), fresh)
            assertEquals(2, calls.get())
        }

    /** Verifies automatic Zapstore checks send inclusive `since` and reconcile withdrawn releases weekly. */
    @Test
    fun zapstoreIncrementalQuerySendsSinceWatermarkAndRunsWeeklyFullReconciliation() =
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

            // After the 7-day full reconciliation interval, automatic check runs full and drops withdrawn releases.
            releases.removeAt(releases.lastIndex)
            nowMs += AppUpdateRepository.FULL_RECONCILE_INTERVAL_MS
            val day9 = requireNotNull(repository.refreshAutomatically("2026.5.0"))
            assertEquals("2026.5.2", day9.latestVersion)
            assertFalse(receivedFilters.last().has("since"))
        }

    /** Fake Zapstore WebSocket relay factory serving kind-30063 release events honoring `since`. */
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
