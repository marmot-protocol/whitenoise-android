package dev.ipf.whitenoise.android.state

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
 * [read] runs [block] under the gate. A blocking native call inside `withContext` keeps its caller suspended
 * until the call returns, even after cancellation, so the gate stays held for exactly as long as the scan
 * occupies the connection. A search cancelled while still waiting for the gate never starts its scan. The
 * conversation open runs its bounded initial read under the same gate: it queues behind the running scan (the
 * mutex is fair), and no search page can start a scan until the open's read has returned or timed out.
 */
internal class MessageSearchNativeGate {
    private val mutex = Mutex()

    suspend fun <T> read(block: suspend () -> T): T = mutex.withLock { block() }
}

/** The process-wide gate: every account's searches and opens share the single native runtime. */
internal val messageSearchNativeGate = MessageSearchNativeGate()
