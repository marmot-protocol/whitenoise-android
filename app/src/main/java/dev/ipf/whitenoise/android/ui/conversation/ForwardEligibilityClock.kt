package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

private const val MILLIS_PER_SECOND = 1_000L
private val MAX_EXPIRY_SECONDS = Long.MAX_VALUE.toULong() / MILLIS_PER_SECOND.toULong()

@Composable
internal fun rememberForwardEligibilityNowSeconds(retentionExpiries: List<ULong>): ULong {
    var nowMillis by remember(retentionExpiries) { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(retentionExpiries, lifecycle) {
        if (retentionExpiries.isEmpty()) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val current = System.currentTimeMillis()
                nowMillis = current
                val wait = forwardEligibilityRefreshDelayMillis(retentionExpiries, current) ?: break
                delay(wait)
            }
        }
    }
    return (nowMillis.coerceAtLeast(0L) / MILLIS_PER_SECOND).toULong()
}

internal fun forwardEligibilityRefreshDelayMillis(
    retentionExpiries: Iterable<ULong>,
    nowMillis: Long,
): Long? {
    val safeNowMillis = nowMillis.coerceAtLeast(0L)
    val nowSeconds = (safeNowMillis / MILLIS_PER_SECOND).toULong()
    val nextExpiry = retentionExpiries.filter { it > nowSeconds }.minOrNull()
    return nextExpiry
        ?.takeIf { it <= MAX_EXPIRY_SECONDS }
        ?.let { expiry ->
            (expiry.toLong() * MILLIS_PER_SECOND - safeNowMillis).coerceAtLeast(1L)
        }
}
