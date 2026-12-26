package dev.ipf.whitenoise.android.ui.chats

import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

/**
 * Everything that can still contact a picture's host after the screen is idle: the lists being computed, the calls into
 * MDK and the downloads of the app's loaders. A test that expects no request asks whether they are [busy], because a
 * request that only comes late would pass otherwise. While [readHeld], the test keeps MDK's own copy of a picture back,
 * and the loader waits for it without any work behind it.
 */
internal class PictureWorkers(
    private val readHeld: () -> Boolean = { false },
) {
    private val waiting = AtomicInteger()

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
     * Whether anything runs in the background or a loader still has a picture to fetch or to turn down, except for what
     * waits while [elsewhere] holds the download slots. A loader registers a picture before the place that wants it
     * goes idle.
     */
    fun busy(elsewhere: HeldPictureDownloads? = null): Boolean =
        CoroutinePool.tasks() > waiting.get() + (elsewhere?.keptThreads ?: 0) ||
            (elsewhere?.holding != true && !readHeld() && loadersBusy())

    /** Whether any picture is queued or downloading. */
    private fun loadersBusy(): Boolean =
        AvatarImageLoader.isPreWarmQueuedForTest() ||
            AvatarImageLoader.isInFlightForTest() ||
            GroupAvatarImageLoader.isInFlightForTest()
}

/**
 * Waits until every request that what is on the screen can lead to was made or turned down, however long a list or a
 * read behind it takes. It is not enough that the [workers] are idle once. Work that ended just before left its result
 * with the main thread, which may start the next step. So the main thread gets to do all it has, and after that the
 * pool must still be idle and must not have run anything meanwhile.
 */
internal fun ComposeTestRule.awaitPictureWork(
    workers: PictureWorkers = PictureWorkers(),
    elsewhere: HeldPictureDownloads? = null,
) {
    val deadline = System.nanoTime() + HANGS_AFTER_SECONDS * 1_000_000_000L
    val mainThread = shadowOf(Looper.getMainLooper())
    var before: Pair<Long, Long>? = null
    while (true) {
        waitForIdle()
        // The workers come first, because what they finish reaches the main thread before they go idle.
        val idle = !workers.busy(elsewhere) && mainThread.isIdle
        val now = if (idle) CoroutinePool.timeUsed() to mainClock.currentTime else null
        if (idle && now == before) return
        check(System.nanoTime() < deadline) { "the work behind the screen does not end" }
        before = now
        if (!idle) Thread.sleep(2L)
    }
}

/** Far more than any load takes, also on a machine that runs other things. */
internal const val HANGS_AFTER_SECONDS = 20L
