package dev.ipf.whitenoise.android.state

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** Runs a Robolectric test while delivering Android Main continuations after IO or WorkManager suspends. */
internal fun <T> runMainLooperTest(block: suspend CoroutineScope.() -> T): T =
    runBlocking {
        val test = async { withTimeout(20_000L, block) }
        while (!test.isCompleted) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            delay(1)
        }
        test.await()
    }
