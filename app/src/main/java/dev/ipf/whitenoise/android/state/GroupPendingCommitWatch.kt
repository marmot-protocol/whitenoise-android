package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.GroupPendingCommitFfi
import dev.ipf.marmotkit.GroupPendingCommitStateFfi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** A local read distinguishes a confirmed absence from an unavailable runtime. */
internal sealed interface PendingCommitRead {
    data class Known(
        val record: GroupPendingCommitFfi?,
    ) : PendingCommitRead

    data object Failed : PendingCommitRead
}

/** The two native delivery states that Group Info can explain without exposing relay details. */
internal enum class GroupPendingCommitNoticeKind { Sending, Stuck }

/** Holds one screen owner's last answer; only a STARTED screen runs [follow]. */
internal class GroupPendingCommitWatch(
    private val read: suspend () -> PendingCommitRead,
    private val owns: () -> Boolean,
) {
    var pending by mutableStateOf<GroupPendingCommitFfi?>(null)
        private set
    private val reads = StalenessGuard()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Coalesces changes during a read into one subsequent read. */
    fun requestRead() {
        wake.trySend(Unit)
    }

    /** Retires the answer and any in-flight publication when the screen loses its owner. */
    fun clear() {
        reads.advance { pending = null }
    }

    /** Reads on entry and wakes; hidden states wait for events rather than scheduling timers. */
    suspend fun follow() {
        while (currentCoroutineContext().isActive) {
            // This read already covers changes queued before it starts, including a stopped screen's wakes.
            while (wake.tryReceive().isSuccess) Unit
            val wait = readOnce()
            if (wait == null) wake.receive() else withTimeoutOrNull(wait) { wake.receive() }
        }
    }

    /** Keeps a failed read's last answer, but explicitly clears it when ownership has changed. */
    internal suspend fun readOnce(): Long? {
        if (!owns()) {
            clear()
            return null
        }
        val captured = reads.capture()
        val result = read()
        if (!owns()) {
            clear()
            return null
        }
        reads.runIfCurrent(captured) {
            if (result is PendingCommitRead.Known) pending = result.record
        }
        return nextPendingCommitReadMillis(pending)
    }
}

/** MDK owns the Sending/Stuck decision; polling follows only the notice currently shown. */
internal fun nextPendingCommitReadMillis(pending: GroupPendingCommitFfi?): Long? =
    when (groupPendingCommitNotice(pending)) {
        GroupPendingCommitNoticeKind.Sending -> PENDING_COMMIT_SENDING_POLL_MS
        GroupPendingCommitNoticeKind.Stuck -> PENDING_COMMIT_STUCK_POLL_MS
        null -> null
    }

/** Hides upkeep and departures, whose existing surfaces explain their progress. */
internal fun groupPendingCommitNotice(pending: GroupPendingCommitFfi?): GroupPendingCommitNoticeKind? {
    val kind = pending?.intentKind ?: return null
    if (kind in UPKEEP_INTENT_KINDS || kind in DEPARTURE_INTENT_KINDS) return null
    return when (pending.state) {
        GroupPendingCommitStateFfi.SENDING -> GroupPendingCommitNoticeKind.Sending
        GroupPendingCommitStateFfi.STUCK -> GroupPendingCommitNoticeKind.Stuck
    }
}

// MDK's send_intent_kind_str includes both ordinary and admin step-down departures.
private val DEPARTURE_INTENT_KINDS = setOf("leave", "step_down_and_leave", "disband")

private const val PENDING_COMMIT_SENDING_POLL_MS = 15_000L
private const val PENDING_COMMIT_STUCK_POLL_MS = 60_000L
