package dev.ipf.whitenoise.android.ui.navigation

import android.os.Looper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Captures every held read's route owner atomically with deciding whether that read must wait. */
internal class HeldRouteReads(
    private val effectJobs: MainLooperEffectJobs,
    private val timeoutMillis: Long,
) {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    private val lock = Any()
    private var holding = true
    private val jobs = mutableListOf<Job>()

    /** Holds each accepted read until release, preserving its actual routing job for a completion barrier. */
    fun awaitRelease() {
        val held =
            synchronized(lock) { holding.also { if (it) jobs += effectJobs.currentMainOwner() } }
        if (held) {
            started.countDown()
            check(release.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                "retired reads were never released"
            }
        }
    }

    /** Prevents subsequent reads from joining the held set before a newer tap is submitted. */
    fun stopHolding() {
        synchronized(lock) { holding = false }
    }

    /** A completed route owner has also finished its blocking IO child and any stale continuation. */
    fun completed(): Boolean = synchronized(lock) { jobs.isNotEmpty() && jobs.all { it.isCompleted } }
}

/** Test-local context follows Compose effects into IO without adding a production routing hook. */
internal class MainLooperEffectJobs :
    AbstractCoroutineContextElement(Key),
    ThreadContextElement<Job?> {
    private val current = ThreadLocal<Job?>()
    private val mainJobs = ConcurrentHashMap.newKeySet<Job>()

    /** Remembers jobs executing on Main before their IO children run the fake binding. */
    override fun updateThreadContext(context: CoroutineContext): Job? {
        val previous = current.get()
        val job = context[Job]
        current.set(job)
        if (job != null && Looper.myLooper() == Looper.getMainLooper()) mainJobs += job
        return previous
    }

    /** Restores the prior coroutine when a dispatcher leaves this thread. */
    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: Job?,
    ) {
        current.set(oldState)
    }

    /** Finds the nearest captured Main ancestor, the effect that owns this particular native read. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun currentMainOwner(): Job {
        var job = checkNotNull(current.get()) { "the binding did not inherit its Compose effect context" }
        while (job !in mainJobs) {
            job = checkNotNull(job.parent) { "the read has no captured Main effect owner" }
        }
        return job
    }

    private companion object Key : CoroutineContext.Key<MainLooperEffectJobs>
}
