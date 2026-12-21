package dev.ipf.whitenoise.android.state

import okio.BufferedSource
import okio.ByteString.Companion.toByteString
import okio.buffer
import okio.source
import org.json.JSONObject
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Stores generated external-tree blobs and counts HTTP reads without contacting any real server. */
internal class ExternalTreeInviteBlossom : Closeable {
    private val listener = ServerSocket(0, BACKLOG, InetAddress.getByName(HOST))
    private val blobs = mutableMapOf<String, ByteArray>()
    private val uploads = AtomicInteger()
    private val reads = AtomicInteger()

    /** The fixture endpoint is configured on the inviter's deployment only. */
    val url: String = "http://$HOST:${listener.localPort}"

    /** A successful upload proves the inviter used an external tree for its Welcome. */
    val uploadCount: Int get() = uploads.get()

    /** Counts every GET or HEAD, including reads of an unknown blob. */
    val readCount: Int get() = reads.get()

    private val worker =
        thread(isDaemon = true, name = "external-tree-blossom") {
            while (!listener.isClosed) {
                val socket = runCatching { listener.accept() }.getOrNull() ?: break
                socket.use(::serve)
            }
        }

    /** Handles one bounded loopback request and records whether it uploads or reads a blob. */
    private fun serve(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = socket.source().buffer()
        val request = input.readUtf8LineStrict(MAX_HEADER_LINE_BYTES).split(' ')
        val path = request[1]
        val length = contentLength(input)
        when (request.first()) {
            "PUT" -> {
                require(path == "/upload" && length in 1..MAX_BLOB_BYTES)
                val bytes = input.readByteArray(length)
                val hash = bytes.toByteString().sha256().hex()
                blobs[hash] = bytes
                uploads.incrementAndGet()
                val descriptor = JSONObject().put("url", "$url/$hash").put("sha256", hash).put("size", length)
                reply(socket, "200 OK", "application/json", descriptor.toString().encodeToByteArray())
            }

            "GET", "HEAD" -> {
                reads.incrementAndGet()
                val blob = blobs[path.removePrefix("/")]
                if (blob == null) {
                    reply(socket, "404 Not Found", "application/octet-stream", ByteArray(0))
                } else {
                    reply(socket, "200 OK", "application/octet-stream", blob, head = request.first() == "HEAD")
                }
            }

            else -> reply(socket, "405 Method Not Allowed", "application/octet-stream", ByteArray(0))
        }
    }

    /** Reads the request headers and returns the declared body size for the bounded upload. */
    private fun contentLength(input: BufferedSource): Long {
        var length = 0L
        while (true) {
            val header = input.readUtf8LineStrict(MAX_HEADER_LINE_BYTES)
            if (header.isEmpty()) return length
            if (header.substringBefore(':').equals("Content-Length", ignoreCase = true)) {
                length = header.substringAfter(':').trim().toLong()
            }
        }
    }

    /** Writes a close-delimited fixture response, omitting the body for HEAD. */
    private fun reply(
        socket: Socket,
        status: String,
        type: String,
        body: ByteArray,
        head: Boolean = false,
    ) {
        val output = socket.getOutputStream()
        val headers =
            "HTTP/1.1 $status\r\nContent-Type: $type\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        output.write(headers.encodeToByteArray())
        if (!head) output.write(body)
        output.flush()
    }

    /** Stops accepting connections and waits for the bounded current request to finish. */
    override fun close() {
        listener.close()
        worker.join(SOCKET_TIMEOUT_MS.toLong())
        check(!worker.isAlive)
    }

    private companion object {
        const val HOST = "127.0.0.1"
        const val BACKLOG = 8
        const val SOCKET_TIMEOUT_MS = 5_000
        const val MAX_HEADER_LINE_BYTES = 8_192L
        const val MAX_BLOB_BYTES = 1_048_576L
    }
}
