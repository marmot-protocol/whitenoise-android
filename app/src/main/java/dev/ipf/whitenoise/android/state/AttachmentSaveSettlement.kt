package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll

/**
 * Explicit attachment Saves still running, by account label, so Sign Out & Wipe can settle them before it reports.
 * Settling cancels each Save and waits for it to finish: a Save still writing fails its owner check at the finalize
 * boundary and deletes its pending MediaStore entry, and a Save that already published stays published.
 */
internal object AttachmentSaveSettlement {
    private val lock = Any()
    private val running = mutableMapOf<String, MutableSet<Job>>()
    private val settling = mutableMapOf<String, Int>()

    /** Runs [block] as one cancellable Save for [account]; an account being settled admits no new Save. */
    suspend fun <T> track(
        account: String,
        block: suspend () -> T,
    ): T =
        coroutineScope {
            val save = coroutineContext.job
            synchronized(lock) {
                if (account in settling) throw CancellationException("attachment save account is being wiped")
                running.getOrPut(account) { mutableSetOf() }.add(save)
            }
            try {
                block()
            } finally {
                synchronized(lock) {
                    val saves = running[account]
                    saves?.remove(save)
                    if (saves?.isEmpty() == true) running.remove(account)
                }
            }
        }

    /** Whether [account]'s Saves are being settled, which a Save's owner check treats as retirement. */
    fun isSettling(account: String): Boolean = synchronized(lock) { account in settling }

    /** Cancels every running Save for [account] and returns once each has finished. */
    suspend fun settle(account: String) {
        val saves =
            synchronized(lock) {
                settling[account] = (settling[account] ?: 0) + 1
                running[account].orEmpty().toList()
            }
        try {
            saves.forEach(Job::cancel)
            saves.joinAll()
        } finally {
            synchronized(lock) {
                val remaining = (settling[account] ?: 1) - 1
                if (remaining > 0) settling[account] = remaining else settling.remove(account)
            }
        }
    }
}
