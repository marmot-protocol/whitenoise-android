package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.audio.awaitSignal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Deterministic barrier and lock-serialization coordination for conversation-card race tests. */
internal object ConversationCardRaceFixture {
    /** Launches [block] on a worker thread and captures either its value or any thrown failure. */
    fun <T> startWorker(block: () -> T): RaceWorker<T> = RaceWorker(block)

    /** Builds a [ConversationCardTestHook] that invokes [action] when [spec] is reached. */
    fun onBarrierHook(
        spec: CardBarrierSpec,
        oneShot: Boolean = false,
        action: (notificationTag: String, notificationId: Int) -> Unit,
    ): ConversationCardTestHook =
        object : ConversationCardTestHook {
            override fun onBarrier(
                op: ConversationCardOp,
                barrier: ConversationCardBarrier,
                notificationTag: String,
                notificationId: Int,
            ) {
                if (spec.matches(op, barrier, notificationTag, notificationId)) {
                    if (oneShot) ConversationCardPostSynchronizer.testHook = null
                    action(notificationTag, notificationId)
                }
            }
        }

    /** Builds a [ConversationCardTestHook] that invokes [action] when a waiter reaches [spec]. */
    fun onAwaitingLockHook(
        spec: CardLockWaitSpec,
        action: () -> Unit,
    ): ConversationCardTestHook =
        object : ConversationCardTestHook {
            override fun onAwaitingLock(
                op: ConversationCardOp,
                notificationTag: String,
                notificationId: Int,
            ) {
                if (spec.matches(op, notificationTag, notificationId)) {
                    action()
                }
            }
        }

    /**
     * Pauses [worker] at the first arrival on [spec], runs [whilePaused] on the test thread, releases the latch,
     * cleans up the hook, and propagates any failure from either side.
     */
    fun <T> runPausedAtBarrier(
        spec: CardBarrierSpec,
        whilePaused: () -> Unit,
        worker: () -> T,
    ): T {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val claimed = AtomicBoolean(false)
        ConversationCardPostSynchronizer.testHook =
            onBarrierHook(spec) { _, _ ->
                if (claimed.compareAndSet(false, true)) {
                    reached.countDown()
                    release.awaitSignal()
                }
            }
        val running = startWorker(worker)
        var failure: Throwable? = null
        try {
            reached.awaitSignal()
            whilePaused()
        } catch (throwable: Throwable) {
            failure = throwable
        } finally {
            release.countDown()
        }
        try {
            val result = running.awaitResult()
            failure?.let { throw it }
            return result
        } finally {
            ConversationCardPostSynchronizer.testHook = null
        }
    }

    /**
     * Holds [first] at [firstBarrier], launches [second] and waits until it queues on [waiterLock] while [first]
     * holds the barrier, then releases [first], joins both workers, clears the hook, and returns both outcomes.
     */
    fun <T, U> runSerializedRace(
        firstBarrier: CardBarrierSpec,
        waiterLock: CardLockWaitSpec,
        first: () -> T,
        second: () -> U,
    ): Pair<T, U> {
        val firstAtBarrier = CountDownLatch(1)
        val secondAwaitingLock = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        ConversationCardPostSynchronizer.testHook =
            serializedRaceHook(firstBarrier, waiterLock, firstAtBarrier, secondAwaitingLock, releaseFirst)
        val firstWorker = startWorker(first)
        var secondWorker: RaceWorker<U>? = null
        var failure: Throwable? = null
        try {
            firstAtBarrier.awaitSignal()
            secondWorker = startWorker(second)
            secondAwaitingLock.awaitSignal()
        } catch (throwable: Throwable) {
            failure = throwable
        } finally {
            releaseFirst.countDown()
        }
        try {
            val firstResult = firstWorker.awaitResult()
            val secondOutcome = secondWorker?.let { Result.success(it.awaitResult()) }
            failure?.let { throw it }
            return firstResult to checkNotNull(secondOutcome).getOrThrow()
        } finally {
            ConversationCardPostSynchronizer.testHook = null
        }
    }

    private fun serializedRaceHook(
        firstBarrier: CardBarrierSpec,
        waiterLock: CardLockWaitSpec,
        firstAtBarrier: CountDownLatch,
        secondAwaitingLock: CountDownLatch,
        releaseFirst: CountDownLatch,
    ): ConversationCardTestHook {
        val claimed = AtomicBoolean(false)
        val holdingAtBarrier = AtomicBoolean(false)
        return object : ConversationCardTestHook {
            override fun onBarrier(
                op: ConversationCardOp,
                barrier: ConversationCardBarrier,
                notificationTag: String,
                notificationId: Int,
            ) {
                if (firstBarrier.matches(op, barrier, notificationTag, notificationId) &&
                    claimed.compareAndSet(false, true)
                ) {
                    holdingAtBarrier.set(true)
                    firstAtBarrier.countDown()
                    releaseFirst.awaitSignal()
                    holdingAtBarrier.set(false)
                }
            }

            override fun onAwaitingLock(
                op: ConversationCardOp,
                notificationTag: String,
                notificationId: Int,
            ) {
                if (waiterLock.matches(op, notificationTag, notificationId) && holdingAtBarrier.get()) {
                    secondAwaitingLock.countDown()
                }
            }
        }
    }
}

/** Explicit barrier selector for [ConversationCardRaceFixture]. */
internal data class CardBarrierSpec(
    val op: ConversationCardOp? = null,
    val barrier: ConversationCardBarrier,
    val tag: String? = null,
    val id: Int? = null,
) {
    fun matches(
        actualOp: ConversationCardOp,
        actualBarrier: ConversationCardBarrier,
        notificationTag: String,
        notificationId: Int,
    ): Boolean {
        val tagMatches = tag == null || notificationTag == tag
        val idMatches = id == null || notificationId == id
        val opMatches = actualBarrier == barrier && (op == null || actualOp == op)
        return opMatches && tagMatches && idMatches
    }
}

/** Explicit lock-waiter selector for [ConversationCardRaceFixture]. */
internal data class CardLockWaitSpec(
    val op: ConversationCardOp,
    val tag: String? = null,
    val id: Int? = null,
) {
    fun matches(
        actualOp: ConversationCardOp,
        notificationTag: String,
        notificationId: Int,
    ): Boolean {
        val tagMatches = tag == null || notificationTag == tag
        val idMatches = id == null || notificationId == id
        return actualOp == op && tagMatches && idMatches
    }
}

/** Background race thread that captures and rethrows any [Throwable] on [awaitResult]. */
internal class RaceWorker<T>(
    block: () -> T,
) {
    private val finished = CountDownLatch(1)
    private val outcome = AtomicReference<Result<T>>()

    init {
        Thread {
            try {
                outcome.set(Result.success(block()))
            } catch (throwable: Throwable) {
                outcome.set(Result.failure(throwable))
            } finally {
                finished.countDown()
            }
        }.start()
    }

    fun awaitResult(): T {
        finished.awaitSignal()
        return checkNotNull(outcome.get()).getOrThrow()
    }
}
