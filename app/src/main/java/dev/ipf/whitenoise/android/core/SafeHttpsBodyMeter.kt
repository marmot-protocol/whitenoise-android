package dev.ipf.whitenoise.android.core

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection

/**
 * Tells a caller about a body it may never get. [onBytes] hears every read, also in a request that then fails or is
 * cancelled, and [onTooLarge] that the body is longer than allowed.
 */
internal class SafeHttpsBodyMeter(
    val onBytes: (Int) -> Unit = {},
    val onTooLarge: () -> Unit = {},
)

/**
 * Reads up to [limit] response bytes, or none of a body declared to be longer, while checking cancellation and the
 * monotonic [deadlineNanos] both before and immediately after every blocking read, including EOF. No read asks for
 * more than the one byte past [limit] that proves the body too long.
 */
internal fun HttpURLConnection.readBoundedBody(
    limit: Int,
    deadlineNanos: Long,
    nanoTime: () -> Long,
    cancellation: ActiveConnectionCancellation,
    meter: SafeHttpsBodyMeter,
): ByteArray? {
    if (contentLengthLong > limit) {
        meter.onTooLarge()
        return null
    }
    val expired = { cancellation.isCancelled() || SafeHttpsGet.deadlineExceeded(deadlineNanos, nanoTime()) }
    return inputStream.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        var failed = false
        var eof = false
        while (!failed && !eof) {
            val stopBefore = expired()
            val read = if (stopBefore) -1 else input.read(buffer, 0, minOf(buffer.size - 1, limit - total) + 1)
            if (read > 0) meter.onBytes(read)
            val stopAfter = expired()
            when {
                stopBefore || stopAfter -> failed = true
                read == -1 -> eof = true
                total + read > limit -> {
                    failed = true
                    meter.onTooLarge()
                }
                else -> {
                    total += read
                    output.write(buffer, 0, read)
                }
            }
        }
        if (failed) null else output.toByteArray()
    }
}
