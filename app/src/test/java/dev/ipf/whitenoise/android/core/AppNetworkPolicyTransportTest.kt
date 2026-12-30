package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import dev.ipf.whitenoise.android.state.KeyPackageDeletionResult
import dev.ipf.whitenoise.android.state.RelayListEditPlan
import dev.ipf.whitenoise.android.state.RelayResolveTimeCheckResult
import dev.ipf.whitenoise.android.state.deleteKeyPackageThroughSafeSourceRelays
import dev.ipf.whitenoise.android.state.relayUrlResolveTimeCheckResult
import dev.ipf.whitenoise.android.state.requiredRelaysResolveTimeCheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Verifies SOCKS5/Tor policy parsing, Tor RESOLVE, tunnel CONNECT, fail-closed auth, and relay DNS gating. */
class AppNetworkPolicyTransportTest {
    @After
    fun tearDown() {
        AppNetworkPolicy.clearRouteForTest()
    }

    /** Verifies strict numeric IPv4 and IPv6 proxy endpoint parsing with zero DNS fallback. */
    @Test
    fun parsesNumericProxyEndpointsAndRejectsHostnamesOrZeroPort() {
        assertEquals("127.0.0.1" to 9050, parseNumericProxyEndpoint("127.0.0.1:9050"))
        assertEquals("::1" to 9050, parseNumericProxyEndpoint("[::1]:9050"))
        assertNull(parseNumericProxyEndpoint("localhost:9050"))
        assertNull(parseNumericProxyEndpoint("proxy.example:1080"))
        assertNull(parseNumericProxyEndpoint("127.0.0.1:0"))
        assertNull(parseNumericProxyEndpoint("127.0.0.1:70000"))
        assertNull(parseNumericProxyEndpoint("[::1%eth0]:9050"))
        assertNull(parseNumericProxyEndpoint(""))
    }

    /** Verifies MDK NetworkStatusFfi maps Off, unauthenticated Required, and authenticated Required fail-closed. */
    @Test
    fun mapsMdkNetworkStatusToRouteWithFailClosedAuth() {
        assertEquals(
            AppNetworkRoute.Direct,
            NetworkStatusFfi(
                mode = NetworkModeFfi.OFF,
                proxyEndpoint = null,
                authenticated = false,
                torEgress = false,
            ).toAppNetworkRoute(),
        )
        assertEquals(
            AppNetworkRoute.Socks5("127.0.0.1", 9050, torEgress = true),
            NetworkStatusFfi(
                mode = NetworkModeFfi.REQUIRED,
                proxyEndpoint = "127.0.0.1:9050",
                authenticated = false,
                torEgress = true,
            ).toAppNetworkRoute(),
        )
        val authenticatedRoute =
            NetworkStatusFfi(
                mode = NetworkModeFfi.REQUIRED,
                proxyEndpoint = "127.0.0.1:1080",
                authenticated = true,
                torEgress = false,
            ).toAppNetworkRoute()
        assertTrue(authenticatedRoute is AppNetworkRoute.FailClosed)
        assertTrue(authenticatedRoute.skipsLocalRelayDns)
    }

    /** Verifies Tor mode resolves via SOCKS5 RESOLVE (0xF0) without touching local DNS and vets private replies. */
    @Test
    fun torEgressUsesTorResolveWithoutLocalDnsAndRejectsPrivateReplies() {
        val localDnsCalled = AtomicBoolean(false)
        val requestedHost = AtomicReference<String?>()
        withMockSocks5Server(resolveReplyIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)) { port, record ->
            AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", port, torEgress = true)) {
                val resolved =
                    AppNetworkTransport.resolveHost("example.com") {
                        localDnsCalled.set(true)
                        arrayOf(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)))
                    }
                requestedHost.set(record.resolvedHost.get())
                assertEquals(1, resolved.size)
                assertEquals("93.184.216.34", resolved.first().hostAddress)
            }
        }
        assertFalse("Tor egress must never call local DNS", localDnsCalled.get())
        assertEquals("example.com", requestedHost.get())

        withMockSocks5Server(resolveReplyIp = byteArrayOf(127, 0, 0, 1)) { port, _ ->
            AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", port, torEgress = true)) {
                try {
                    AppNetworkTransport.resolveHost("rebind.example") {
                        fail("Local DNS must not run in Tor mode")
                        emptyArray()
                    }
                    fail("Expected private Tor RESOLVE reply to be rejected")
                } catch (_: UnknownHostException) {
                    // Expected SSRF block.
                }
            }
        }
    }

    /** Verifies OkHttp AppProxySocketFactory tunnels TCP CONNECT through SOCKS5 and relays payload bytes. */
    @Test
    fun socks5SocketFactoryTunnelsConnectThroughProxy() {
        val targetIp = InetAddress.getByAddress("example.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        withMockSocks5Server(connectPayload = "PONG".toByteArray(Charsets.US_ASCII)) { port, record ->
            AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", port, torEgress = false)) {
                val socket = AppProxySocketFactory().createSocket()
                socket.use { s ->
                    s.connect(InetSocketAddress(targetIp, 443), 5_000)
                    val reply = ByteArray(4)
                    DataInputStream(s.getInputStream()).readFully(reply)
                    assertEquals("PONG", String(reply, Charsets.US_ASCII))
                }
            }
            assertArrayEquals(targetIp.address, record.connectedIp.get())
            assertEquals(443, record.connectedPort.get())
        }
    }

    /** Verifies SOCKS5 tunnel rejects private and loopback targets before opening a connection to the proxy. */
    @Test
    fun socks5SocketFactoryRefusesPrivateDestinationBeforeDialingProxy() {
        val proxyServer = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 500 }
        val accepted = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        val acceptTask =
            executor.submit {
                runCatching {
                    proxyServer.accept().use { accepted.set(true) }
                }
            }
        try {
            AppNetworkPolicy.withRouteForTest(
                AppNetworkRoute.Socks5("127.0.0.1", proxyServer.localPort, torEgress = false),
            ) {
                listOf(
                    InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
                    InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)),
                    InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)),
                ).forEach { privateIp ->
                    try {
                        AppProxySocketFactory().createSocket().use { socket ->
                            socket.connect(InetSocketAddress(privateIp, 443), 2_000)
                        }
                        fail("Expected private target ${privateIp.hostAddress} to be rejected before dialing proxy")
                    } catch (_: IOException) {
                        // Expected non-public tunnel rejection.
                    }
                }
            }
            acceptTask.get(2, TimeUnit.SECONDS)
            assertFalse("Private destination must never reach the SOCKS5 proxy", accepted.get())
        } finally {
            runCatching { proxyServer.close() }
            executor.shutdownNow()
        }
    }

    /** Verifies unreachable SOCKS5 proxy fails closed instead of falling back to direct connections. */
    @Test
    fun unreachableProxyFailsClosedWithoutDirectFallback() {
        val unusedPort = ServerSocket(0).use { it.localPort }
        AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", unusedPort, torEgress = true)) {
            val localDnsCalled = AtomicBoolean(false)
            try {
                AppProxyDns(
                    localDns =
                        Dns {
                            localDnsCalled.set(true)
                            listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                        },
                ).lookup("example.com")
                fail("Expected unreachable Tor proxy to fail DNS lookup")
            } catch (_: UnknownHostException) {
                // Expected fail-closed behavior.
            }
            assertFalse("Unreachable Tor proxy must not fall back to local DNS", localDnsCalled.get())

            try {
                val target = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
                AppProxySocketFactory().createSocket().use { socket ->
                    socket.connect(InetSocketAddress(target, 443), 2_000)
                }
                fail("Expected unreachable SOCKS5 proxy to fail socket connect")
            } catch (_: IOException) {
                // Expected fail-closed behavior.
            }
        }
    }

    /** Verifies authenticated/unavailable FailClosed route blocks DNS, sockets, and HTTPS before any I/O. */
    @Test
    fun failClosedRouteBlocksAllAndroidTransportsBeforeIo() {
        AppNetworkPolicy.withRouteForTest(AppNetworkRoute.FailClosed("authenticated_proxy_credentials_unavailable")) {
            val localDnsCalled = AtomicBoolean(false)
            try {
                AppNetworkTransport.resolveHost("example.com") {
                    localDnsCalled.set(true)
                    arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                }
                fail("Expected FailClosed to block resolveHost")
            } catch (_: ProxyRouteBlockedException) {
                // Expected.
            }
            assertFalse(localDnsCalled.get())

            try {
                AppNetworkTransport.openHttpsConnection(URL("https://93.184.216.34/test"))
                fail("Expected FailClosed to block openHttpsConnection")
            } catch (_: ProxyRouteBlockedException) {
                // Expected.
            }

            try {
                AppProxySocketFactory().createSocket()
                fail("Expected FailClosed to block createSocket")
            } catch (_: ProxyRouteBlockedException) {
                // Expected.
            }
        }
    }

    /** Verifies RelayUrlPolicy skips local DNS under required proxy routes and keeps running it in Direct mode. */
    @Test
    fun relayUrlResolveTimeCheckSkipsLocalDnsUnderRequiredProxy() {
        val calls = AtomicInteger(0)
        val countingResolver: (String) -> Array<InetAddress>? = {
            calls.incrementAndGet()
            arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        }

        AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", 9050, torEgress = true)) {
            assertEquals(
                RelayResolveTimeCheckResult.Passed,
                relayUrlResolveTimeCheckResult("wss://relay.example.com", countingResolver),
            )
        }
        assertEquals(0, calls.get())

        AppNetworkPolicy.withRouteForTest(
            AppNetworkRoute.FailClosed("authenticated_proxy_credentials_unavailable", allowsMdkRelayTraffic = true),
        ) {
            assertEquals(
                RelayResolveTimeCheckResult.Passed,
                relayUrlResolveTimeCheckResult("wss://relay.example.com", countingResolver),
            )
        }
        assertEquals(0, calls.get())

        AppNetworkPolicy.withRouteForTest(
            AppNetworkRoute.FailClosed("saved_network_policy_unavailable", allowsMdkRelayTraffic = false),
        ) {
            assertEquals(
                RelayResolveTimeCheckResult.Unavailable,
                relayUrlResolveTimeCheckResult("wss://relay.example.com", countingResolver),
            )
            val plan =
                RelayListEditPlan(
                    relays = listOf("wss://relay.example.com"),
                    requiredRelays = listOf("wss://relay.example.com"),
                )
            assertEquals(
                RelayResolveTimeCheckResult.Unavailable,
                requiredRelaysResolveTimeCheckResult(plan, countingResolver),
            )
        }
        assertEquals(0, calls.get())

        AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Direct) {
            assertEquals(
                RelayResolveTimeCheckResult.Passed,
                relayUrlResolveTimeCheckResult("wss://relay.example.com", countingResolver),
            )
        }
        assertEquals(1, calls.get())
    }

    /** Verifies KeyPackage deletion skips local platform DNS under Socks5 and fails closed under FailClosed. */
    @Test
    fun keyPackageDeletionSkipsPlatformDnsUnderProxyAndFailsClosed() {
        val dnsCalls = AtomicInteger(0)
        val deletedRelays = AtomicReference<List<String>?>(null)
        val allowedClassification =
            listOf(
                RelayEndpointClassificationFfi(
                    endpoint = "wss://relay.example.com",
                    normalizedEndpoint = "wss://relay.example.com",
                    policy = RelayEndpointPolicyFfi.ALLOWED,
                ),
            )
        val countingResolve: suspend (String) -> Array<InetAddress>? = {
            dnsCalls.incrementAndGet()
            arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        }

        AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", 9050, torEgress = true)) {
            val result =
                runBlocking {
                    deleteKeyPackageThroughSafeSourceRelays(
                        sourceRelays = listOf("wss://relay.example.com"),
                        classify = { allowedClassification },
                        resolve = countingResolve,
                        delete = { relays -> deletedRelays.set(relays) },
                    )
                }
            assertEquals(KeyPackageDeletionResult.Deleted, result)
            assertEquals(listOf("wss://relay.example.com"), deletedRelays.get())
            assertEquals(0, dnsCalls.get())
        }

        deletedRelays.set(null)
        AppNetworkPolicy.withRouteForTest(
            AppNetworkRoute.FailClosed(
                reason = "authenticated_proxy_credentials_unavailable",
                allowsMdkRelayTraffic = true,
            ),
        ) {
            val result =
                runBlocking {
                    deleteKeyPackageThroughSafeSourceRelays(
                        sourceRelays = listOf("wss://relay.example.com"),
                        classify = { allowedClassification },
                        resolve = countingResolve,
                        delete = { relays -> deletedRelays.set(relays) },
                    )
                }
            assertEquals(KeyPackageDeletionResult.Deleted, result)
            assertEquals(listOf("wss://relay.example.com"), deletedRelays.get())
            assertEquals(0, dnsCalls.get())
            val httpsBlocked =
                runCatching { AppNetworkTransport.openHttpsConnection(URL("https://93.184.216.34/test")) }
                    .exceptionOrNull()
            assertTrue(httpsBlocked is ProxyRouteBlockedException)
        }
    }

    /** Fails closed without platform DNS when KeyPackage deletion sees an unreadable network policy. */
    @Test
    fun keyPackageDeletionFailsClosedWhenNetworkPolicyUnavailable() {
        val dnsCalls = AtomicInteger(0)
        val deletedRelays = AtomicReference<List<String>?>(null)
        val allowedClassification =
            listOf(
                RelayEndpointClassificationFfi(
                    endpoint = "wss://relay.example.com",
                    normalizedEndpoint = "wss://relay.example.com",
                    policy = RelayEndpointPolicyFfi.ALLOWED,
                ),
            )
        AppNetworkPolicy.withRouteForTest(
            AppNetworkRoute.FailClosed("policy_read_failed", allowsMdkRelayTraffic = false),
        ) {
            val result =
                runBlocking {
                    deleteKeyPackageThroughSafeSourceRelays(
                        sourceRelays = listOf("wss://relay.example.com"),
                        classify = { allowedClassification },
                        resolve = {
                            dnsCalls.incrementAndGet()
                            arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                        },
                        delete = { relays -> deletedRelays.set(relays) },
                    )
                }
            assertEquals(KeyPackageDeletionResult.HostVerificationUnavailable, result)
            assertNull(deletedRelays.get())
            assertEquals(0, dnsCalls.get())
        }
    }

    /** Verifies a trickling SOCKS5 proxy cannot extend Tor RESOLVE past its single overall deadline. */
    @Test
    fun torResolveEnforcesOverallAbsoluteDeadlineAgainstTricklingProxy() {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        executor.submit {
            runCatching {
                server.accept().use { client ->
                    val input = client.getInputStream()
                    val output = client.getOutputStream()
                    input.read(ByteArray(3))
                    output.write(byteArrayOf(0x05, 0x00))
                    output.flush()
                    input.read(ByteArray(64))
                    // Trickle 1 byte every 80ms; 10 bytes would take 800ms if timeout reset per read.
                    for (b in byteArrayOf(0x05, 0x00, 0x00, 0x01, 93, 184.toByte(), 216.toByte(), 34, 0, 0)) {
                        Thread.sleep(80)
                        output.write(b.toInt())
                        output.flush()
                    }
                }
            }
        }
        try {
            val startNanos = System.nanoTime()
            try {
                Socks5Client.resolveTorHost(
                    proxyAddress = InetSocketAddress(InetAddress.getByName("127.0.0.1"), server.localPort),
                    hostname = "slow.example.com",
                    timeoutMillis = 180,
                )
                fail("Expected SocketTimeoutException at overall deadline")
            } catch (_: SocketTimeoutException) {
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
                assertTrue("Expected lookup to abort near 180ms deadline, took ${elapsedMs}ms", elapsedMs < 600)
            }
        } finally {
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    /** Verifies caller cancellation closes an in-flight Tor RESOLVE socket immediately. */
    @Test
    fun torResolveCancellationClosesActiveSocketImmediately() {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val abortHook = AtomicReference<(() -> Unit)?>(null)
        val executor = Executors.newFixedThreadPool(2)
        executor.submit {
            runCatching {
                server.accept().use { client ->
                    accepted.countDown()
                    client.getInputStream().read() // Hold connection open until client aborts.
                    Thread.sleep(5_000)
                }
            }
        }
        try {
            val lookupFuture =
                executor.submit<Throwable?> {
                    runCatching {
                        Socks5Client.resolveTorHost(
                            proxyAddress = InetSocketAddress(InetAddress.getByName("127.0.0.1"), server.localPort),
                            hostname = "stalled.example.com",
                            timeoutMillis = 10_000,
                            registerAbort = { abortHook.set(it) },
                        )
                    }.exceptionOrNull()
                }
            assertTrue(accepted.await(2, TimeUnit.SECONDS))
            val cancelStart = System.nanoTime()
            val abort = checkNotNull(abortHook.get())
            abort()
            val error = lookupFuture.get(2, TimeUnit.SECONDS)
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)
            assertTrue("Expected IOException after socket abort, got $error", error is IOException)
            assertTrue("Expected immediate abort, took ${cancelElapsedMs}ms", cancelElapsedMs < 1_000)
        } finally {
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    /** Rejects non-ASCII Unicode digits as numeric IP literals so Tor mode never passes them to OS DNS. */
    @Test
    fun nonAsciiDigitsAreRejectedAsNumericIpLiteralsAndNeverTouchLocalDns() {
        val arabicIpv4 = "\u0661.\u0661.\u0661.\u0661"
        assertNull(parseNumericIpLiteral(arabicIpv4))
        assertNull(parseNumericProxyEndpoint("$arabicIpv4:1080"))
        assertNull(parseNumericProxyEndpoint("127.0.0.1:\u0661\u0660\u0668\u0660"))
        val localDnsCalled = AtomicBoolean(false)
        withMockSocks5Server(resolveReplyIp = byteArrayOf(93, 184.toByte(), 216.toByte(), 34)) { port, record ->
            AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", port, torEgress = true)) {
                val resolved =
                    AppNetworkTransport.resolveHost(arabicIpv4) {
                        localDnsCalled.set(true)
                        error("Local DNS must not run in Tor mode")
                    }
                assertFalse(localDnsCalled.get())
                assertEquals("93.184.216.34", resolved.single().hostAddress)
                assertEquals(java.net.IDN.toASCII(arabicIpv4), record.resolvedHost.get())
            }
        }
    }

    /** Verifies OkHttp Call.cancel() closes an in-flight Tor RESOLVE socket without waiting for timeout. */
    @Test
    fun okHttpCallCancelAbortsInFlightTorDnsImmediately() {
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        executor.submit {
            runCatching {
                server.accept().use { client ->
                    accepted.countDown()
                    client.getInputStream().read()
                    Thread.sleep(5_000)
                }
            }
        }
        try {
            val client = OkHttpClient.Builder().applyAppNetworkPolicy().build()
            val call = client.newCall(Request.Builder().url("https://stalled-okhttp.example.com/").build())
            val route = AppNetworkRoute.Socks5("127.0.0.1", server.localPort, torEgress = true)
            val resultFuture =
                executor.submit<Throwable?> {
                    AppNetworkPolicy.withRouteForTest(route) {
                        runCatching { call.execute().close() }.exceptionOrNull()
                    }
                }
            assertTrue(accepted.await(2, TimeUnit.SECONDS))
            val cancelStart = System.nanoTime()
            call.cancel()
            val error = resultFuture.get(2, TimeUnit.SECONDS)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)
            assertTrue("Expected IOException after OkHttp call.cancel(), got $error", error is IOException)
            assertTrue("Expected immediate OkHttp Tor DNS abort, took ${elapsedMs}ms", elapsedMs < 1_500)
        } finally {
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    /** Verifies a cancelled or expired OkHttp call waiting on root lease fails closed before lease release. */
    @Test
    fun okHttpCallCancelWhileRootLeaseIsHeldReleasesThreadBeforeLeaseRelease() =
        runBlocking {
            val leaseHeld = CountDownLatch(1)
            val releaseLease = CountDownLatch(1)
            val leaseJob =
                launch(Dispatchers.IO) {
                    MarmotClientRootGate.withLease {
                        leaseHeld.countDown()
                        releaseLease.await(5, TimeUnit.SECONDS)
                    }
                }
            val executor = Executors.newSingleThreadExecutor()
            try {
                assertTrue(leaseHeld.await(2, TimeUnit.SECONDS))
                val enteredLookup = CountDownLatch(1)
                AppNetworkPolicy.setRouteProviderForTest {
                    enteredLookup.countDown()
                    AppNetworkPolicy.loadPreClientRouteForTest()
                }
                val expired =
                    AppNetworkTransport.withResolveContext(
                        deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(60),
                    ) {
                        AppNetworkPolicy.loadPreClientRouteForTest()
                    }
                assertTrue("Expected FailClosed when lease budget expires", expired is AppNetworkRoute.FailClosed)

                val client = OkHttpClient.Builder().applyAppNetworkPolicy().build()
                val call = client.newCall(Request.Builder().url("https://relay.zapstore.dev/").build())
                val resultFuture =
                    executor.submit<Throwable?> { runCatching { call.execute().close() }.exceptionOrNull() }
                assertTrue(enteredLookup.await(2, TimeUnit.SECONDS))
                Thread.sleep(40)
                val cancelStart = System.nanoTime()
                call.cancel()
                val error = resultFuture.get(2, TimeUnit.SECONDS)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)
                assertTrue("Expected IOException when cancelled behind root lease, got $error", error is IOException)
                assertTrue("Expected cancellation before root lease release, took ${elapsedMs}ms", elapsedMs < 1_000)
            } finally {
                AppNetworkPolicy.clearRouteForTest()
                releaseLease.countDown()
                leaseJob.join()
                executor.shutdownNow()
            }
        }

    /** Verifies Direct mode honors a configured system HTTP proxy while SOCKS5 mode ignores it. */
    @Test
    fun directModeHonorsSystemHttpProxyWhileSocks5ModeBypassesIt() {
        val proxyServer = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
        val requestLine = AtomicReference<String?>(null)
        val executor = Executors.newSingleThreadExecutor()
        val serverTask =
            executor.submit {
                proxyServer.accept().use { client ->
                    client.soTimeout = 5_000
                    val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                    requestLine.set(reader.readLine())
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }
                    val body = "ok-via-system-proxy"
                    val response =
                        "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    client.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                    client.getOutputStream().flush()
                }
            }
        val systemProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyServer.localPort))
        val systemSelector =
            object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(systemProxy)

                override fun connectFailed(
                    uri: URI?,
                    sa: SocketAddress?,
                    ioe: IOException?,
                ) = Unit
            }
        try {
            val client =
                OkHttpClient
                    .Builder()
                    .applyAppNetworkPolicy(systemProxySelector = { systemSelector })
                    .build()
            AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Direct) {
                client.newCall(Request.Builder().url("http://example.com/health").build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("ok-via-system-proxy", response.body.string())
                }
            }
            serverTask.get(5, TimeUnit.SECONDS)
            assertEquals("GET http://example.com/health HTTP/1.1", requestLine.get())

            AppNetworkPolicy.withRouteForTest(AppNetworkRoute.Socks5("127.0.0.1", 9050, torEgress = true)) {
                assertEquals(
                    listOf(Proxy.NO_PROXY),
                    AppNetworkProxySelector(systemProxySelector = { systemSelector })
                        .select(URI("https://example.com/")),
                )
            }
        } finally {
            runCatching { proxyServer.close() }
            executor.shutdownNow()
        }
    }
}

private class MockSocks5Record {
    val resolvedHost = AtomicReference<String?>()
    val connectedIp = AtomicReference<ByteArray?>()
    val connectedPort = AtomicInteger(-1)
}

private fun withMockSocks5Server(
    resolveReplyIp: ByteArray = byteArrayOf(93, 184.toByte(), 216.toByte(), 34),
    connectPayload: ByteArray = ByteArray(0),
    block: (port: Int, record: MockSocks5Record) -> Unit,
) {
    val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 10_000 }
    val record = MockSocks5Record()
    val executor = Executors.newSingleThreadExecutor()
    val task =
        executor.submit {
            server.accept().use { client ->
                client.soTimeout = 5_000
                handleMockSocks5Client(client, resolveReplyIp, connectPayload, record)
            }
        }
    try {
        block(server.localPort, record)
        task.get(10, TimeUnit.SECONDS)
    } finally {
        runCatching { server.close() }
        executor.shutdownNow()
    }
}

private fun handleMockSocks5Client(
    client: Socket,
    resolveReplyIp: ByteArray,
    connectPayload: ByteArray,
    record: MockSocks5Record,
) {
    val input = DataInputStream(client.getInputStream())
    val output = client.getOutputStream()
    assertEquals(0x05, input.readUnsignedByte())
    val methodCount = input.readUnsignedByte()
    val methods = ByteArray(methodCount).also(input::readFully)
    assertTrue(methods.contains(0x00))
    output.write(byteArrayOf(0x05, 0x00))
    output.flush()

    assertEquals(0x05, input.readUnsignedByte())
    val command = input.readUnsignedByte()
    assertEquals(0x00, input.readUnsignedByte())
    val atyp = input.readUnsignedByte()
    when (command) {
        0xF0 -> {
            assertEquals(0x03, atyp)
            val len = input.readUnsignedByte()
            val hostBytes = ByteArray(len).also(input::readFully)
            input.readUnsignedShort()
            record.resolvedHost.set(String(hostBytes, Charsets.US_ASCII))
            val replyAtyp: Byte = if (resolveReplyIp.size == 16) 0x04 else 0x01
            output.write(byteArrayOf(0x05, 0x00, 0x00, replyAtyp) + resolveReplyIp + byteArrayOf(0x00, 0x00))
            output.flush()
        }
        0x01 -> {
            val ipLen = if (atyp == 0x04) 16 else 4
            record.connectedIp.set(ByteArray(ipLen).also(input::readFully))
            record.connectedPort.set(input.readUnsignedShort())
            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
            if (connectPayload.isNotEmpty()) output.write(connectPayload)
            output.flush()
        }
        else -> fail("Unexpected SOCKS5 command: $command")
    }
}
