package dev.ipf.whitenoise.android.core

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HttpsURLConnection

/** Per-thread request deadline and abort hook propagated into proxy DNS lookups. */
internal class ResolveRequestContext(
    val deadlineNanos: Long,
    val nanoTime: () -> Long = System::nanoTime,
    val registerAbort: (((() -> Unit)?) -> Unit)? = null,
)

/**
 * Shared proxy- and Tor-aware transport chokepoint for every Android-owned HTTP, WebSocket, and DNS caller.
 *
 * All non-MDK clients (`SafeHttpsGet`, Zapstore update discovery/downloads, public Nostr media, and
 * MapLibre tiles) route through here so they honor MDK's installation-wide network policy without
 * leaking local DNS in Tor mode or falling back to direct clearnet connections.
 */
internal object AppNetworkTransport {
    private val activeResolveContext = ThreadLocal<ResolveRequestContext?>()

    /** Runs [block] with an explicit deadline and socket-abort hook for proxy DNS lookups. */
    fun <T> withResolveContext(
        deadlineNanos: Long,
        nanoTime: () -> Long = System::nanoTime,
        registerAbort: (((() -> Unit)?) -> Unit)? = null,
        block: () -> T,
    ): T {
        val previous = activeResolveContext.get()
        activeResolveContext.set(ResolveRequestContext(deadlineNanos, nanoTime, registerAbort))
        return try {
            block()
        } finally {
            if (previous == null) activeResolveContext.remove() else activeResolveContext.set(previous)
        }
    }

    /** Returns the remaining pre-client lease budget under any active resolve context, capped at [maxMillis]. */
    fun remainingLeaseTimeoutMillis(maxMillis: Long): Long {
        val ctx = activeResolveContext.get() ?: return maxMillis
        val remainingNanos = ctx.deadlineNanos - ctx.nanoTime()
        if (remainingNanos <= 0L) return 0L
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos - 1L) + 1L
        return minOf(maxMillis, remainingMillis)
    }

    /** Returns the abort callback registrar from any active resolve context on this thread. */
    fun activeResolveAbortRegistrar(): (((() -> Unit)?) -> Unit)? = activeResolveContext.get()?.registerAbort

    /** Resolves [host] under [AppNetworkPolicy.currentRoute], vetting every returned address against [HostSafety]. */
    fun resolveHost(
        host: String,
        localResolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Array<InetAddress> {
        requirePublicHost(host)
        val route = requireAllowedRoute()
        val literal = parseNumericIpLiteral(host)
        val addresses =
            if (literal != null) {
                arrayOf(literal)
            } else {
                resolveByRoute(route, host, localResolver)
            }
        return requirePublicAddresses(addresses)
    }

    /** Rejects private, loopback, or local-only hosts before performing any resolution. */
    private fun requirePublicHost(host: String) {
        if (HostSafety.isPrivateOrLoopbackHost(host)) {
            throw UnknownHostException("Refusing private or loopback host")
        }
    }

    /** Returns the active route or throws [ProxyRouteBlockedException] when policy fails closed. */
    private fun requireAllowedRoute(): AppNetworkRoute {
        val route = AppNetworkPolicy.currentRoute()
        if (route is AppNetworkRoute.FailClosed) {
            throw ProxyRouteBlockedException("Network request blocked by policy: ${route.reason}")
        }
        return route
    }

    /** Resolves [host] via Tor `RESOLVE` when Tor egress is active, otherwise via [localResolver]. */
    private fun resolveByRoute(
        route: AppNetworkRoute,
        host: String,
        localResolver: (String) -> Array<InetAddress>,
    ): Array<InetAddress> =
        if (route is AppNetworkRoute.Socks5 && route.torEgress) {
            val ctx = activeResolveContext.get()
            val timeoutMs =
                if (ctx != null) {
                    val remainingNanos = ctx.deadlineNanos - ctx.nanoTime()
                    if (remainingNanos <= 0L) throw SocketTimeoutException("Tor DNS lookup exceeded request deadline")
                    val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos - 1L) + 1L
                    minOf(Socks5Client.DEFAULT_TIMEOUT_MS.toLong(), remainingMillis).coerceAtLeast(1L).toInt()
                } else {
                    Socks5Client.DEFAULT_TIMEOUT_MS
                }
            Socks5Client
                .resolveTorHost(
                    proxyAddress = route.toSocketAddress(),
                    hostname = host,
                    timeoutMillis = timeoutMs,
                    registerAbort = ctx?.registerAbort,
                    nanoTime = ctx?.nanoTime ?: System::nanoTime,
                ).toTypedArray()
        } else {
            localResolver(host)
        }

    /** Rejects empty results or any resolved private, link-local, or loopback IP address. */
    private fun requirePublicAddresses(addresses: Array<InetAddress>): Array<InetAddress> {
        if (addresses.isEmpty() || addresses.any(HostSafety::isPrivateOrLoopbackAddress)) {
            throw UnknownHostException("Refusing non-public resolved address")
        }
        return addresses
    }

    /** Opens an [HttpsURLConnection] for an IP-pinned [url], preserving system proxies in Direct mode. */
    fun openHttpsConnection(url: URL): HttpsURLConnection? =
        when (val route = AppNetworkPolicy.currentRoute()) {
            AppNetworkRoute.Direct -> url.openConnection() as? HttpsURLConnection
            is AppNetworkRoute.Socks5 ->
                url.openConnection(Proxy(Proxy.Type.SOCKS, route.toSocketAddress())) as? HttpsURLConnection
            is AppNetworkRoute.FailClosed ->
                throw ProxyRouteBlockedException("HTTPS connection blocked by policy: ${route.reason}")
        }
}

/** OkHttp [ProxySelector] preserving Android system proxies in Direct mode and forcing NO_PROXY otherwise. */
internal class AppNetworkProxySelector(
    private val registerAbort: (((() -> Unit)?) -> Unit)? = null,
    private val systemProxySelector: () -> ProxySelector? = ProxySelector::getDefault,
) : ProxySelector() {
    /** Selects system proxies in Direct mode, or [Proxy.NO_PROXY] whenever a White Noise proxy policy applies. */
    override fun select(uri: URI?): List<Proxy> {
        val route =
            if (registerAbort != null) {
                val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(Socks5Client.DEFAULT_TIMEOUT_MS.toLong())
                val deadline = System.nanoTime() + timeoutNanos
                AppNetworkTransport.withResolveContext(deadline, System::nanoTime, registerAbort) {
                    AppNetworkPolicy.currentRoute()
                }
            } else {
                AppNetworkPolicy.currentRoute()
            }
        return when (route) {
            AppNetworkRoute.Direct ->
                uri?.let { systemProxySelector()?.select(it) }?.takeIf { it.isNotEmpty() }
                    ?: listOf(Proxy.NO_PROXY)
            is AppNetworkRoute.Socks5,
            is AppNetworkRoute.FailClosed,
            -> listOf(Proxy.NO_PROXY)
        }
    }

    /** Forwards proxy connection failures to the system selector only when running in Direct mode. */
    override fun connectFailed(
        uri: URI?,
        sa: SocketAddress?,
        ioe: IOException?,
    ) {
        if (AppNetworkPolicy.currentRoute() is AppNetworkRoute.Direct) {
            systemProxySelector()?.connectFailed(uri, sa, ioe)
        }
    }
}

/** OkHttp [Dns] adapter that enforces [AppNetworkPolicy] and preserves [localDns] in Direct mode. */
internal class AppProxyDns(
    private val localDns: Dns = Dns.SYSTEM,
    private val registerAbort: (((() -> Unit)?) -> Unit)? = null,
) : Dns {
    /** Resolves [hostname] under [AppNetworkPolicy], wrapping blocked-route errors as [UnknownHostException]. */
    override fun lookup(hostname: String): List<InetAddress> =
        try {
            val runLookup = {
                when (AppNetworkPolicy.currentRoute()) {
                    AppNetworkRoute.Direct -> localDns.lookup(hostname)
                    is AppNetworkRoute.Socks5,
                    is AppNetworkRoute.FailClosed,
                    ->
                        AppNetworkTransport
                            .resolveHost(hostname) { host -> localDns.lookup(host).toTypedArray() }
                            .toList()
                }
            }
            if (registerAbort != null) {
                val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(Socks5Client.DEFAULT_TIMEOUT_MS.toLong())
                val deadline = System.nanoTime() + timeoutNanos
                AppNetworkTransport.withResolveContext(deadline, System::nanoTime, registerAbort, runLookup)
            } else {
                runLookup()
            }
        } catch (error: UnknownHostException) {
            throw error
        } catch (error: IOException) {
            throw UnknownHostException(error.message ?: "Network policy blocked DNS lookup").apply {
                initCause(error)
            }
        }
}

/** OkHttp [SocketFactory] that dials direct, tunnels through SOCKS5, or fails closed per [AppNetworkPolicy]. */
internal class AppProxySocketFactory(
    private val directFactory: SocketFactory = getDefault(),
) : SocketFactory() {
    /** Creates an unconnected socket configured for the active network route. */
    override fun createSocket(): Socket =
        when (val route = AppNetworkPolicy.currentRoute()) {
            AppNetworkRoute.Direct -> directFactory.createSocket()
            is AppNetworkRoute.Socks5 -> Socks5TunnelSocket(route.toSocketAddress())
            is AppNetworkRoute.FailClosed ->
                throw ProxyRouteBlockedException("Socket creation blocked by policy: ${route.reason}")
        }

    /** Resolves [host] under [AppNetworkPolicy] and connects a policy-enforced socket to [port]. */
    override fun createSocket(
        host: String,
        port: Int,
    ): Socket = connectThroughPolicy(InetSocketAddress(AppNetworkTransport.resolveHost(host).first(), port))

    /** Resolves [host] under [AppNetworkPolicy] and connects a policy-enforced socket to [port]. */
    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = connectThroughPolicy(InetSocketAddress(AppNetworkTransport.resolveHost(host).first(), port))

    /** Connects a policy-enforced socket directly to the resolved [host] and [port]. */
    override fun createSocket(
        host: InetAddress,
        port: Int,
    ): Socket = connectThroughPolicy(InetSocketAddress(host, port))

    /** Connects a policy-enforced socket directly to the resolved [address] and [port]. */
    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = connectThroughPolicy(InetSocketAddress(address, port))

    /** Connects a freshly created policy socket to [target], closing it cleanly on any I/O failure. */
    private fun connectThroughPolicy(target: InetSocketAddress): Socket {
        val socket = createSocket()
        return try {
            socket.connect(target, Socks5Client.DEFAULT_TIMEOUT_MS)
            socket
        } catch (error: IOException) {
            runCatching { socket.close() }
            throw error
        }
    }
}

/** Resolves [host] within [deadlineNanos] while binding any proxy DNS socket to this cancellation token. */
internal fun ActiveConnectionCancellation.resolve(
    host: String,
    deadlineNanos: Long,
    nanoTime: () -> Long,
    lookup: (String) -> Array<InetAddress>?,
): Array<InetAddress>? =
    AppNetworkTransport.withResolveContext(deadlineNanos, nanoTime, ::setAbort) {
        runCatching { lookup(host) }.getOrNull()
    }

/** Applies MDK's installation-wide network policy, optionally preserving system proxies in Direct mode. */
internal fun OkHttpClient.Builder.applyAppNetworkPolicy(
    localDns: Dns = Dns.SYSTEM,
    allowSystemProxy: Boolean = true,
    systemProxySelector: () -> ProxySelector? = ProxySelector::getDefault,
): OkHttpClient.Builder {
    val tracker = OkHttpTorDnsCancelTracker()
    val configured =
        if (allowSystemProxy) {
            proxySelector(AppNetworkProxySelector(tracker::registerForCurrentThread, systemProxySelector))
        } else {
            proxy(Proxy.NO_PROXY)
        }
    return configured
        .eventListenerFactory(tracker)
        .dns(AppProxyDns(localDns, tracker::registerForCurrentThread))
        .socketFactory(AppProxySocketFactory())
}
