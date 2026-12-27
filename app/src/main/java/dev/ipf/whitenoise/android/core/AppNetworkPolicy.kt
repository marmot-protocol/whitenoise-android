package dev.ipf.whitenoise.android.core

import android.content.Context
import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.NetworkModeFfi
import dev.ipf.marmotkit.NetworkStatusFfi
import dev.ipf.marmotkit.loadNetworkPolicy
import dev.ipf.marmotkit.networkStatus
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/** Effective outbound network route for Android-owned HTTP and DNS callers outside MDK. */
internal sealed interface AppNetworkRoute {
    /** Direct clearnet routing with standard host-safety DNS pinning. */
    data object Direct : AppNetworkRoute

    /** Required unauthenticated SOCKS5 proxy at a validated numeric IP and port. */
    data class Socks5(
        val host: String,
        val port: Int,
        val torEgress: Boolean,
    ) : AppNetworkRoute {
        /** Builds the proxy socket address from a numeric IP literal without invoking local DNS. */
        fun toSocketAddress(): InetSocketAddress = InetSocketAddress(InetAddress.getByName(host), port)
    }

    /** Fail-closed state refusing all Android-owned network and DNS calls without direct fallback. */
    data class FailClosed(
        val reason: String,
        val allowsMdkRelayTraffic: Boolean = false,
    ) : AppNetworkRoute

    /** True when Android must skip local relay DNS resolution so hostnames never leak outside the proxy. */
    val skipsLocalRelayDns: Boolean
        get() = this !is Direct
}

/** Raised when Android-owned networking is blocked by an active or unavailable installation network policy. */
internal class ProxyRouteBlockedException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Parses a numeric IPv4 or bracketed IPv6 `host:port` endpoint with port in `1..65535`, performing no DNS. */
internal fun parseNumericProxyEndpoint(endpoint: String?): Pair<String, Int>? {
    val trimmed = endpoint?.trim().orEmpty()
    val hostAndPort =
        when {
            trimmed.isEmpty() -> null
            trimmed.startsWith("[") -> splitBracketedIpv6Endpoint(trimmed)
            else -> splitIpv4Endpoint(trimmed)
        }
    return hostAndPort?.let { (host, portText) ->
        val asciiDigits = portText.isNotEmpty() && portText.all { it in '0'..'9' }
        val port = if (asciiDigits) portText.toIntOrNull()?.takeIf { it in MIN_PORT..MAX_PORT } else null
        port?.let { host to it }
    }
}

/** Converts MDK's installation-wide [NetworkStatusFfi] into an [AppNetworkRoute], failing closed on auth/errors. */
internal fun NetworkStatusFfi.toAppNetworkRoute(): AppNetworkRoute =
    when (mode) {
        NetworkModeFfi.OFF -> AppNetworkRoute.Direct
        NetworkModeFfi.REQUIRED ->
            if (authenticated) {
                AppNetworkRoute.FailClosed(
                    reason = "authenticated_proxy_credentials_unavailable",
                    allowsMdkRelayTraffic = true,
                )
            } else {
                parseNumericProxyEndpoint(proxyEndpoint)?.let { (host, port) ->
                    AppNetworkRoute.Socks5(host = host, port = port, torEgress = torEgress)
                } ?: AppNetworkRoute.FailClosed("invalid_proxy_endpoint")
            }
    }

/**
 * Process-wide bridge to MDK's installation network policy for Android-owned HTTP and DNS callers.
 *
 * [attach] runs synchronously in `WhiteNoiseApplication.onCreate()` without touching disk or JNI on Main.
 * Once bound, every off-main [currentRoute] read checks MDK's installed process policy (cached once non-null)
 * or falls back to MDK's saved policy before `MarmotClient` opens, failing closed on any native/policy error.
 */
internal object AppNetworkPolicy {
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var rootPath: String? = null

    @Volatile
    private var runtimeBound: Boolean = false

    private val installedRoute = AtomicReference<AppNetworkRoute?>(null)
    private val testRouteOverride = AtomicReference<AppNetworkRoute?>(null)
    private val testRouteProvider = AtomicReference<(() -> AppNetworkRoute)?>(null)

    /** True after MDK reported [dev.ipf.marmotkit.NetworkPolicySaveFfi.SAVED_FOR_RESTART] in this process. */
    @Volatile
    var restartPending: Boolean = false

    /** Binds the Android application context without performing disk or JNI work on the main thread. */
    fun attach(context: Context) {
        val app = context.applicationContext
        appContext = app
        rootPath = File(app.filesDir, MarmotClient.ROOT_DIRECTORY).absolutePath
        runtimeBound = true
    }

    /** Clears the cached installed route after tests or a pre-client policy installation. */
    fun invalidateCache() {
        installedRoute.set(null)
    }

    /** Returns the active [AppNetworkRoute] for this process, failing closed if the policy cannot be verified. */
    fun currentRoute(): AppNetworkRoute =
        testRouteOverride.get()
            ?: testRouteProvider.get()?.invoke()
            ?: if (!runtimeBound) {
                AppNetworkRoute.Direct
            } else {
                installedRoute.get() ?: resolveBoundRoute()
            }

    /** Runs [block] with [route] pinned as the active policy in unit tests. */
    @VisibleForTesting
    fun <T> withRouteForTest(
        route: AppNetworkRoute,
        block: () -> T,
    ): T {
        val previous = testRouteOverride.getAndSet(route)
        return try {
            block()
        } finally {
            testRouteOverride.set(previous)
        }
    }

    /** Sets a test override route; pair with [clearRouteForTest] in tear-down. */
    @VisibleForTesting
    fun setRouteForTest(route: AppNetworkRoute) {
        testRouteOverride.set(route)
    }

    /** Sets a dynamic test route provider; pair with [clearRouteForTest] in tear-down. */
    @VisibleForTesting
    fun setRouteProviderForTest(provider: (() -> AppNetworkRoute)?) {
        testRouteProvider.set(provider)
    }

    /** Removes any active test route override or provider. */
    @VisibleForTesting
    fun clearRouteForTest() {
        testRouteOverride.set(null)
        testRouteProvider.set(null)
    }

    /** Exercises bounded pre-client route loading against [MarmotClientRootGate] without JNI. */
    @VisibleForTesting
    fun loadPreClientRouteForTest(
        readInstalled: () -> AppNetworkRoute? = { null },
        loadSaved: () -> AppNetworkRoute? = { AppNetworkRoute.Direct },
    ): AppNetworkRoute = loadPreClientRoute("", readInstalled, loadSaved)

    /** Resolves the bound runtime route from installed or saved policy, failing closed if missing or unavailable. */
    @Suppress("TooGenericExceptionCaught")
    private fun resolveBoundRoute(): AppNetworkRoute {
        val context = appContext ?: return AppNetworkRoute.FailClosed("runtime_context_missing")
        val root = rootPath ?: return AppNetworkRoute.FailClosed("runtime_root_missing")
        val initialized = runCatching { MarmotAndroid.initialize(context) }.isSuccess
        return if (!initialized) {
            AppNetworkRoute.FailClosed("native_init_failed")
        } else {
            readInstalledRoute() ?: loadPreClientRoute(root)
        }
    }

    /** Reads and caches MDK's process-installed network route, returning null before installation. */
    @Suppress("TooGenericExceptionCaught")
    private fun readInstalledRoute(): AppNetworkRoute? =
        installedRoute.get()
            ?: try {
                val route = networkStatus()?.toAppNetworkRoute()
                if (route != null) {
                    installedRoute.compareAndSet(null, route)
                    installedRoute.get() ?: route
                } else {
                    null
                }
            } catch (_: Throwable) {
                AppNetworkRoute.FailClosed("installed_network_policy_invalid")
            }

    /** Reads MDK's saved policy under [MarmotClientRootGate] with a bounded wait, failing closed on error. */
    @Suppress("TooGenericExceptionCaught")
    private fun loadPreClientRoute(
        root: String,
        readInstalled: () -> AppNetworkRoute? = ::readInstalledRoute,
        loadSaved: () -> AppNetworkRoute? = { loadNetworkPolicy(root)?.toAppNetworkRoute() },
    ): AppNetworkRoute =
        try {
            val timeoutMs = AppNetworkTransport.remainingLeaseTimeoutMillis(PRE_CLIENT_LEASE_TIMEOUT_MS)
            if (timeoutMs <= 0L) {
                readInstalled() ?: AppNetworkRoute.FailClosed("saved_network_policy_unavailable")
            } else {
                MarmotClientRootGate.withBlockingLease(
                    timeoutMillis = timeoutMs,
                    registerAbort = AppNetworkTransport.activeResolveAbortRegistrar(),
                ) {
                    readInstalled() ?: loadSaved() ?: AppNetworkRoute.Direct
                } ?: readInstalled() ?: AppNetworkRoute.FailClosed("saved_network_policy_unavailable")
            }
        } catch (_: Throwable) {
            // A concurrent MarmotClient open may have claimed the root lease and installed the policy.
            readInstalled() ?: AppNetworkRoute.FailClosed("saved_network_policy_unavailable")
        }

    private const val PRE_CLIENT_LEASE_TIMEOUT_MS = 2_000L
}

/** Parses a strict ASCII numeric IPv4 or IPv6 literal into an [InetAddress] without invoking DNS. */
internal fun parseNumericIpLiteral(host: String): InetAddress? {
    val trimmed = host.trim().removeSurrounding("[", "]")
    return when {
        trimmed.isEmpty() -> null
        isStrictIpv4Literal(trimmed) ->
            runCatching {
                val bytes = trimmed.split('.').map { it.toInt().toByte() }.toByteArray()
                InetAddress.getByAddress(bytes)
            }.getOrNull()
        isStrictIpv6Literal(trimmed) -> runCatching { InetAddress.getByName("[$trimmed]") }.getOrNull()
        else -> null
    }
}

/** Splits a `[ipv6]:port` string into its validated IPv6 host literal and port token. */
private fun splitBracketedIpv6Endpoint(trimmed: String): Pair<String, String>? {
    val closeIndex = trimmed.indexOf(']')
    val validBrackets = closeIndex > 1 && closeIndex + 2 <= trimmed.length && trimmed[closeIndex + 1] == ':'
    val host = if (validBrackets) trimmed.substring(1, closeIndex) else ""
    return if (validBrackets && isStrictIpv6Literal(host)) {
        host to trimmed.substring(closeIndex + 2)
    } else {
        null
    }
}

/** Splits an `ipv4:port` string into its validated IPv4 host literal and port token. */
private fun splitIpv4Endpoint(trimmed: String): Pair<String, String>? {
    val colonIndex = trimmed.lastIndexOf(':')
    val singleColon = colonIndex > 0 && colonIndex == trimmed.indexOf(':')
    val host = if (singleColon) trimmed.substring(0, colonIndex) else ""
    return if (singleColon && isStrictIpv4Literal(host)) {
        host to trimmed.substring(colonIndex + 1)
    } else {
        null
    }
}

/** Returns true when [host] is a canonical four-octet dotted-decimal IPv4 literal. */
private fun isStrictIpv4Literal(host: String): Boolean {
    val parts = host.split('.')
    return parts.size == IPV4_PART_COUNT && parts.all(::isValidIpv4Octet)
}

/** Returns true when [part] is an ASCII IPv4 octet in 0..255 with no leading zeroes. */
private fun isValidIpv4Octet(part: String): Boolean {
    val noLeadingZero = part.length == 1 || !part.startsWith('0')
    return part.isNotEmpty() && part.all { it in '0'..'9' } && noLeadingZero && part.toIntOrNull() in 0..MAX_OCTET
}

/** Returns true when [host] is an unzoned ASCII IPv6 literal parseable without DNS resolution. */
private fun isStrictIpv6Literal(host: String): Boolean {
    val hasValidShape = host.isNotEmpty() && host.contains(':') && '%' !in host
    return hasValidShape && host.all(::isIpv6HostChar) && runCatching { InetAddress.getByName("[$host]") }.isSuccess
}

/** Returns true when [ch] is a valid ASCII character inside a bare IPv6 literal. */
private fun isIpv6HostChar(ch: Char): Boolean {
    val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
    return isHex || ch == ':' || ch == '.'
}

private const val MIN_PORT = 1
private const val MAX_PORT = 65535
private const val IPV4_PART_COUNT = 4
private const val MAX_OCTET = 255
