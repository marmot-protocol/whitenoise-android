package dev.ipf.whitenoise.android.media

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Serves the one generated Blossom blob over loopback and controls the first response.
 *
 * Group setup can also upload the invite's group tree (mdk#4686). Inside the window that
 * [createJoinedFixtureGroup] marks, any bounded upload is kept apart and served without counting as an attachment.
 */
internal class AttachmentRecoveryBlobServer(
    private val payloadSize: Int,
    private val interruptFirstBody: Boolean,
    private val holdFirstBody: Boolean = interruptFirstBody,
) : Closeable {
    data class Download(
        val offset: Int,
        val validator: String?,
    )

    private val listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val downloads = CopyOnWriteArrayList<Download>()
    private val firstBody = CountDownLatch(1)
    private val firstDisconnect = CountDownLatch(1)
    private val shutdown = CountDownLatch(1)
    private var blob: ByteArray? = null
    private var hash = ""
    private val invites = mutableMapOf<String, ByteArray>()

    @Volatile private var inviteWindow = false

    @Volatile private var client: Socket? = null
    private val worker = thread(name = "attachment-recovery-http", isDaemon = true, block = ::serve)
    val port: Int get() = listener.localPort
    val requests: List<Download> get() = downloads.toList()

    /** Allows the first response to proceed after the test observes the required demand or lifecycle state. */
    fun releaseFirstBody() = firstBody.countDown()

    /** Waits for the server to observe the client disconnect from the paced first body. */
    fun awaitFirstDisconnect(): Boolean = firstDisconnect.await(8, TimeUnit.SECONDS)

    /** One request per connection suffices because the fixture serves a single receiving account. */
    private fun serve() {
        while (!listener.isClosed) {
            try {
                listener.accept().use { socket ->
                    client = socket
                    if (!listener.isClosed) respond(socket)
                }
            } catch (_: IOException) {
                // A cancelled or timed-out transfer closes its socket. Accept the next attempt.
            } finally {
                client = null
            }
        }
    }

    /** Reads only the request line and headers that the native fixture client sends. */
    private fun respond(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MILLIS
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = BufferedOutputStream(socket.getOutputStream())
        val request = input.readHeaderLine().split(' ')
        if (request.size != 3) return
        val headers = mutableMapOf<String, String>()
        repeat(MAX_HEADERS) {
            val line = input.readHeaderLine()
            if (line.isEmpty()) {
                val upload = request[0] == "PUT" && request[1] == "/upload"
                when {
                    request[0] == "POST" && request[1] in INVITE_MARKERS -> mark(output, request[1])
                    upload && inviteWindow -> acceptInvite(input, output, headers)
                    request[1].removePrefix("/").removeSuffix(".bin") in invites -> downloadInvite(output, request)
                    upload && blob == null -> accept(input, output, headers)
                    request[1] == "/$hash.bin" -> download(output, request[0], headers)
                    else -> output.sendHeaders("404 Not Found", 0)
                }
                return
            }
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
    }

    /** Opens or closes the invite setup window; the attachment upload stays exact outside it. */
    private fun mark(
        output: OutputStream,
        path: String,
    ) {
        inviteWindow = path == INVITE_START
        output.sendHeaders("200 OK", 0)
    }

    /** Keeps an invite tree blob uploaded during group setup apart from the counted attachment. */
    private fun acceptInvite(
        input: DataInputStream,
        output: OutputStream,
        headers: Map<String, String>,
    ) {
        val size = headers["content-length"]?.toIntOrNull()
        if (size == null || size !in 0..MAX_INVITE_BYTES) return output.sendHeaders("413 Content Too Large", 0)
        if (headers["expect"] == "100-continue") {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
            output.flush()
        }
        val body = ByteArray(size).also(input::readFully)
        val digest = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        invites[digest] = body
        output.sendUploadResult(digest, size)
    }

    /** Serves an invite tree blob in full without recording it as an attachment download. */
    private fun downloadInvite(
        output: OutputStream,
        request: List<String>,
    ) {
        val body = invites.getValue(request[1].removePrefix("/").removeSuffix(".bin"))
        if (request[0] != "GET" && request[0] != "HEAD") return output.sendHeaders("405 Method Not Allowed", 0)
        output.sendHeaders("200 OK", body.size, "Content-Type: application/octet-stream\r\n")
        if (request[0] == "GET") output.write(body)
        output.flush()
    }

    /** Writes the Blossom descriptor for a stored blob. */
    private fun OutputStream.sendUploadResult(
        digest: String,
        size: Int,
    ) {
        val result =
            JSONObject()
                .put("url", "http://127.0.0.1:$port/$digest.bin")
                .put("sha256", digest)
                .put("size", size)
                .put("type", "application/octet-stream")
                .put("uploaded", System.currentTimeMillis() / 1000)
                .toString()
                .toByteArray()
        sendHeaders("200 OK", result.size, "Content-Type: application/json\r\n")
        write(result)
        flush()
    }

    /** Bounds the upload to the known payload plus the native ciphertext authentication tag. */
    private fun accept(
        input: DataInputStream,
        output: OutputStream,
        headers: Map<String, String>,
    ) {
        val size = payloadSize + 16
        if (headers["content-length"]?.toIntOrNull() != size) {
            output.sendHeaders("400 Bad Request", 0)
            return
        }
        if (headers["expect"] == "100-continue") {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
            output.flush()
        }
        val body = ByteArray(size).also(input::readFully)
        blob = body
        hash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        output.sendUploadResult(hash, size)
    }

    /** Records the offset actually served and returns a partial body only for a matching validator. */
    private fun download(
        output: OutputStream,
        method: String,
        headers: Map<String, String>,
    ) {
        val body = blob ?: return output.sendHeaders("404 Not Found", 0)
        val etag = "\"$hash\""
        val metadata = "Content-Type: application/octet-stream\r\nAccept-Ranges: bytes\r\nETag: $etag\r\n"
        if (method == "HEAD") return output.sendHeaders("200 OK", body.size, metadata)
        if (method != "GET") return output.sendHeaders("405 Method Not Allowed", 0)
        val validator = headers["if-range"]
        val offset =
            RANGE
                .matchEntire(headers["range"].orEmpty())
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        val start = if (validator == etag && offset != null && offset in 0 until body.size) offset else 0
        downloads.add(Download(start, validator))
        val first = downloads.size == 1
        if (first && holdFirstBody && !firstBody.await(30, TimeUnit.SECONDS)) return
        output.sendDownloadHeaders(start, body.size, metadata)
        output.writeBody(body, first, start)
        output.flush()
    }

    /** Finish the held GIF in one write, keeping the interrupted and paced large-file cases distinct. */
    private fun OutputStream.writeBody(
        body: ByteArray,
        first: Boolean,
        start: Int,
    ) {
        when {
            first && interruptFirstBody -> write(body, 0, body.size / 2)
            first && !holdFirstBody -> writeSlowly(body)
            else -> write(body, start, body.size - start)
        }
    }

    /** Declares the full remaining length even when the fixture will cut the first body short. */
    private fun OutputStream.sendDownloadHeaders(
        start: Int,
        size: Int,
        metadata: String,
    ) {
        if (start > 0) {
            val range = "Content-Range: bytes $start-${size - 1}/$size\r\n"
            sendHeaders("206 Partial Content", size - start, metadata + range)
        } else {
            sendHeaders("200 OK", size, metadata)
        }
    }

    /** Keeps the first body active long enough for the native Cancel call to stop it. */
    private fun OutputStream.writeSlowly(body: ByteArray) {
        val chunk = 64 * 1024
        try {
            for (start in body.indices step chunk) {
                write(body, start, minOf(chunk, body.size - start))
                flush()
                if (shutdown.await(1, TimeUnit.SECONDS)) return
            }
        } catch (failure: IOException) {
            firstDisconnect.countDown()
            throw failure
        }
    }

    /** Reads a bounded ASCII header line without buffering any of the attachment itself. */
    private fun DataInputStream.readHeaderLine(): String {
        val line = ByteArrayOutputStream()
        repeat(MAX_HEADER_BYTES) {
            val byte = readUnsignedByte()
            if (byte == '\n'.code) return line.toString(Charsets.US_ASCII.name()).trimEnd('\r')
            line.write(byte)
        }
        throw IOException("fixture HTTP header exceeded its limit")
    }

    /** Flushes the fixed-length response envelope before any body pacing or interruption. */
    private fun OutputStream.sendHeaders(
        status: String,
        size: Int,
        extra: String = "",
    ) {
        write("HTTP/1.1 $status\r\nContent-Length: $size\r\nConnection: close\r\n$extra\r\n".toByteArray())
        flush()
    }

    /** Releases a held response and closes only this fixture's sockets. */
    override fun close() {
        shutdown.countDown()
        listener.close()
        client?.close()
        releaseFirstBody()
        worker.join(5_000L)
        check(!worker.isAlive) { "fixture HTTP server did not stop" }
    }

    private companion object {
        const val MAX_HEADER_BYTES = 8 * 1024
        const val MAX_HEADERS = 64
        const val SOCKET_TIMEOUT_MILLIS = 15_000
        const val MAX_INVITE_BYTES = 16 * 1024 * 1024
        const val INVITE_START = "/__invite-setup-start"
        val INVITE_MARKERS = setOf(INVITE_START, "/__invite-setup-end")
        val RANGE = Regex("bytes=([0-9]+)-")
    }
}
