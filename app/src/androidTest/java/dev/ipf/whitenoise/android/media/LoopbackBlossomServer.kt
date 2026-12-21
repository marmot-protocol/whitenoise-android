package dev.ipf.whitenoise.android.media

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Minimal in-process HTTP/1.1 loopback Blossom server supporting PUT /upload and GET/HEAD /<sha256>.bin. */
internal class LoopbackBlossomServer : Closeable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val blobs = ConcurrentHashMap<String, ByteArray>()
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val running = AtomicBoolean(true)
    val rejectDownloads = AtomicBoolean(false)
    val downloadRequests = AtomicInteger(0)
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"

    private val worker =
        thread(isDaemon = true, name = "loopback-blossom") {
            while (running.get()) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                activeSockets += socket
                thread(isDaemon = true) {
                    try {
                        runCatching {
                            socket.soTimeout = SOCKET_TIMEOUT_MS
                            handle(socket)
                        }
                    } finally {
                        activeSockets.remove(socket)
                        runCatching { socket.close() }
                    }
                }
            }
        }

    /** Handles one Blossom upload or download request over loopback TCP. */
    private fun handle(socket: Socket) {
        socket.use { conn ->
            val input = BufferedInputStream(conn.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val contentLength = readContentLength(input)
            dispatchRequest(parts[0], parts[1], contentLength, input, conn.getOutputStream())
        }
    }

    /** Reads HTTP headers until blank line or EOF and returns the declared Content-Length. */
    private fun readContentLength(input: BufferedInputStream): Int {
        var contentLength = 0
        var line = readLine(input)
        while (!line.isNullOrEmpty()) {
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
            line = readLine(input)
        }
        return contentLength
    }

    /** Serves PUT /upload and GET/HEAD /<sha256>.bin over loopback. */
    private fun dispatchRequest(
        method: String,
        path: String,
        contentLength: Int,
        input: BufferedInputStream,
        out: OutputStream,
    ) {
        when {
            method == "PUT" && path == "/upload" -> handleUpload(input, contentLength, out)
            (method == "GET" || method == "HEAD") && path.length > 1 -> handleDownload(method, path, out)
            else -> writeResponse(out, "404 Not Found", "text/plain", ByteArray(0))
        }
    }

    /** Stores an uploaded ciphertext blob under its SHA-256 hex key. */
    private fun handleUpload(
        input: BufferedInputStream,
        contentLength: Int,
        out: OutputStream,
    ) {
        val body = readExactly(input, contentLength)
        val sha256 =
            MessageDigest
                .getInstance("SHA-256")
                .digest(body)
                .joinToString("") { "%02x".format(it) }
        blobs[sha256] = body
        val json =
            JSONObject()
                .put("url", "$baseUrl/$sha256.bin")
                .put("sha256", sha256)
                .put("size", body.size)
                .put("type", "application/octet-stream")
                .put("uploaded", System.currentTimeMillis() / 1_000L)
                .toString()
                .encodeToByteArray()
        writeResponse(out, "200 OK", "application/json", json)
    }

    /** Serves a stored ciphertext blob by SHA-256 hex path prefix unless downloads are disabled. */
    private fun handleDownload(
        method: String,
        path: String,
        out: OutputStream,
    ) {
        downloadRequests.incrementAndGet()
        if (rejectDownloads.get()) {
            writeResponse(out, "404 Not Found", "text/plain", ByteArray(0))
            return
        }
        val key = path.removePrefix("/").substringBefore('.')
        val blob = blobs[key]
        if (blob == null) {
            writeResponse(out, "404 Not Found", "text/plain", ByteArray(0))
        } else {
            writeResponse(
                out,
                "200 OK",
                "application/octet-stream",
                if (method == "HEAD") ByteArray(0) else blob,
                declaredLength = blob.size,
            )
        }
    }

    /** Reads one CRLF-terminated HTTP header line without over-reading the request body. */
    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    /** Reads exactly [length] bytes from the HTTP request body stream. */
    private fun readExactly(
        input: BufferedInputStream,
        length: Int,
    ): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return buffer.copyOf(offset)
    }

    /** Writes one HTTP/1.1 response with explicit length and closes the connection. */
    private fun writeResponse(
        out: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        declaredLength: Int = body.size,
    ) {
        val headers =
            buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(declaredLength).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
        out.write(headers.encodeToByteArray())
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    /** Stops accepting new loopback requests before draining and closing in-flight sockets. */
    override fun close() {
        running.set(false)
        runCatching { server.close() }
        worker.join(2_000L)
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 5_000
    }
}
