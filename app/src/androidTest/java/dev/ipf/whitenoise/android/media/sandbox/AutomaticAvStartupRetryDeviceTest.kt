package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/** Delay delivery of one real service connection, leaving worker identity and retirement checks intact. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class AutomaticAvStartupRetryDeviceTest {
    /** One request must return the red poster without scrolling away and back. */
    @Test(timeout = 45_000L)
    fun videoPosterAfterLateConnection() {
        val probe = probeAfterSlowStart("red-h264.mp4", poster = true)
        val poster = checkNotNull(probe.poster)
        try {
            assertTrue(Color.red(poster.getPixel(poster.width / 2, poster.height / 2)) > 200)
        } finally {
            poster.recycle()
        }
    }

    /** A voice row must receive a positive duration from its original request. */
    @Test(timeout = 45_000L)
    fun voiceLengthAfterLateConnection() {
        assertTrue(probeAfterSlowStart("tone-aac.m4a", poster = false).durationMs > 0)
    }

    /** Give each case a fresh process owner and one uncached local file. */
    private fun probeAfterSlowStart(
        asset: String,
        poster: Boolean,
    ): MediaProbe {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = LateConnection(instrumentation.targetContext)
        val file = File.createTempFile("slow-start", ".bin", context.cacheDir)
        try {
            instrumentation.context.assets.open("native-av-corpus/$asset").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val scope = MediaTrustDomain.Conversation("test-account", "test-chat")
            val domain = checkNotNull(AutomaticAvDomain.received(scope, "a".repeat(64)))
            return IsolatedAutomaticAvTransport(context).use { transport ->
                val result = transport.requests.probe(file, 64, poster, domain) { true }
                assertEquals(2, context.starts.get())
                checkNotNull(result)
            }
        } finally {
            file.delete()
        }
    }

    /** Deliver the first callback after the execution deadline, on the original callback executor. */
    private class LateConnection(
        base: Context,
    ) : ContextWrapper(base) {
        val starts = AtomicInteger()

        override fun bindIsolatedService(
            service: Intent,
            flags: Int,
            instanceName: String,
            executor: Executor,
            conn: ServiceConnection,
        ): Boolean {
            val first = starts.incrementAndGet() == 1
            val deliverAt = SystemClock.elapsedRealtime() + MediaDecodePolicy.DEADLINE_MS + 250L
            val delayed =
                Executor { callback ->
                    executor.execute {
                        if (first) SystemClock.sleep((deliverAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                        callback.run()
                    }
                }
            return super.bindIsolatedService(service, flags, instanceName, delayed, conn)
        }
    }
}
