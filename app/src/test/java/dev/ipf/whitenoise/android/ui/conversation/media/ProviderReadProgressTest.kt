package dev.ipf.whitenoise.android.ui.conversation.media

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

/** One provider read shares a single first-byte wait over all of its opens (#6471). */
class ProviderReadProgressTest {
    private var nowNanos = 0L
    private val limits = WatchdogLimits(idleMs = 15_000L, firstByteMs = 120_000L)
    private val progress = ProviderReadProgress { nowNanos }

    /** A second open gets only what the first one left of the wait. */
    @Test
    fun laterOpenGetsWhatIsLeftOfTheWait() {
        progress.opened()
        assertEquals(120L, remainingSeconds())
        pass(seconds = 40)
        assertEquals(80L, remainingSeconds())
        progress.byteRead()

        progress.opened()
        assertEquals(80L, remainingSeconds())
    }

    /** An open after the wait is used up still gets the idle limit, so a provider that now has the file can answer. */
    @Test
    fun openAfterAUsedUpWaitKeepsTheIdleLimit() {
        progress.opened()
        pass(seconds = 119)
        progress.byteRead()

        progress.opened()
        assertEquals(15L, remainingSeconds())
        pass(seconds = 15)
        assertEquals(0L, remainingSeconds())
    }

    /** Opening the file and waiting for its first byte count as one wait, also when a failed open is tried again. */
    @Test
    fun openAndFirstByteAreOneWait() {
        progress.opened()
        pass(seconds = 30)
        progress.touched()
        assertEquals(90L, remainingSeconds())
        pass(seconds = 30)
        progress.opened()
        assertEquals(60L, remainingSeconds())
    }

    /** Time spent reading a started stream or preparing its bytes is not part of the wait. */
    @Test
    fun readingAndPreparingDoNotUseUpTheWait() {
        progress.opened()
        progress.byteRead()
        repeat(20) {
            pass(seconds = 10)
            progress.byteRead()
        }
        pass(seconds = 10)
        assertEquals(5L, remainingSeconds())

        progress.opened()
        assertEquals(120L, remainingSeconds())
    }

    /** Lets [seconds] pass on the test clock. */
    private fun pass(seconds: Long) {
        nowNanos += TimeUnit.SECONDS.toNanos(seconds)
    }

    /** The seconds the read may still go without progress. */
    private fun remainingSeconds(): Long = TimeUnit.NANOSECONDS.toSeconds(progress.remainingNanos(limits))
}
