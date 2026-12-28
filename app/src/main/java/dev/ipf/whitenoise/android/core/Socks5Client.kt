package dev.ipf.whitenoise.android.core

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Minimal RFC 1928 SOCKS5 (no-auth) + Tor `RESOLVE` (`0xF0`) client for Android-owned transports.
 *
 * Every dial connects directly to the numeric proxy endpoint, vets resolved addresses against
 * [HostSafety.isPrivateOrLoopbackAddress], and tunnels `CONNECT` by numeric IPv4/IPv6 literal so
 * DNS never leaks locally in Tor mode and private/loopback rebinding stays blocked.
 */
internal object Socks5Client {
    internal const val DEFAULT_TIMEOUT_MS = 10_000

    private const val SOCKS_VERSION: Byte = 0x05
    private const val AUTH_NONE: Byte = 0x00
    private const val CMD_CONNECT: Byte = 0x01
    private const val CMD_TOR_RESOLVE: Byte = 0xF0.toByte()
    private const val RSV: Byte = 0x00
    private const val ATYP_IPV4: Byte = 0x01
    private const val ATYP_DOMAIN: Byte = 0x03
    private const val ATYP_IPV6: Byte = 0x04
    private const val REPLY_SUCCEEDED: Byte = 0x00
    private const val SOCKS_HEADER_BYTES = 4
    private const val INDEX_ATYP = 3
    private const val RESOLVE_DOMAIN_OFFSET = 5
    private const val PORT_BYTES = 2
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65535
    private const val MAX_ASCII_CODE = 0x7F
    private const val MAX_DOMAIN_BYTES = 255
    private const val IPV4_BYTES = 4
    private const val IPV6_BYTES = 16
    private const val BYTE_MASK = 0xFF
    private const val PORT_SHIFT = 8

    /**
     * Resolves [hostname] through Tor's SOCKS5 `RESOLVE` (`0xF0`) extension without local DNS.
     *
     * Bounds the entire lookup (connect + handshake + reply) to one absolute deadline and binds
     * the lookup socket to [registerAbort] so caller cancellation closes it promptly.
     */
    fun resolveTorHost(
        proxyAddress: InetSocketAddress,
        hostname: String,
        timeoutMillis: Int = DEFAULT_TIMEOUT_MS,
        registerAbort: (((() -> Unit)?) -> Unit)? = null,
        nanoTime: () -> Long = System::nanoTime,
    ): List<InetAddress> {
        val asciiHost = normalizeHostForResolve(hostname)
        val hostBytes = asciiHost.toByteArray(Charsets.US_ASCII)
        if (hostBytes.isEmpty() || hostBytes.size > MAX_DOMAIN_BYTES) {
            throw UnknownHostException("Invalid hostname for Tor resolution")
        }
        val effectiveTimeout = timeoutMillis.coerceAtLeast(1)
        val deadlineNanos = nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeout.toLong())
        Socket().use { socket ->
            registerAbort?.invoke { runCatching { socket.close() } }
            try {
                socket.connect(proxyAddress, remainingTimeoutMillis(deadlineNanos, nanoTime))
                performNoAuthHandshake(socket, deadlineNanos, nanoTime)
                val request = ByteArray(RESOLVE_DOMAIN_OFFSET + hostBytes.size + PORT_BYTES)
                request[0] = SOCKS_VERSION
                request[1] = CMD_TOR_RESOLVE
                request[2] = RSV
                request[INDEX_ATYP] = ATYP_DOMAIN
                request[SOCKS_HEADER_BYTES] = hostBytes.size.toByte()
                hostBytes.copyInto(request, destinationOffset = RESOLVE_DOMAIN_OFFSET)
                val out = socket.getOutputStream()
                out.write(request)
                out.flush()
                val resolved = readResolvedAddress(socket, asciiHost, deadlineNanos, nanoTime)
                if (HostSafety.isPrivateOrLoopbackAddress(resolved)) {
                    throw UnknownHostException("Tor resolved a non-public address")
                }
                return listOf(resolved)
            } finally {
                registerAbort?.invoke(null)
            }
        }
    }

    /** Connects [socket] to [proxyAddress] and opens a SOCKS5 `CONNECT` tunnel to a resolved [targetAddress]. */
    fun openTunnel(
        socket: Socket,
        proxyAddress: InetSocketAddress,
        targetAddress: InetSocketAddress,
        timeoutMillis: Int,
        connectProxy: (InetSocketAddress, Int) -> Unit,
        nanoTime: () -> Long = System::nanoTime,
    ) {
        val (targetIp, targetPort) = validateTunnelTarget(targetAddress)
        val connectTimeout = if (timeoutMillis > 0) timeoutMillis else DEFAULT_TIMEOUT_MS
        val deadlineNanos = nanoTime() + TimeUnit.MILLISECONDS.toNanos(connectTimeout.toLong())
        connectProxy(proxyAddress, remainingTimeoutMillis(deadlineNanos, nanoTime))
        val previousSoTimeout = socket.soTimeout
        try {
            performNoAuthHandshake(socket, deadlineNanos, nanoTime)
            sendConnectRequest(socket, targetIp, targetPort)
            readConnectReply(socket, deadlineNanos, nanoTime)
        } catch (error: IOException) {
            runCatching { socket.close() }
            throw error
        } finally {
            if (!socket.isClosed) {
                runCatching { socket.soTimeout = previousSoTimeout }
            }
        }
    }

    /** Validates that [targetAddress] carries a resolved public IP literal and a valid nonzero port. */
    private fun validateTunnelTarget(targetAddress: InetSocketAddress): Pair<InetAddress, Int> {
        val targetIp = targetAddress.address
        val targetPort = targetAddress.port
        val isPublicIp = targetIp != null && !HostSafety.isPrivateOrLoopbackAddress(targetIp)
        if (!isPublicIp || targetPort !in MIN_PORT..MAX_PORT) {
            throw IOException("Refusing unresolved, invalid, or non-public target on SOCKS5 tunnel")
        }
        return requireNotNull(targetIp) to targetPort
    }

    /** Normalizes [hostname] into a strict ASCII domain suitable for Tor's `RESOLVE` request. */
    private fun normalizeHostForResolve(hostname: String): String {
        val trimmed = hostname.trim().trimEnd('.')
        val ascii =
            trimmed
                .takeIf { it.isNotEmpty() }
                ?.let { runCatching { IDN.toASCII(it, IDN.USE_STD3_ASCII_RULES) }.getOrNull() }
                ?.takeIf { converted -> converted.isNotEmpty() && converted.none { it.code > MAX_ASCII_CODE } }
        return ascii ?: throw UnknownHostException("Invalid hostname for Tor resolution")
    }

    /** Negotiates the RFC 1928 no-authentication handshake on [socket] within [deadlineNanos]. */
    private fun performNoAuthHandshake(
        socket: Socket,
        deadlineNanos: Long,
        nanoTime: () -> Long,
    ) {
        val out = socket.getOutputStream()
        out.write(byteArrayOf(SOCKS_VERSION, 0x01, AUTH_NONE))
        out.flush()
        val input = socket.getInputStream()
        val version = readExactByte(socket, input, deadlineNanos, nanoTime)
        val method = readExactByte(socket, input, deadlineNanos, nanoTime)
        if (version != SOCKS_VERSION || method != AUTH_NONE) {
            throw IOException("SOCKS5 proxy rejected no-auth handshake (ver=$version method=$method)")
        }
    }

    /** Sends an RFC 1928 `CONNECT` request targeting the numeric [address] and [port]. */
    private fun sendConnectRequest(
        socket: Socket,
        address: InetAddress,
        port: Int,
    ) {
        val (atyp, addrBytes) =
            when (address) {
                is Inet4Address -> ATYP_IPV4 to address.address
                is Inet6Address -> ATYP_IPV6 to address.address
                else -> throw IOException("Unsupported IP address family for SOCKS5 CONNECT")
            }
        val request = ByteArray(SOCKS_HEADER_BYTES + addrBytes.size + PORT_BYTES)
        request[0] = SOCKS_VERSION
        request[1] = CMD_CONNECT
        request[2] = RSV
        request[INDEX_ATYP] = atyp
        addrBytes.copyInto(request, destinationOffset = SOCKS_HEADER_BYTES)
        request[request.size - 2] = ((port ushr PORT_SHIFT) and BYTE_MASK).toByte()
        request[request.size - 1] = (port and BYTE_MASK).toByte()
        val out = socket.getOutputStream()
        out.write(request)
        out.flush()
    }

    /** Reads and decodes the IPv4 or IPv6 address returned by Tor's `RESOLVE` (`0xF0`) command. */
    private fun readResolvedAddress(
        socket: Socket,
        hostname: String,
        deadlineNanos: Long,
        nanoTime: () -> Long,
    ): InetAddress {
        val input = socket.getInputStream()
        val version = readExactByte(socket, input, deadlineNanos, nanoTime)
        val reply = readExactByte(socket, input, deadlineNanos, nanoTime)
        readExactByte(socket, input, deadlineNanos, nanoTime) // RSV
        val atyp = readExactByte(socket, input, deadlineNanos, nanoTime)
        if (version != SOCKS_VERSION || reply != REPLY_SUCCEEDED) {
            throw UnknownHostException("Tor SOCKS5 RESOLVE failed (reply=$reply)")
        }
        val rawBytes =
            when (atyp) {
                ATYP_IPV4 -> readExactBytes(socket, input, IPV4_BYTES, deadlineNanos, nanoTime)
                ATYP_IPV6 -> readExactBytes(socket, input, IPV6_BYTES, deadlineNanos, nanoTime)
                else -> throw UnknownHostException("Tor SOCKS5 RESOLVE returned unsupported address type $atyp")
            }
        readExactBytes(socket, input, PORT_BYTES, deadlineNanos, nanoTime) // bound port (ignored by RESOLVE)
        return InetAddress.getByAddress(hostname, rawBytes)
    }

    /** Validates the RFC 1928 `CONNECT` reply header and drains the trailing bound address bytes. */
    private fun readConnectReply(
        socket: Socket,
        deadlineNanos: Long,
        nanoTime: () -> Long,
    ) {
        val input = socket.getInputStream()
        val version = readExactByte(socket, input, deadlineNanos, nanoTime)
        val reply = readExactByte(socket, input, deadlineNanos, nanoTime)
        readExactByte(socket, input, deadlineNanos, nanoTime) // RSV
        val atyp = readExactByte(socket, input, deadlineNanos, nanoTime)
        if (version != SOCKS_VERSION || reply != REPLY_SUCCEEDED) {
            throw IOException("SOCKS5 CONNECT failed (reply=$reply)")
        }
        val boundLength =
            when (atyp) {
                ATYP_IPV4 -> IPV4_BYTES
                ATYP_IPV6 -> IPV6_BYTES
                ATYP_DOMAIN -> readExactByte(socket, input, deadlineNanos, nanoTime).toInt() and BYTE_MASK
                else -> throw IOException("SOCKS5 CONNECT returned unsupported address type $atyp")
            }
        readExactBytes(socket, input, boundLength + PORT_BYTES, deadlineNanos, nanoTime)
    }

    /** Returns remaining milliseconds before [deadlineNanos], or throws [SocketTimeoutException]. */
    private fun remainingTimeoutMillis(
        deadlineNanos: Long,
        nanoTime: () -> Long,
    ): Int {
        val remainingNanos = deadlineNanos - nanoTime()
        if (remainingNanos <= 0L) throw SocketTimeoutException("SOCKS5 proxy operation timed out")
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos - 1L) + 1L
        return remainingMillis.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    /** Reads exactly one byte from [input] before [deadlineNanos] or throws on EOF/timeout. */
    private fun readExactByte(
        socket: Socket,
        input: InputStream,
        deadlineNanos: Long,
        nanoTime: () -> Long,
    ): Byte {
        socket.soTimeout = remainingTimeoutMillis(deadlineNanos, nanoTime)
        val value = input.read()
        if (value < 0) throw EOFException("Unexpected EOF from SOCKS5 proxy")
        return value.toByte()
    }

    /** Reads exactly [count] bytes from [input] before [deadlineNanos] or throws on EOF/timeout. */
    private fun readExactBytes(
        socket: Socket,
        input: InputStream,
        count: Int,
        deadlineNanos: Long,
        nanoTime: () -> Long,
    ): ByteArray {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            socket.soTimeout = remainingTimeoutMillis(deadlineNanos, nanoTime)
            val read = input.read(buffer, offset, count - offset)
            if (read < 0) throw EOFException("Unexpected EOF from SOCKS5 proxy")
            offset += read
        }
        return buffer
    }
}

/** [Socket] whose [connect] establishes a SOCKS5 TCP tunnel through [proxyAddress] before returning. */
internal class Socks5TunnelSocket(
    private val proxyAddress: InetSocketAddress,
) : Socket() {
    /** Connects this socket to [endpoint] through the configured SOCKS5 proxy using the default timeout. */
    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, Socks5Client.DEFAULT_TIMEOUT_MS)
    }

    /** Connects this socket to [endpoint] through the configured SOCKS5 proxy within [timeout] ms. */
    override fun connect(
        endpoint: SocketAddress,
        timeout: Int,
    ) {
        val target =
            endpoint as? InetSocketAddress
                ?: throw IOException("SOCKS5 tunnel requires an InetSocketAddress target")
        Socks5Client.openTunnel(
            socket = this,
            proxyAddress = proxyAddress,
            targetAddress = target,
            timeoutMillis = timeout,
            connectProxy = { proxy, connectTimeout -> super.connect(proxy, connectTimeout) },
        )
    }
}
