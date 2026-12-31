package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async

/** Owns one shared native-or-legacy acquisition decision per attachment cache key. */
internal class InFlightAttachmentAcquisitions(
    private val scope: CoroutineScope,
    private val gate: AttachmentDownloadGate,
) {
    private val lock = Any()
    private val entries = mutableMapOf<String, Deferred<AttachmentAcquisitionOutcome>>()

    // Keys whose current owner a deliberate tap escalated, until that owner finishes (#4901).
    private val escalated = mutableSetOf<String>()

    // Keys whose current active owner was started as an automatic download (eligible for explicit promotion).
    private val automaticOwners = mutableSetOf<String>()

    /** Identifies a joined automatic owner so a deliberate tap can upgrade its native demand. */
    fun isActive(cacheKey: String): Boolean = synchronized(lock) { entries[cacheKey]?.isActive == true }

    /** True when the active owner of [key] started as an automatic download and can be promoted explicitly. */
    fun isAutomatic(key: String): Boolean = synchronized(lock) { isActive(key) && key in automaticOwners }

    /** The active owner of [cacheKey], whose Cancel must also drop a tap's request made on its behalf. */
    fun owner(cacheKey: String): Job? = synchronized(lock) { entries[cacheKey]?.takeIf { it.isActive } }

    /**
     * Marks the active owner of [cacheKey] as the user's own download, so it asks MDK explicitly when its demand runs
     * and no longer gives up on a lasting pause, and moves it to the front of the download queue. Changes nothing when
     * no owner is active. A tap [admissible] refuses, since a user Cancel superseded it, throws
     * [AttachmentTransferCancelledByUserException] and changes no owner, checked under the lock Cancel stops owners
     * under (#4901).
     */
    fun escalate(
        cacheKey: String,
        admissible: () -> Boolean,
    ) {
        synchronized(lock) {
            if (!admissible()) throw AttachmentTransferCancelledByUserException()
            if (entries[cacheKey]?.isActive != true) return
            escalated += cacheKey
            gate.promote(cacheKey)
        }
    }

    /** Whether a tap escalated the active owner of [cacheKey]. */
    fun isEscalated(cacheKey: String): Boolean = synchronized(lock) { cacheKey in escalated }

    /**
     * Joins active work without choosing a second network path. Interactive demand promotes the queued owner, and a
     * [foreground] bubble's automatic demand only brings it to the front of the automatic queue. When an owner
     * finishes, or a new owner replaces it before it has finished stopping, any such demand it never consumed is
     * dropped, so a later owner of the key does not inherit it (#4901). Work
     * [admissible] refuses, since a user Cancel superseded it, throws [AttachmentTransferCancelledByUserException].
     * [skipWhenOwned] keeps a batch from changing or waiting on a slot another request acquired first.
     */
    fun acquire(
        cacheKey: String,
        priority: AttachmentDownloadPriority,
        foreground: Boolean = false,
        admissible: () -> Boolean = { true },
        skipWhenOwned: Boolean = false,
        block: suspend CoroutineScope.() -> AttachmentAcquisitionOutcome,
    ): Deferred<AttachmentAcquisitionOutcome> =
        synchronized(lock) {
            // Checked under the lock a Cancel stops owners under, after its fence, so work the Cancel superseded can
            // neither join an owner nor register one once the Cancel has stopped them (#4901).
            if (!admissible()) throw AttachmentTransferCancelledByUserException()
            entries[cacheKey]?.takeIf { it.isActive }?.let { active ->
                if (skipWhenOwned) throw AttachmentAcquisitionAlreadyOwnedException()
                when {
                    // Only an explicit promotion escalates, so passive durable work keeps its pause grace.
                    priority == AttachmentDownloadPriority.Interactive -> gate.promote(cacheKey)
                    foreground -> gate.bringForward(cacheKey)
                }
                return@synchronized active
            }
            // A predecessor still finishing, cancelled or just done, no longer clears what a tap or a visible bubble
            // asked of it once replaced, so the new owner drops that before it can queue, rather than inherit it.
            if (cacheKey in entries) gate.forgetPending(cacheKey)
            scope.async(block = block).also { deferred ->
                // A new owner starts unescalated, even while a cancelled predecessor is still finishing.
                escalated.remove(cacheKey)
                if (priority == AttachmentDownloadPriority.Automatic) {
                    automaticOwners += cacheKey
                } else {
                    automaticOwners.remove(cacheKey)
                }
                entries[cacheKey] = deferred
                deferred.invokeOnCompletion {
                    synchronized(lock) {
                        if (entries[cacheKey] !== deferred) return@synchronized
                        entries.remove(cacheKey)
                        automaticOwners.remove(cacheKey)
                        escalated.remove(cacheKey)
                        // An owner settled from a cache or stopped first never registers, so its joins' promotion and
                        // visible demand end here instead of passing to the key's next owner.
                        gate.forgetPending(cacheKey)
                    }
                }
            }
        }

    /** Cancels only the active owner for an explicit user stop, preserving a newer retry. */
    fun cancel(
        cacheKey: String,
        cause: CancellationException,
    ): Boolean {
        val active = synchronized(lock) { entries[cacheKey]?.takeIf { it.isActive } }
        active?.cancel(cause)
        return active != null
    }

    /**
     * Cancels and forgets every owner whose key [keep] does not name. A kept owner stays registered, so its callers
     * still get the result and a later user [cancel] still stops it.
     */
    fun cancelAll(keep: (cacheKey: String) -> Boolean = { false }) {
        val owners =
            synchronized(lock) {
                val ended = entries.filterKeys { !keep(it) }
                // Completion handlers skip cleared entries, so drop their unconsumed visible demand here.
                ended.keys.forEach(gate::forgetPending)
                automaticOwners -= ended.keys
                escalated -= ended.keys
                entries -= ended.keys
                ended.values
            }
        owners.forEach { it.cancel() }
    }
}

/** A batch lost a slot to another consumer before it could acquire it. */
internal class AttachmentAcquisitionAlreadyOwnedException : CancellationException("attachment already owned")
