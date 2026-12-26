package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.common.SearchWorkClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Admits one native message-search read at a time and keeps searches off the connection while a conversation opens.
 *
 * A MarmotKit text search scans the stored messages while holding the account's only database connection, and
 * it cannot be interrupted: cancelling the Kotlin caller leaves the scan running. Typing in search used to leave
 * one abandoned scan per keystroke queued on that connection, so a chat opened from the results could spend its
 * whole initial-read budget behind them and fail with "Couldn't load conversation".
 *
 * Search readers enter [read] on the native call's dispatcher, so the gate is free while the dispatch is pending
 * and a blocking scan releases it when native returns, even after cancellation. A search cancelled while still
 * waiting for the gate never starts its scan. The
 * conversation open runs its bounded initial read under the same gate: it queues behind the running scan (the
 * mutex is fair), and no search page can start a scan until the open's read has returned or timed out.
 */
internal class MessageSearchNativeGate {
    private val mutex = Mutex()

    suspend fun <T> read(block: suspend () -> T): T {
        val workClock = currentCoroutineContext()[SearchWorkClock]
        workClock?.markWaiting()
        return mutex.withLock {
            workClock?.markStarted()
            block()
        }
    }

    /** Lets optional startup reads fall back immediately if a search owns the database connection. */
    suspend fun <T> tryRead(block: suspend () -> T): T? {
        if (!mutex.tryLock()) return null
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }
}

/** The process-wide gate: every account's searches and opens share the single native runtime. */
internal val messageSearchNativeGate = MessageSearchNativeGate()
