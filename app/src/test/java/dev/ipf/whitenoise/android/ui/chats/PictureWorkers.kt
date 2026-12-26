package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Everything that can still contact a picture's host after the screen is idle: the downloads of the app's loaders and
 * the calls into MDK. A test that expects no request asks whether they are [busy], because a request that only comes
 * late would pass otherwise.
 */
internal class PictureWorkers {
    private val running = AtomicInteger()
    private val waiting = AtomicInteger()

    /** Runs the app's calls into MDK on background threads and counts each one from its place in the queue on. */
    val nativeCalls: CoroutineDispatcher =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) {
                running.incrementAndGet()
                Dispatchers.IO.dispatch(context) {
                    try {
                        block.run()
                    } finally {
                        running.decrementAndGet()
                    }
                }
            }
        }

    /** Runs a call that keeps its thread until the test [answer]s it, which is no work that will end by itself. */
    fun <T> keepThreadFor(answer: suspend () -> T): T {
        waiting.incrementAndGet()
        try {
            return runBlocking { answer() }
        } finally {
            waiting.decrementAndGet()
        }
    }

    /**
     * Whether a call into MDK is on its way or, unless other downloads [hold the slots][slotsHeld], a loader still has
     * a picture to fetch or to turn down. A loader registers a picture before the place that wants it goes idle.
     */
    fun busy(slotsHeld: Boolean): Boolean = running.get() > waiting.get() || (!slotsHeld && loadersBusy())

    /** Whether any picture is queued or downloading. */
    private fun loadersBusy(): Boolean =
        AvatarImageLoader.isPreWarmQueuedForTest() ||
            AvatarImageLoader.isInFlightForTest() ||
            GroupAvatarImageLoader.isInFlightForTest()
}
