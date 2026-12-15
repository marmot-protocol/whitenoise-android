package dev.ipf.whitenoise.android.state

import android.os.Build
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

    /** Identifies a joined automatic owner so a deliberate tap can upgrade its native demand. */
    fun isActive(cacheKey: String): Boolean = synchronized(lock) { entries[cacheKey]?.isActive == true }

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
     */
    fun acquire(
        cacheKey: String,
        priority: AttachmentDownloadPriority,
        foreground: Boolean = false,
        admissible: () -> Boolean = { true },
        block: suspend CoroutineScope.() -> AttachmentAcquisitionOutcome,
    ): Deferred<AttachmentAcquisitionOutcome> =
        synchronized(lock) {
            // Checked under the lock a Cancel stops owners under, after its fence, so work the Cancel superseded can
            // neither join an owner nor register one once the Cancel has stopped them (#4901).
            if (!admissible()) throw AttachmentTransferCancelledByUserException()
            entries[cacheKey]?.takeIf { it.isActive }?.let { active ->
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
                entries[cacheKey] = deferred
                deferred.invokeOnCompletion {
                    synchronized(lock) {
                        if (entries[cacheKey] !== deferred) return@synchronized
                        entries.remove(cacheKey)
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

    /** Cancels and forgets every owner when the enclosing app-state session closes. */
    fun cancelAll() {
        val owners =
            synchronized(lock) {
                // Completion handlers skip cleared entries, so drop their unconsumed visible demand here.
                entries.keys.forEach(gate::forgetPending)
                escalated.clear()
                entries.values.toList().also { entries.clear() }
            }
        owners.forEach { it.cancel() }
    }
}

/** Shareable result of choosing one network acquisition path for an attachment. */
internal sealed interface AttachmentAcquisitionOutcome {
    /** Plaintext produced by the legacy download path. */
    data class LegacyBytes(
        val bytes: ByteArray,
    ) : AttachmentAcquisitionOutcome

    /** MarmotKit now retains the plaintext; each consumer must open its own lease. */
    data class NativeRetained(
        val request: AttachmentTransferRequest,
    ) : AttachmentAcquisitionOutcome
}

/** How one durable transfer may run once Android would otherwise stop ordinary background work. */
internal enum class AttachmentExecutionClass {
    /** An Android 14+ user-initiated data-transfer job, scheduled only for a visible explicit request. */
    UserInitiatedJob,

    /** A WorkManager request that promotes itself to a typed foreground service when it runs. */
    ForegroundWork,

    /** Ordinary background work that Android may stop whenever the app leaves the foreground. */
    OrdinaryWork,
}

/** The one decision that elevates reader-requested transfers; automatic work is never elevated. */
internal fun attachmentExecutionClass(
    priority: AttachmentDownloadPriority,
    userVisible: Boolean,
    sdkInt: Int,
): AttachmentExecutionClass =
    when {
        priority != AttachmentDownloadPriority.Interactive -> AttachmentExecutionClass.OrdinaryWork
        userVisible && sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> AttachmentExecutionClass.UserInitiatedJob
        else -> AttachmentExecutionClass.ForegroundWork
    }
