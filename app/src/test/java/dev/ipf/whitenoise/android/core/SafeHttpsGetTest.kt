package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.URL
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class SafeHttpsGetTest {
    @Test
    fun keepsHeadersOnSameOriginRedirect() {
        val headers =
            mapOf(
                "Authorization" to "Bearer secret",
                "Cookie" to "sid=secret",
                "Accept" to "application/json",
            )

        assertEquals(
            headers,
            SafeHttpsGet.headersForHop(
                requestHeaders = headers,
                original = URL("https://example.com/start"),
                current = URL("https://example.com/next"),
            ),
        )
    }

    @Test
    fun stripsSensitiveHeadersOnCrossOriginRedirect() {
        val filtered =
            SafeHttpsGet.headersForHop(
                requestHeaders =
                    mapOf(
                        "Authorization" to "Bearer secret",
                        "authorization" to "Bearer lower",
                        "Cookie" to "sid=secret",
                        "Proxy-Authorization" to "Basic secret",
                        "Accept" to "application/json",
                        "User-Agent" to "WhiteNoise",
                    ),
                original = URL("https://example.com/start"),
                current = URL("https://images.example.net/next"),
            )

        assertEquals("application/json", filtered["Accept"])
        assertEquals("WhiteNoise", filtered["User-Agent"])
        assertFalse(filtered.containsKey("Authorization"))
        assertFalse(filtered.containsKey("authorization"))
        assertFalse(filtered.containsKey("Cookie"))
        assertFalse(filtered.containsKey("Proxy-Authorization"))
    }

    @Test
    fun requestDeadlineUsesAnAbsoluteBudgetBeyondOneReadTimeout() {
        assertEquals(
            20_000L,
            SafeHttpsGet.requestDeadlineMillis(connectTimeoutMillis = 5_000, readTimeoutMillis = 10_000),
        )
        assertEquals(
            15_000L,
            SafeHttpsGet.requestDeadlineMillis(connectTimeoutMillis = 12_000, readTimeoutMillis = 3_000),
        )
    }

    @Test
    fun deadlineExceededTreatsPastDeadlineAsExpired() {
        assertTrue(SafeHttpsGet.deadlineExceeded(System.nanoTime() - 1_000_000L))
        assertFalse(SafeHttpsGet.deadlineExceeded(System.nanoTime() + 60_000_000_000L))
    }

    @Test
    fun timeoutIsClampedToTheRemainingAbsoluteDeadline() {
        val now = 1_000_000_000L

        assertEquals(
            250,
            SafeHttpsGet.timeoutMillisWithinDeadline(
                configuredTimeoutMillis = 5_000,
                deadlineNanos = now + 250_000_000L,
                nowNanos = now,
            ),
        )
        assertEquals(
            1,
            SafeHttpsGet.timeoutMillisWithinDeadline(
                configuredTimeoutMillis = 5_000,
                deadlineNanos = now + 1L,
                nowNanos = now,
            ),
        )
        assertEquals(
            null,
            SafeHttpsGet.timeoutMillisWithinDeadline(
                configuredTimeoutMillis = 5_000,
                deadlineNanos = now,
                nowNanos = now,
            ),
        )
    }

    @Test
    fun getRejectsInvalidAuthoritiesBeforeResolvingOrOpening() {
        val invalidUrls =
            listOf(
                "http://example.test/path",
                "https://user:secret@example.test/path",
                "https://example.test:444/path",
                "https://127.0.0.1/path",
            )

        invalidUrls.forEach { url ->
            var resolverCalls = 0
            var openerCalls = 0
            assertNull(
                SafeHttpsGet.get(
                    url = url,
                    maxBodyBytes = 32,
                    connectTimeoutMillis = 1_000,
                    readTimeoutMillis = 1_000,
                    dependencies =
                        dependencies(
                            resolve = {
                                resolverCalls += 1
                                PUBLIC_ADDRESSES
                            },
                            open = {
                                openerCalls += 1
                                fakeConnection(it.parsed)
                            },
                        ),
                ),
            )
            assertEquals("resolver must not run for $url", 0, resolverCalls)
            assertEquals("transport must not open for $url", 0, openerCalls)
        }

        var resolved = false
        assertNull(
            SafeHttpsGet.get(
                url = "https://example.test/path",
                maxBodyBytes = 32,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                hostAllowed = { false },
                dependencies =
                    dependencies(
                        resolve = {
                            resolved = true
                            PUBLIC_ADDRESSES
                        },
                    ),
            ),
        )
        assertFalse(resolved)
    }

    @Test
    fun getRejectsMixedPublicAndPrivateDnsAnswersWithoutConnecting() {
        var opened = false

        val result =
            SafeHttpsGet.get(
                url = "https://example.test/path",
                maxBodyBytes = 32,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                dependencies =
                    dependencies(
                        resolve = {
                            arrayOf(
                                InetAddress.getByName("8.8.8.8"),
                                InetAddress.getByName("10.0.0.7"),
                            )
                        },
                        open = {
                            opened = true
                            fakeConnection(it.parsed)
                        },
                    ),
            )

        assertNull(result)
        assertFalse(opened)
    }

    @Test
    fun getExecutesSuccessAndRejectsNonSuccessResponses() {
        val success = fakeConnection(URL("https://example.test/path"), body = "safe".toByteArray())
        assertEquals(
            "safe",
            SafeHttpsGet
                .get(
                    url = "https://example.test/path",
                    maxBodyBytes = 32,
                    connectTimeoutMillis = 1_000,
                    readTimeoutMillis = 1_000,
                    dependencies = dependencies(open = { success }),
                )?.toString(Charsets.UTF_8),
        )
        assertTrue(success.disconnected)

        val failure = fakeConnection(URL("https://example.test/path"), responseCode = 503)
        assertNull(
            SafeHttpsGet.get(
                url = "https://example.test/path",
                maxBodyBytes = 32,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                dependencies = dependencies(open = { failure }),
            ),
        )
        assertTrue(failure.disconnected)
    }

    @Test
    fun registeredCancellationDisconnectsTheActiveBlockingRequest() {
        val enteredResponseRead = CountDownLatch(1)
        val response = BlockingHttpConnection(URL("https://example.test/path"), enteredResponseRead)
        var cancelRequest: (() -> Unit)? = null
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result =
                executor.submit<ByteArray?> {
                    SafeHttpsGet.get(
                        url = "https://example.test/path",
                        maxBodyBytes = 32,
                        connectTimeoutMillis = 1_000,
                        readTimeoutMillis = 1_000,
                        registerCancellation = { cancelRequest = it },
                        dependencies = dependencies(open = { response }),
                    )
                }

            assertTrue(enteredResponseRead.await(1, TimeUnit.SECONDS))
            requireNotNull(cancelRequest).invoke()

            assertNull(result.get(1, TimeUnit.SECONDS))
            assertTrue(response.disconnected)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun getRejectsDisallowedContentTypeBeforeReadingBody() {
        val response =
            fakeConnection(
                URL("https://example.test/image"),
                body = "not an image".toByteArray(),
                contentType = "text/html; charset=utf-8",
            )

        assertNull(
            SafeHttpsGet.get(
                url = "https://example.test/image",
                maxBodyBytes = 32,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                contentTypeAllowed = { it == "image/gif" },
                dependencies = dependencies(open = { response }),
            ),
        )
        assertEquals(0, response.inputStreamReads)
    }

    @Test
    fun getRejectsDeclaredAndActualBodiesOverTheCap() {
        val overDeclared =
            fakeConnection(
                URL("https://example.test/declared"),
                body = "tiny".toByteArray(),
                declaredLength = 10_000,
            )
        assertNull(
            SafeHttpsGet.get(
                url = "https://example.test/declared",
                maxBodyBytes = 4,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                dependencies = dependencies(open = { overDeclared }),
            ),
        )
        assertEquals(0, overDeclared.inputStreamReads)

        val underDeclared =
            fakeConnection(
                URL("https://example.test/actual"),
                body = "larger-than-cap".toByteArray(),
                declaredLength = 1,
            )
        assertNull(
            SafeHttpsGet.get(
                url = "https://example.test/actual",
                maxBodyBytes = 4,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                dependencies = dependencies(open = { underDeclared }),
            ),
        )
        assertTrue(underDeclared.inputStreamReads > 0)
    }

    @Test
    fun getRevalidatesRedirectsAndStripsCrossOriginCredentials() {
        val opened = mutableListOf<SafeHttpsPinnedRequest>()
        val first =
            fakeConnection(
                URL("https://example.test/start"),
                responseCode = 302,
                location = "https://other.test/next",
            )
        val second = fakeConnection(URL("https://other.test/next"), body = "done".toByteArray())

        val result =
            SafeHttpsGet.get(
                url = "https://example.test/start",
                maxBodyBytes = 32,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                requestHeaders =
                    mapOf(
                        "Authorization" to "Bearer secret",
                        "Cookie" to "sid=secret",
                        "Accept" to "application/json",
                    ),
                dependencies =
                    dependencies(
                        open = { request ->
                            opened += request
                            if (opened.size == 1) first else second
                        },
                    ),
            )

        assertEquals("done", result?.toString(Charsets.UTF_8))
        assertEquals("Bearer secret", opened.first().requestHeaders["Authorization"])
        assertFalse(opened.last().requestHeaders.containsKey("Authorization"))
        assertFalse(opened.last().requestHeaders.containsKey("Cookie"))
        assertEquals("application/json", opened.last().requestHeaders["Accept"])
        assertTrue(first.disconnected)
        assertTrue(second.disconnected)
    }

    @Test
    fun getRejectsRedirectDowngradePrivateDestinationAndHopOverflow() {
        listOf(
            "http://example.test/insecure",
            "https://127.0.0.1/private",
        ).forEach { location ->
            var opens = 0
            assertNull(
                SafeHttpsGet.get(
                    url = "https://example.test/start",
                    maxBodyBytes = 32,
                    connectTimeoutMillis = 1_000,
                    readTimeoutMillis = 1_000,
                    dependencies =
                        dependencies(
                            open = {
                                opens += 1
                                fakeConnection(it.parsed, responseCode = 302, location = location)
                            },
                        ),
                ),
            )
            assertEquals(1, opens)
        }

        var hopOpens = 0
        assertNull(
            SafeHttpsGet.get(
                url = "https://example.test/start",
                maxBodyBytes = 32,
                connectTimeoutMillis = 1_000,
                readTimeoutMillis = 1_000,
                maxRedirectHops = 2,
                dependencies =
                    dependencies(
                        open = {
                            hopOpens += 1
                            fakeConnection(it.parsed, responseCode = 302, location = "/again")
                        },
                    ),
            ),
        )
        assertEquals(3, hopOpens)
    }

    // ---- DNS-rebinding pin (#982): the connection dials the vetted IP while
    // ---- SNI / Host / certificate verification keep the original hostname.

    /** Verifies pinned connections default to the generic User-Agent and always restore the pinned Host header. */
    @Test
    fun pinnedConnectionSetsGenericDefaultUserAgentAndRestoresHost() {
        val address = InetAddress.getByName("203.0.113.7")
        val connection =
            requireNotNull(
                SafeHttpsGet.pinnedConnection(
                    parsed = URL("https://example.com/.well-known/nostr.json?name=alice"),
                    address = address,
                    connectTimeoutMillis = 1_000,
                    readTimeoutMillis = 1_000,
                    requestHeaders = mapOf("Accept" to "application/json"),
                ),
            )

        assertEquals(DEFAULT_SAFE_HTTPS_USER_AGENT, connection.getRequestProperty("User-Agent"))
        assertEquals("Mozilla/5.0", connection.getRequestProperty("User-Agent"))
        assertFalse(connection.getRequestProperty("User-Agent").orEmpty().contains("Dalvik", ignoreCase = true))
        assertFalse(connection.getRequestProperty("User-Agent").orEmpty().contains("WhiteNoise", ignoreCase = true))
        assertEquals("application/json", connection.getRequestProperty("Accept"))

        // OpenJDK drops restricted Host headers on real HttpURLConnection instances; verify header ordering directly.
        val recorded = fakeConnection(URL("https://203.0.113.7/.well-known/nostr.json"))
        recorded.applyPinnedRequestHeaders(
            host = "example.com",
            requestHeaders = mapOf("Accept" to "application/json", "Host" to "attacker.invalid", "host" to "evil"),
        )
        assertEquals(DEFAULT_SAFE_HTTPS_USER_AGENT, recorded.recordedHeaders["User-Agent"])
        assertEquals("application/json", recorded.recordedHeaders["Accept"])
        assertEquals("example.com", recorded.recordedHeaders["Host"])
        assertFalse("host" in recorded.recordedHeaders)
    }

    /** Verifies blank User-Agent overrides fall back to the generic default while non-blank headers pass through. */
    @Test
    fun pinnedConnectionReplacesBlankUserAgentAndPreservesExplicitHeader() {
        val address = InetAddress.getByName("203.0.113.7")
        val blankOverride =
            requireNotNull(
                SafeHttpsGet.pinnedConnection(
                    parsed = URL("https://example.com/path"),
                    address = address,
                    connectTimeoutMillis = 1_000,
                    readTimeoutMillis = 1_000,
                    requestHeaders = mapOf("user-agent" to "   "),
                ),
            )
        assertEquals(DEFAULT_SAFE_HTTPS_USER_AGENT, blankOverride.getRequestProperty("User-Agent"))

        val explicitOverride =
            requireNotNull(
                SafeHttpsGet.pinnedConnection(
                    parsed = URL("https://example.com/path"),
                    address = address,
                    connectTimeoutMillis = 1_000,
                    readTimeoutMillis = 1_000,
                    requestHeaders = mapOf("user-agent" to "CustomAgent/1.0"),
                ),
            )
        assertEquals("CustomAgent/1.0", explicitOverride.getRequestProperty("User-Agent"))
    }

    @Test
    fun pinnedUrlSwapsAuthorityForTheIpLiteralKeepingPathAndQuery() {
        // getByName on a literal is a parse, never a DNS query.
        val address = InetAddress.getByName("203.0.113.7")

        assertEquals(
            "https://203.0.113.7/media/avatar.png?size=64",
            SafeHttpsGet.pinnedUrl(URL("https://cdn.example.com/media/avatar.png?size=64"), address).toString(),
        )
    }

    @Test
    fun pinnedUrlBracketsIpv6Literals() {
        val address = InetAddress.getByName("2001:4860:4860::8888")

        assertEquals(
            "https://[2001:4860:4860:0:0:0:0:8888]/img",
            SafeHttpsGet.pinnedUrl(URL("https://cdn.example.com/img"), address).toString(),
        )
    }

    @Test
    fun pinnedVerifierChecksTheCertificateAgainstTheHostnameNotTheIp() {
        // The stack passes the connection URL's host — the pinned IP literal —
        // to the verifier. The pinned verifier must ignore it and run the
        // platform's default verifier against the ORIGINAL hostname, so the
        // certificate identity requirement is exactly what a non-pinned
        // request would enforce.
        val session =
            Proxy.newProxyInstance(
                SSLSession::class.java.classLoader,
                arrayOf(SSLSession::class.java),
            ) { proxy, method, args ->
                // Identity-only Object protocol; the verifier must never
                // inspect the session itself.
                when (method.name) {
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "fake-ssl-session"
                    else -> throw UnsupportedOperationException(method.name)
                }
            } as SSLSession
        val previous = HttpsURLConnection.getDefaultHostnameVerifier()
        val seen = mutableListOf<Pair<String, SSLSession>>()
        HttpsURLConnection.setDefaultHostnameVerifier { hostname, verifiedSession ->
            seen += hostname to verifiedSession
            true
        }
        try {
            assertTrue(SafeHttpsGet.pinnedHostnameVerifier("cdn.example.com").verify("203.0.113.7", session))
        } finally {
            HttpsURLConnection.setDefaultHostnameVerifier(previous)
        }

        assertEquals(listOf("cdn.example.com" to session), seen)
    }

    @Test
    fun sniFactoryLayersTlsWithTheOriginalHostname() {
        val layeredHosts = mutableListOf<String?>()
        val fake = FakeSslSocket()
        val delegate =
            object : SSLSocketFactory() {
                override fun getDefaultCipherSuites(): Array<String> = emptyArray()

                override fun getSupportedCipherSuites(): Array<String> = emptyArray()

                override fun createSocket(
                    socket: Socket?,
                    host: String?,
                    port: Int,
                    autoClose: Boolean,
                ): Socket {
                    layeredHosts += host
                    return fake
                }

                override fun createSocket(
                    host: String?,
                    port: Int,
                ): Socket = throw UnsupportedOperationException()

                override fun createSocket(
                    host: String?,
                    port: Int,
                    localHost: InetAddress?,
                    localPort: Int,
                ): Socket = throw UnsupportedOperationException()

                override fun createSocket(
                    host: InetAddress?,
                    port: Int,
                ): Socket = throw UnsupportedOperationException()

                override fun createSocket(
                    address: InetAddress?,
                    port: Int,
                    localAddress: InetAddress?,
                    localPort: Int,
                ): Socket = throw UnsupportedOperationException()
            }

        val socket =
            SniPinningSslSocketFactory(delegate, "cdn.example.com")
                .createSocket(Socket(), "203.0.113.7", 443, true)

        // TLS is layered under the real hostname (SNI + JSSE peer identity),
        // not the pinned IP literal the stack passed in…
        assertEquals(listOf<String?>("cdn.example.com"), layeredHosts)
        // …and wrapped so later stack-applied parameters can't re-label it.
        assertTrue(socket is SniPinnedSslSocket)
    }

    @Test
    fun pinnedSocketDelegatesEveryTlsAndConnectedSocketOperation() {
        val session = fakeSslSession()
        val delegate = RecordingSslSocket(session)
        val wrapper = SniPinnedSslSocket(delegate, "cdn.example.com")
        val endpoint = java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 443)
        val listener = HandshakeCompletedListener { }
        val cases = tlsDelegationCases(wrapper, session, listener) + socketDelegationCases(wrapper, endpoint)

        assertEquals(63, cases.size)
        cases.forEach { (expectedCall, invoke) ->
            delegate.calls.clear()
            invoke()
            assertEquals("$expectedCall must reach the connected TLS delegate", listOf(expectedCall), delegate.calls)
        }
    }

    private fun tlsDelegationCases(
        wrapper: SniPinnedSslSocket,
        session: SSLSession,
        listener: HandshakeCompletedListener,
    ): List<Pair<String, () -> Any?>> =
        listOf(
            "getSSLParameters" to { wrapper.sslParameters },
            "getSupportedCipherSuites" to { wrapper.supportedCipherSuites },
            "getEnabledCipherSuites" to { wrapper.enabledCipherSuites },
            "setEnabledCipherSuites" to { wrapper.enabledCipherSuites = arrayOf("TLS_TEST_CIPHER") },
            "getSupportedProtocols" to { wrapper.supportedProtocols },
            "getEnabledProtocols" to { wrapper.enabledProtocols },
            "setEnabledProtocols" to { wrapper.enabledProtocols = arrayOf("TLSv1.3") },
            "getSession" to { assertSame(session, wrapper.session) },
            "getHandshakeSession" to { wrapper.handshakeSession },
            "addHandshakeCompletedListener" to { wrapper.addHandshakeCompletedListener(listener) },
            "removeHandshakeCompletedListener" to { wrapper.removeHandshakeCompletedListener(listener) },
            "startHandshake" to { wrapper.startHandshake() },
            "setUseClientMode" to { wrapper.useClientMode = false },
            "getUseClientMode" to { wrapper.useClientMode },
            "setNeedClientAuth" to { wrapper.needClientAuth = true },
            "getNeedClientAuth" to { wrapper.needClientAuth },
            "setWantClientAuth" to { wrapper.wantClientAuth = true },
            "getWantClientAuth" to { wrapper.wantClientAuth },
            "setEnableSessionCreation" to { wrapper.enableSessionCreation = false },
            "getEnableSessionCreation" to { wrapper.enableSessionCreation },
            "getApplicationProtocol" to { wrapper.applicationProtocol },
            "getHandshakeApplicationProtocol" to { wrapper.handshakeApplicationProtocol },
        )

    private fun socketDelegationCases(
        wrapper: SniPinnedSslSocket,
        endpoint: SocketAddress,
    ): List<Pair<String, () -> Any?>> =
        listOf(
            "connect" to { wrapper.connect(endpoint) },
            "connectWithTimeout" to { wrapper.connect(endpoint, 250) },
            "bind" to { wrapper.bind(endpoint) },
            "getInetAddress" to { wrapper.inetAddress },
            "getLocalAddress" to { wrapper.localAddress },
            "getPort" to { wrapper.port },
            "getLocalPort" to { wrapper.localPort },
            "getRemoteSocketAddress" to { wrapper.remoteSocketAddress },
            "getLocalSocketAddress" to { wrapper.localSocketAddress },
            "getChannel" to { wrapper.channel },
            "getInputStream" to { wrapper.inputStream },
            "getOutputStream" to { wrapper.outputStream },
            "setTcpNoDelay" to { wrapper.tcpNoDelay = true },
            "getTcpNoDelay" to { wrapper.tcpNoDelay },
            "setSoLinger" to { wrapper.setSoLinger(true, 1) },
            "getSoLinger" to { wrapper.soLinger },
            "sendUrgentData" to { wrapper.sendUrgentData(1) },
            "setOOBInline" to { wrapper.oobInline = true },
            "getOOBInline" to { wrapper.oobInline },
            "setSoTimeout" to { wrapper.soTimeout = 250 },
            "getSoTimeout" to { wrapper.soTimeout },
            "setSendBufferSize" to { wrapper.sendBufferSize = 1_024 },
            "getSendBufferSize" to { wrapper.sendBufferSize },
            "setReceiveBufferSize" to { wrapper.receiveBufferSize = 2_048 },
            "getReceiveBufferSize" to { wrapper.receiveBufferSize },
            "setKeepAlive" to { wrapper.keepAlive = true },
            "getKeepAlive" to { wrapper.keepAlive },
            "setTrafficClass" to { wrapper.trafficClass = 4 },
            "getTrafficClass" to { wrapper.trafficClass },
            "setReuseAddress" to { wrapper.reuseAddress = true },
            "getReuseAddress" to { wrapper.reuseAddress },
            "close" to { wrapper.close() },
            "shutdownInput" to { wrapper.shutdownInput() },
            "shutdownOutput" to { wrapper.shutdownOutput() },
            "isConnected" to { wrapper.isConnected },
            "isBound" to { wrapper.isBound },
            "isClosed" to { wrapper.isClosed },
            "isInputShutdown" to { wrapper.isInputShutdown },
            "isOutputShutdown" to { wrapper.isOutputShutdown },
            "setPerformancePreferences" to { wrapper.setPerformancePreferences(1, 2, 3) },
            "toString" to { wrapper.toString() },
        )

    private fun dependencies(
        resolve: (String) -> Array<InetAddress>? = { PUBLIC_ADDRESSES },
        open: (SafeHttpsPinnedRequest) -> HttpURLConnection? = { fakeConnection(it.parsed) },
    ): SafeHttpsGetDependencies = SafeHttpsGetDependencies(resolve, open)

    private fun fakeConnection(
        url: URL,
        responseCode: Int = 200,
        location: String? = null,
        body: ByteArray = byteArrayOf(),
        declaredLength: Long? = null,
        contentType: String? = null,
    ): FakeHttpConnection =
        FakeHttpConnection(
            url = url,
            responseCodeValue = responseCode,
            location = location,
            body = body,
            declaredLength = declaredLength ?: body.size.toLong(),
            contentTypeValue = contentType,
        )

    private fun fakeSslSession(): SSLSession =
        Proxy.newProxyInstance(
            SSLSession::class.java.classLoader,
            arrayOf(SSLSession::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "fake-ssl-session"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SSLSession

    @Test
    fun pinnedSocketRepinsSniWhenTheStackReappliesParameters() {
        // Android's HttpsURLConnection re-applies SSLParameters carrying the
        // URL host (the IP literal) as the SNI server name after the socket
        // factory runs. The wrapper must restore the hostname while keeping
        // the rest of the parameters object intact.
        val fake = FakeSslSocket()
        val wrapper = SniPinnedSslSocket(fake, "cdn.example.com")
        val reapplied = SSLParameters()
        reapplied.serverNames = listOf(SNIHostName("203.0.113.7"))

        wrapper.sslParameters = reapplied

        assertEquals(
            listOf(SNIHostName("cdn.example.com")),
            fake.appliedParameters?.serverNames,
        )
    }

    private class FakeHttpConnection(
        url: URL,
        private val responseCodeValue: Int,
        private val location: String?,
        private val body: ByteArray,
        private val declaredLength: Long,
        private val contentTypeValue: String?,
    ) : HttpURLConnection(url) {
        var disconnected = false
        var inputStreamReads = 0
        val recordedHeaders = linkedMapOf<String, String>()

        override fun setRequestProperty(
            key: String?,
            value: String?,
        ) {
            if (key != null && value != null) recordedHeaders[key] = value
        }

        override fun connect() = Unit

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun getResponseCode(): Int = responseCodeValue

        override fun getHeaderField(name: String?): String? = location.takeIf { name.equals("Location", true) }

        override fun getContentLengthLong(): Long = declaredLength

        override fun getContentType(): String? = contentTypeValue

        override fun getInputStream(): InputStream =
            object : ByteArrayInputStream(body) {
                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    inputStreamReads += 1
                    return super.read(buffer, offset, length)
                }
            }
    }

    private class BlockingHttpConnection(
        url: URL,
        private val enteredResponseRead: CountDownLatch,
    ) : HttpURLConnection(url) {
        private val disconnectedSignal = CountDownLatch(1)

        @Volatile var disconnected = false

        override fun connect() = Unit

        override fun disconnect() {
            disconnected = true
            disconnectedSignal.countDown()
        }

        override fun usingProxy(): Boolean = false

        override fun getResponseCode(): Int {
            enteredResponseRead.countDown()
            disconnectedSignal.await(5, TimeUnit.SECONDS)
            throw IOException("request cancelled")
        }
    }

    private class FakeSslSocket(
        private val sessionValue: SSLSession? = null,
    ) : SSLSocket() {
        var appliedParameters: SSLParameters? = null
        private var cipherSuites = emptyArray<String>()
        private var protocols = emptyArray<String>()
        private var clientMode = true
        private var clientAuthNeeded = false
        private var sessionCreation = true

        override fun setSSLParameters(params: SSLParameters) {
            appliedParameters = params
        }

        override fun getSSLParameters(): SSLParameters = appliedParameters ?: SSLParameters()

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun getEnabledCipherSuites(): Array<String> = cipherSuites

        override fun setEnabledCipherSuites(suites: Array<String>?) {
            cipherSuites = suites?.map(String::toString)?.toTypedArray() ?: emptyArray()
        }

        override fun getSupportedProtocols(): Array<String> = emptyArray()

        override fun getEnabledProtocols(): Array<String> = protocols

        override fun setEnabledProtocols(protocols: Array<String>?) {
            this.protocols = protocols?.map(String::toString)?.toTypedArray() ?: emptyArray()
        }

        override fun getSession(): SSLSession = sessionValue ?: throw UnsupportedOperationException()

        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit

        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = Unit

        override fun startHandshake() = Unit

        override fun setUseClientMode(mode: Boolean) {
            clientMode = mode
        }

        override fun getUseClientMode(): Boolean = clientMode

        override fun setNeedClientAuth(need: Boolean) {
            clientAuthNeeded = need
        }

        override fun getNeedClientAuth(): Boolean = clientAuthNeeded

        override fun setWantClientAuth(want: Boolean) = Unit

        override fun getWantClientAuth(): Boolean = false

        override fun setEnableSessionCreation(flag: Boolean) {
            sessionCreation = flag
        }

        override fun getEnableSessionCreation(): Boolean = sessionCreation
    }

    private class RecordingSslSocket(
        private val sessionValue: SSLSession,
    ) : SSLSocket() {
        val calls = mutableListOf<String>()

        private fun record(name: String) {
            calls += name
        }

        override fun getSSLParameters(): SSLParameters = SSLParameters().also { record("getSSLParameters") }

        override fun getSupportedCipherSuites(): Array<String> {
            record("getSupportedCipherSuites")
            return emptyArray()
        }

        override fun getEnabledCipherSuites(): Array<String> {
            record("getEnabledCipherSuites")
            return emptyArray()
        }

        override fun setEnabledCipherSuites(suites: Array<String>?) = record("setEnabledCipherSuites")

        override fun getSupportedProtocols(): Array<String> {
            record("getSupportedProtocols")
            return emptyArray()
        }

        override fun getEnabledProtocols(): Array<String> = emptyArray<String>().also { record("getEnabledProtocols") }

        override fun setEnabledProtocols(protocols: Array<String>?) = record("setEnabledProtocols")

        override fun getSession(): SSLSession = sessionValue.also { record("getSession") }

        override fun getHandshakeSession(): SSLSession? = sessionValue.also { record("getHandshakeSession") }

        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) {
            record("addHandshakeCompletedListener")
        }

        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) {
            record("removeHandshakeCompletedListener")
        }

        override fun startHandshake() = record("startHandshake")

        override fun setUseClientMode(mode: Boolean) = record("setUseClientMode")

        override fun getUseClientMode(): Boolean = false.also { record("getUseClientMode") }

        override fun setNeedClientAuth(need: Boolean) = record("setNeedClientAuth")

        override fun getNeedClientAuth(): Boolean = false.also { record("getNeedClientAuth") }

        override fun setWantClientAuth(want: Boolean) = record("setWantClientAuth")

        override fun getWantClientAuth(): Boolean = false.also { record("getWantClientAuth") }

        override fun setEnableSessionCreation(flag: Boolean) = record("setEnableSessionCreation")

        override fun getEnableSessionCreation(): Boolean = false.also { record("getEnableSessionCreation") }

        override fun getApplicationProtocol(): String? = "h2".also { record("getApplicationProtocol") }

        override fun getHandshakeApplicationProtocol(): String? {
            record("getHandshakeApplicationProtocol")
            return "h2"
        }

        override fun connect(endpoint: SocketAddress?) = record("connect")

        override fun connect(
            endpoint: SocketAddress?,
            timeout: Int,
        ) = record("connectWithTimeout")

        override fun bind(bindpoint: SocketAddress?) = record("bind")

        override fun getInetAddress(): InetAddress? = InetAddress.getLoopbackAddress().also { record("getInetAddress") }

        override fun getLocalAddress(): InetAddress {
            record("getLocalAddress")
            return InetAddress.getLoopbackAddress()
        }

        override fun getPort(): Int = 443.also { record("getPort") }

        override fun getLocalPort(): Int = 12_345.also { record("getLocalPort") }

        override fun getRemoteSocketAddress(): SocketAddress? = null.also { record("getRemoteSocketAddress") }

        override fun getLocalSocketAddress(): SocketAddress? = null.also { record("getLocalSocketAddress") }

        override fun getChannel(): SocketChannel? = null.also { record("getChannel") }

        override fun getInputStream(): InputStream {
            record("getInputStream")
            return ByteArrayInputStream(byteArrayOf())
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream().also { record("getOutputStream") }

        override fun setTcpNoDelay(on: Boolean) = record("setTcpNoDelay")

        override fun getTcpNoDelay(): Boolean = false.also { record("getTcpNoDelay") }

        override fun setSoLinger(
            on: Boolean,
            linger: Int,
        ) = record("setSoLinger")

        override fun getSoLinger(): Int = 0.also { record("getSoLinger") }

        override fun sendUrgentData(data: Int) = record("sendUrgentData")

        override fun setOOBInline(on: Boolean) = record("setOOBInline")

        override fun getOOBInline(): Boolean = false.also { record("getOOBInline") }

        override fun setSoTimeout(timeout: Int) = record("setSoTimeout")

        override fun getSoTimeout(): Int = 0.also { record("getSoTimeout") }

        override fun setSendBufferSize(size: Int) = record("setSendBufferSize")

        override fun getSendBufferSize(): Int = 1_024.also { record("getSendBufferSize") }

        override fun setReceiveBufferSize(size: Int) = record("setReceiveBufferSize")

        override fun getReceiveBufferSize(): Int = 2_048.also { record("getReceiveBufferSize") }

        override fun setKeepAlive(on: Boolean) = record("setKeepAlive")

        override fun getKeepAlive(): Boolean = false.also { record("getKeepAlive") }

        override fun setTrafficClass(tc: Int) = record("setTrafficClass")

        override fun getTrafficClass(): Int = 0.also { record("getTrafficClass") }

        override fun setReuseAddress(on: Boolean) = record("setReuseAddress")

        override fun getReuseAddress(): Boolean = false.also { record("getReuseAddress") }

        override fun close() = record("close")

        override fun shutdownInput() = record("shutdownInput")

        override fun shutdownOutput() = record("shutdownOutput")

        override fun isConnected(): Boolean = true.also { record("isConnected") }

        override fun isBound(): Boolean = true.also { record("isBound") }

        override fun isClosed(): Boolean = false.also { record("isClosed") }

        override fun isInputShutdown(): Boolean = false.also { record("isInputShutdown") }

        override fun isOutputShutdown(): Boolean = false.also { record("isOutputShutdown") }

        override fun setPerformancePreferences(
            connectionTime: Int,
            latency: Int,
            bandwidth: Int,
        ) = record("setPerformancePreferences")

        override fun toString(): String = "recording-ssl-socket".also { record("toString") }
    }

    private companion object {
        val PUBLIC_ADDRESSES = arrayOf(InetAddress.getByName("8.8.8.8"))
    }
}
