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
        var stopped = false
        while (!stopped) {
            if (cancellation.isCancelled() || SafeHttpsGet.deadlineExceeded(deadlineNanos, nanoTime())) {
                stopped = true
                break
            }
            val read = input.read(buffer)
            if (cancellation.isCancelled() || SafeHttpsGet.deadlineExceeded(deadlineNanos, nanoTime())) {
                stopped = true
                break
            }
            if (read == -1) break
            total += read
            if (total > limit) {
                stopped = true
                break
            }
            output.write(buffer, 0, read)
        }
        if (stopped) null else output.toByteArray()
    }
