package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Explicit attachment Saves still running, by account label, so Sign out and Sign Out & Wipe can settle them before
 * they go on.
 * Settling cancels each Save and waits for it to finish: a Save still writing fails its owner check at the finalize
 * boundary and deletes its pending MediaStore entry, and a Save that already published stays published.
 *
 * A Save that is still fetching its file has written nothing outside the app, and a shared fetch can last as long as
 * its download. It is cancelled too, but not waited for: [fetching] stops it before it can write.
 */
internal object AttachmentSaveSettlement {
    private val lock = Any()
    private val running = mutableMapOf<String, MutableSet<TrackedSave>>()
    private val settling = mutableMapOf<String, Int>()

    /** What a running Save can be doing when its account is settled. */
    private enum class Phase { MayWrite, Fetching, Ended }

    /**
     * One running Save of [attachments], named by their [mediaCacheKey]. Its coroutine context carries it, so the code
     * that fetches its file can mark the fetch.
     */
    private class TrackedSave(
        val job: Job,
        val attachments: Set<String>,
    ) : AbstractCoroutineContextElement(TrackedSave) {
        companion object Key : CoroutineContext.Key<TrackedSave>

        val phase = MutableStateFlow(Phase.MayWrite)
    }

    /**
     * Runs [block] as one cancellable Save for [account]; an account being settled admits no new Save. [attachments]
     * are the [mediaCacheKey]s whose shared fetch must outlive an account switch for this Save.
     */
    suspend fun <T> track(
        account: String,
        attachments: Set<String> = emptySet(),
        block: suspend () -> T,
    ): T =
        coroutineScope {
            val save = TrackedSave(coroutineContext.job, attachments)
            synchronized(lock) {
                if (account in settling) throw CancellationException("attachment save account is being signed out")
                running.getOrPut(account) { mutableSetOf() }.add(save)
            }
            try {
                withContext(save) { block() }
            } finally {
                synchronized(lock) {
                    val saves = running[account]
                    saves?.remove(save)
                    if (saves?.isEmpty() == true) running.remove(account)
                }
                save.phase.value = Phase.Ended
            }
        }

    /**
     * Marks [fetch] as a tracked Save's wait for its file, which [holding] cancels but does not wait for. A Save
     * cancelled by the time the fetch returns ends here, so it never writes. Any other caller only runs [fetch].
     */
    suspend fun <T> fetching(fetch: suspend () -> T): T {
        val save = currentCoroutineContext()[TrackedSave]?.takeIf { it.phase.value == Phase.MayWrite } ?: return fetch()
        save.phase.value = Phase.Fetching
        val fetched =
            try {
                fetch()
            } finally {
                save.phase.value = Phase.MayWrite
            }
        save.job.ensureActive()
        return fetched
    }

    /** Whether a Save that nothing has stopped still needs the shared fetch of the attachment [cacheKey] names. */
    fun needsFetch(cacheKey: String): Boolean =
        synchronized(lock) {
            running.any { (account, saves) ->
                account !in settling && saves.any { it.job.isActive && cacheKey in it.attachments }
            }
        }

    /** Whether the caller runs inside a tracked Save. */
    suspend fun isSaving(): Boolean = currentCoroutineContext()[TrackedSave] != null

    /** Whether [account]'s Saves are being settled, which a Save's owner check treats as retirement. */
    fun isSettling(account: String): Boolean = synchronized(lock) { account in settling }

    /**
     * Cancels every running Save for [account], waits for those that may be writing, and refuses new ones until [block]
     * returns. The wait never lasts as long as a download or a large copy.
     */
    suspend fun <T> holding(
        account: String,
        block: suspend () -> T,
    ): T {
        val saves =
            synchronized(lock) {
                settling[account] = (settling[account] ?: 0) + 1
                running[account].orEmpty().toList()
            }
        try {
            saves.forEach { it.job.cancel() }
            // The cancellation comes first, so a Save seen fetching here can no longer write when its fetch returns.
            saves.forEach { save -> save.phase.first { it != Phase.MayWrite } }
            return block()
        } finally {
            synchronized(lock) {
                val remaining = (settling[account] ?: 1) - 1
                if (remaining > 0) settling[account] = remaining else settling.remove(account)
            }
        }
    }
}

/** Holds [account]'s Saves for a whole Sign Out & Wipe: running ones are settled first and none start until it ends. */
internal suspend fun <T> holdAttachmentSaves(
    account: String,
    block: suspend () -> T,
): T = AttachmentSaveSettlement.holding(account, block)

/**
 * Runs an admitted Sign out of [account] with its Saves held, as [holdAttachmentSaves] does for a wipe. Call it only
 * once the sign-out can no longer be refused, because it stops running Saves. Cancelling the caller no longer stops
 * [block], and the hold ends with it even when it fails, so an account that stays signed in can save again.
 */
internal suspend fun <T> holdAttachmentSavesForSignOut(
    account: String,
    block: suspend () -> T,
): T = withContext(NonCancellable) { holdAttachmentSaves(account, block) }
