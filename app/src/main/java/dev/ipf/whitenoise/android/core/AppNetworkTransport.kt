package dev.ipf.whitenoise.android.core

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.UnknownHostException
import javax.net.SocketFactory
import javax.net.ssl.HttpsURLConnection

/**
 * Shared proxy- and Tor-aware transport chokepoint for every Android-owned HTTP, WebSocket, and DNS caller.
 *
 * All non-MDK clients (`SafeHttpsGet`, Zapstore update discovery/downloads, public Nostr media, and
 * MapLibre tiles) route through here so they honor MDK's installation-wide network policy without
 * leaking local DNS in Tor mode or falling back to direct clearnet connections.
 */
internal object AppNetworkTransport {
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
            Socks5Client.resolveTorHost(route.toSocketAddress(), host).toTypedArray()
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

    /** Opens an [HttpsURLConnection] for an IP-pinned [url] using [AppNetworkPolicy.currentRoute]. */
    fun openHttpsConnection(url: URL): HttpsURLConnection? {
        val proxy =
            when (val route = AppNetworkPolicy.currentRoute()) {
                AppNetworkRoute.Direct -> Proxy.NO_PROXY
                is AppNetworkRoute.Socks5 -> Proxy(Proxy.Type.SOCKS, route.toSocketAddress())
                is AppNetworkRoute.FailClosed ->
                    throw ProxyRouteBlockedException("HTTPS connection blocked by policy: ${route.reason}")
            }
        return url.openConnection(proxy) as? HttpsURLConnection
    }
}

/** OkHttp [Dns] adapter that enforces [AppNetworkPolicy] and [HostSafety] on every lookup. */
internal class AppProxyDns(
    private val localDns: Dns = Dns.SYSTEM,
) : Dns {
    /** Resolves [hostname] under [AppNetworkPolicy], wrapping blocked-route errors as [UnknownHostException]. */
    override fun lookup(hostname: String): List<InetAddress> =
        try {
            AppNetworkTransport
                .resolveHost(hostname) { host -> localDns.lookup(host).toTypedArray() }
                .toList()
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

/** Applies MDK's installation-wide network policy and host-safe DNS vetting to an OkHttp builder. */
internal fun OkHttpClient.Builder.applyAppNetworkPolicy(localDns: Dns = Dns.SYSTEM): OkHttpClient.Builder =
    proxy(Proxy.NO_PROXY)
        .dns(AppProxyDns(localDns))
        .socketFactory(AppProxySocketFactory())
