package dev.ipf.whitenoise.android.ui.common

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.ref.WeakReference
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class SharedRelativeTimeClockTest {
    private class FakeResume(
        override var isResumed: Boolean = true,
    ) : ResumeSource {
        var observers = 0
        private var listener: ((Boolean) -> Unit)? = null

        override fun observe(onChange: (Boolean) -> Unit): () -> Unit {
            observers++
            listener = onChange
            // LifecycleRegistry brings a new observer up to the current state.
            if (isResumed) onChange(true)
            return {
                observers--
                listener = null
            }
        }

        fun set(value: Boolean) {
            isResumed = value
            listener?.invoke(value)
        }
    }

    // Virtual time 0 is 10 seconds into a minute.
    private val base = Instant.parse("2026-01-01T00:00:10Z")

    private fun TestScope.clock(resume: FakeResume): SharedRelativeTimeClock {
        val now = { base.plusMillis(currentTime) }
        return SharedRelativeTimeClock(resume, backgroundScope, now)
    }

    @Test
    fun ticksOncePerMinuteBoundaryForAnyNumberOfHolders() =
        runTest {
            val clock = clock(FakeResume())
            repeat(50) { clock.acquire() }
            advanceTimeBy(49_999)
            runCurrent()
            assertEquals(base, clock.now.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Instant.parse("2026-01-01T00:01:00Z"), clock.now.value)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(Instant.parse("2026-01-01T00:02:00Z"), clock.now.value)
        }

    @Test
    fun sharesOneObserverAndDetachesWhenLastHolderReleases() =
        runTest {
            val resume = FakeResume()
            val clock = clock(resume)
            clock.acquire()
            clock.acquire()
            assertEquals(1, resume.observers)
            clock.release()
            assertEquals(1, resume.observers)
            clock.release()
            assertEquals(0, resume.observers)
        }

    @Test
    fun idleClockDoesNotTick() =
        runTest {
            val clock = clock(FakeResume())
            clock.acquire()
            clock.release()
            advanceTimeBy(300_000)
            runCurrent()
            assertEquals(base, clock.now.value)
        }

    @Test
    fun pausedClockDoesNotTickAndResumeRefreshesImmediately() =
        runTest {
            val resume = FakeResume()
            val clock = clock(resume)
            clock.acquire()
            resume.set(false)
            advanceTimeBy(200_000)
            runCurrent()
            assertEquals(base, clock.now.value)
            resume.set(true)
            assertEquals(base.plusMillis(200_000), clock.now.value)
            // Resumed at 00:03:30, so the next boundary is 30 seconds away.
            advanceTimeBy(29_999)
            runCurrent()
            assertEquals(base.plusMillis(200_000), clock.now.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Instant.parse("2026-01-01T00:04:00Z"), clock.now.value)
        }

    @Test
    fun acquireWhilePausedStaysStopped() =
        runTest {
            val resume = FakeResume(isResumed = false)
            val clock = clock(resume)
            clock.acquire()
            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(base, clock.now.value)
            resume.set(true)
            assertEquals(base.plusMillis(120_000), clock.now.value)
        }

    @Test
    fun reacquireCatchesUpOnlyWhenTheMinuteChanged() =
        runTest {
            val clock = clock(FakeResume())
            clock.acquire()
            clock.release()
            advanceTimeBy(20_000)
            clock.acquire()
            assertEquals(base, clock.now.value)
            clock.release()
            advanceTimeBy(100_000)
            clock.acquire()
            assertEquals(base.plusMillis(120_000), clock.now.value)
            clock.release()
        }

    @Test
    fun idleReadUsesTheCurrentMinuteBeforeAcquireCatchesUp() =
        runTest {
            val clock = clock(FakeResume())
            advanceTimeBy(20_000)
            assertEquals(base, clock.read())
            advanceTimeBy(100_000)
            assertEquals(base.plusMillis(120_000), clock.read())
            clock.acquire()
            assertEquals(base.plusMillis(120_000), clock.now.value)
            assertEquals(clock.now.value, clock.read())
            clock.release()
        }

    @Test
    fun pausedHolderReadsTheCurrentMinuteForNewRows() =
        runTest {
            val resume = FakeResume()
            val clock = clock(resume)
            clock.acquire()
            resume.set(false)
            advanceTimeBy(20_000)
            assertEquals(base, clock.read())
            advanceTimeBy(100_000)
            assertEquals(base.plusMillis(120_000), clock.read())
            clock.release()
        }

    @Test
    fun newLabelFormatsAgainstItsCompositionUntilTheSharedClockPassesIt() {
        val tick = Instant.parse("2026-01-01T00:00:00Z")
        val composed = Instant.parse("2026-01-01T00:00:40Z")
        assertEquals(composed, relativeLabelTime(composed, tick))
        val nextTick = Instant.parse("2026-01-01T00:01:00Z")
        assertEquals(nextTick, relativeLabelTime(composed, nextTick))
    }

    @Test
    fun clockDoesNotKeepItsLifecycleOwnerAlive() {
        val ownerRef = attachAndDestroyOwner()
        repeat(GC_ATTEMPTS) {
            if (ownerRef.get() == null) return
            System.gc()
            System.runFinalization()
            Thread.sleep(GC_PAUSE_MILLIS)
        }
        assertNull("the shared clock map kept a destroyed owner alive", ownerRef.get())
    }

    /** Holds and releases an owner's clock like a destroyed screen, returning only a weak reference to the owner. */
    private fun attachAndDestroyOwner(): WeakReference<LifecycleOwner> {
        val owner = TestOwner()
        val clock = sharedClockFor(owner)
        // Created, not resumed: unit tests have no main dispatcher for the ticker.
        owner.registry.currentState = Lifecycle.State.CREATED
        clock.acquire()
        clock.release()
        owner.registry.currentState = Lifecycle.State.DESTROYED
        return WeakReference(owner)
    }

    /** Like an activity, its registry's observers reference the owner. */
    private class TestOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry

        init {
            registry.addObserver(LifecycleEventObserver { source, _ -> check(source === this) })
        }
    }

    private companion object {
        const val GC_ATTEMPTS = 20
        const val GC_PAUSE_MILLIS = 50L
    }
}
