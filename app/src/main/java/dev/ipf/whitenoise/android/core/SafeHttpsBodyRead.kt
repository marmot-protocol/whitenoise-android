package dev.ipf.whitenoise.android.core

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection

/**
 * Reads up to [limit] response bytes while checking cancellation and the monotonic [deadlineNanos]
 * both before and immediately after every blocking read, including EOF.
 */
internal fun HttpURLConnection.readBoundedBody(
    limit: Int,
    deadlineNanos: Long,
    nanoTime: () -> Long,
    cancellation: ActiveConnectionCancellation,
): ByteArray? =
    inputStream.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        var failed = false
        var eof = false
        while (!failed && !eof) {
            if (cancellation.isCancelled() || SafeHttpsGet.deadlineExceeded(deadlineNanos, nanoTime())) {
                failed = true
            } else {
                val read = input.read(buffer)
                if (cancellation.isCancelled() || SafeHttpsGet.deadlineExceeded(deadlineNanos, nanoTime())) {
                    failed = true
                } else if (read == -1) {
                    eof = true
                } else if (total + read > limit) {
                    failed = true
                } else {
                    total += read
                    output.write(buffer, 0, read)
                }
            }
        }
        if (failed) null else output.toByteArray()
    }
