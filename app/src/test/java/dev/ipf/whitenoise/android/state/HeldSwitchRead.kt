package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/** Runs a coroutine in place and parks its first resumption, so a test decides when it goes on. */
internal class FirstResumptionGate : CoroutineDispatcher() {
    private val started = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val parked = CompletableDeferred<Runnable>()

    /** Runs the start and everything after the first resumption at once. */
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (started.compareAndSet(false, true) || !parked.complete(block)) block.run()
    }

    /** Waits until the coroutine is parked. */
    suspend fun awaitParked() {
        parked.await()
    }

    /**
     * Runs the parked resumption and parks nothing more. A test calls this in its `finally` too, because
     * `runBlocking` waits for a parked coroutine forever and would hide the failure that ended the test.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun release() {
        if (!released.compareAndSet(false, true)) return
        if (!parked.complete(Runnable {})) parked.getCompleted().run()
    }
}

/** An application context that can hold back reads of Android's notification switch made off the main thread. */
internal class HeldSwitchReadContext(
    base: Context,
) : ContextWrapper(base) {
    @Volatile
    private var held: CountDownLatch? = null

    /**
     * Runs [start] while no switch read can finish. A read that finished before its caller suspended would return
     * without a resumption, and a [FirstResumptionGate] would then park whatever the caller waits for next.
     */
    fun <T> whileReadsWait(start: () -> T): T {
        val reads = CountDownLatch(1)
        held = reads
        return try {
            start()
        } finally {
            held = null
            reads.countDown()
        }
    }

    override fun getApplicationContext(): Context = this

    /** Hands out the notification service off the main thread only once reads may finish. */
    override fun getSystemService(name: String): Any? {
        if (name == NOTIFICATION_SERVICE && Looper.myLooper() != Looper.getMainLooper()) held?.await()
        return super.getSystemService(name)
    }
}
