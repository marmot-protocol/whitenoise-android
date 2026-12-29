package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.DeviceGroupMoveStateFfi
import dev.ipf.marmotkit.DeviceGroupMoveViewFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import kotlinx.coroutines.delay

private const val RETAINED_ATTEMPTS = 20
private const val HISTORY_SECONDS = 7 * 24 * 60 * 60
private const val MISSED_LINK_READ_RETRY_MS = 1_000L
private const val MILLIS_PER_SECOND = 1_000L

internal class DeviceLinkRequestRecords(
    context: Context,
) {
    val refused = DeviceLinkRequestHistory(context)
    val attempts = DeviceLinkAttemptHistory(context)
}

/** A native prompt this installation reviewed or saw end without review. */
internal data class DeviceLinkAttempt(
    val id: String,
    val requestedAtSeconds: Long,
    val reviewed: Boolean,
)

/** Passive history from MDK snapshots, scoped to this installation and its signed-in profiles. */
@Stable
internal class DeviceLinkAttemptHistory(
    context: Context,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
) {
    private val lock = Any()
    private val pendingRemovedAccounts = mutableSetOf<String>()
    private val preferences = context.getSharedPreferences("missed_device_links", Context.MODE_PRIVATE)
    private var attempts by mutableStateOf(
        preferences.all.mapValues { (_, stored) -> (stored as? Set<*>).orEmpty().mapNotNull(::decodeAttempt) },
    )

    fun missed(accountRef: String): List<DeviceLinkAttempt> {
        val stored = attempts[accountRef].orEmpty()
        return recent(stored).filterNot { it.reviewed }
    }

    /** Marks matching stored or cached accounts for durable commit even if async observe evicts them first. */
    fun markPendingRemoval(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            pendingRemovedAccounts.addAll(preferences.all.keys.filter(removeAccount))
            pendingRemovedAccounts.addAll(attempts.keys.filter(removeAccount))
        }
    }

    fun forget(accountRef: String) =
        synchronized(lock) {
            val staleKeys = preferences.all.keys.filter { it == accountRef }
            val toRemove = staleKeys + pendingRemovedAccounts
            val next = attempts - accountRef
            if (toRemove.isEmpty() && next == attempts) return@synchronized
            val editor = preferences.edit()
            toRemove.forEach(editor::remove)
            val saved = editor.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
            } else {
                pendingRemovedAccounts.addAll(staleKeys)
                pendingRemovedAccounts.add(accountRef)
            }
            attempts = next
        }

    /** Durably removes stored and in-memory attempt history for every account [removeAccount] selects. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            val staleKeys = preferences.all.keys.filter(removeAccount)
            val toRemove = staleKeys + pendingRemovedAccounts
            val next = attempts.filterKeys { !removeAccount(it) }
            if (toRemove.isEmpty() && next == attempts) return
            val editor = preferences.edit()
            toRemove.forEach(editor::remove)
            val saved = editor.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
                attempts = next
            } else {
                pendingRemovedAccounts.addAll(staleKeys)
                attempts = next
                error("missed device link cleanup not saved")
            }
        }
    }

    fun reviewed(request: DeviceLinkRequest) {
        synchronized(lock) {
            val entry = DeviceLinkAttempt(request.promptId, request.requestedAtSeconds, reviewed = true)
            val previous = attempts[request.accountRef].orEmpty()
            val updated = recent(listOf(entry) + previous.filterNot { it.id == entry.id })
            updateLocked(attempts + (request.accountRef to updated))
        }
    }

    fun observe(
        snapshots: Map<String, DeviceLinkSnapshotFfi>,
        watchedAccounts: Set<String>,
    ) {
        synchronized(lock) {
            val next = attempts.filterKeys { it in watchedAccounts }.toMutableMap()
            for ((account, snapshot) in snapshots.filterKeys { it in watchedAccounts }) {
                val previous = next[account].orEmpty()
                val known = previous.mapTo(mutableSetOf(), DeviceLinkAttempt::id)
                val expired =
                    snapshot.prompts.mapNotNull { prompt ->
                        val reason = (prompt.state as? DeviceLinkPromptStateFfi.Ended)?.reason
                        if (reason == DeviceLinkEndReasonFfi.TIMED_OUT && known.add(prompt.promptId)) {
                            DeviceLinkAttempt(prompt.promptId, prompt.requestedAt.toLong(), reviewed = false)
                        } else {
                            null
                        }
                    }
                val kept = recent(previous + expired)
                if (kept.isNotEmpty()) next[account] = kept else next.remove(account)
            }
            updateLocked(next)
        }
    }

    private fun recent(attempts: List<DeviceLinkAttempt>): List<DeviceLinkAttempt> {
        val now = nowSeconds()
        return attempts
            .filter { now - it.requestedAtSeconds in 0..HISTORY_SECONDS }
            .sortedByDescending(DeviceLinkAttempt::requestedAtSeconds)
            .take(RETAINED_ATTEMPTS)
    }

    private fun updateLocked(next: Map<String, List<DeviceLinkAttempt>>) {
        if (next == attempts) return
        val removedByApply = (preferences.all.keys + attempts.keys) - next.keys
        pendingRemovedAccounts.removeAll(next.keys)
        pendingRemovedAccounts.addAll(removedByApply)
        val editor = preferences.edit().clear()
        next.forEach { (account, entries) ->
            editor.putStringSet(
                account,
                entries.mapTo(mutableSetOf()) { "${it.requestedAtSeconds}:${it.reviewed}:${it.id}" },
            )
        }
        editor.apply()
        attempts = next
    }
}

/** Classifies [DeviceLinkSnapshotFfi] for process-owned post-link maintenance wakes. */
internal fun DeviceLinkSnapshotFfi.postLinkSignal(linkedAtMs: Long? = null): PostLinkLinkSignal {
    val inProgress = newDevice.isInProgressLink()
    val directActive =
        chatProgress.any { it.isJoiningChats() } ||
            newDevice is NewDeviceLinkStateFfi.WaitingForOtherDevice ||
            newDevice is NewDeviceLinkStateFfi.Joining ||
            moves.any { it.isPendingDeviceGroupMove() }
    val awaitingInventory =
        !directActive &&
            newDevice is NewDeviceLinkStateFfi.Linked &&
            chatProgress.none { it.onNewDevice }
    return PostLinkLinkSignal(
        active = directActive,
        inProgressLink = inProgress,
        linkedAwaitingInventory = awaitingInventory,
        linkedAtMs = linkedAtMs.takeIf { awaitingInventory },
    )
}

/** Whether [NewDeviceLinkStateFfi] is an active linking attempt before reaching Linked or Ended. */
private fun NewDeviceLinkStateFfi?.isInProgressLink(): Boolean {
    val settled = this is NewDeviceLinkStateFfi.Linked || this is NewDeviceLinkStateFfi.Ended
    return this != null && !settled
}

/** Whether [DeviceGroupMoveViewFfi] is waiting for Welcome or joining the destination device group. */
private fun DeviceGroupMoveViewFfi.isPendingDeviceGroupMove(): Boolean {
    val waiting = state == DeviceGroupMoveStateFfi.WAITING_FOR_WELCOME
    return waiting || state == DeviceGroupMoveStateFfi.JOINING
}

/** Records terminal prompts and refreshes the paired link and import signals while the shell is stopped. */
internal suspend fun WhiteNoiseAppState.refreshMissedDeviceLinkAttempts(accountRef: String) {
    val watchedAccount = accounts.firstOrNull { it.label == accountRef && signInAlertsApply(it) }
    if (!linkedDevicesAvailable() || watchedAccount == null) return
    val generation = runtimeGeneration
    val reportWork = maintenanceLifecycle.postLinkSignalRead(accountRef)
    val snapshot = readDeviceLinkAttemptsWithRetry(accountRef, generation)
    val receiving = if (reportWork != null && generation == runtimeGeneration) readPostLinkHistory(accountRef) else null
    val watched = accounts.filter(::signInAlertsApply)
    val stillWatched = watched.any { it.label == accountRef && it.accountIdHex == watchedAccount.accountIdHex }
    if (generation == runtimeGeneration && stillWatched) {
        val linkedAtMs = deviceLinkRequests.linkedAwaitingCount[accountRef]
        reportWork?.invoke(snapshot?.postLinkSignal(linkedAtMs), receiving)
        if (snapshot != null) {
            deviceLinkRequests.attempts?.observe(
                mapOf(accountRef to snapshot),
                watched.mapTo(mutableSetOf()) { it.label },
            )
        }
    }
}

/** Recovers terminal prompts still retained by MDK after account loading or reconnecting the event stream. */
internal suspend fun WhiteNoiseAppState.refreshAllMissedDeviceLinkAttempts() {
    accounts.filter(::signInAlertsApply).forEach { refreshMissedDeviceLinkAttempts(it.label) }
}

private suspend fun WhiteNoiseAppState.readDeviceLinkAttemptsWithRetry(
    accountRef: String,
    generation: Int,
): DeviceLinkSnapshotFfi? =
    readDeviceLinkAttempts(accountRef) ?: run {
        delay(MISSED_LINK_READ_RETRY_MS)
        if (generation == runtimeGeneration) readDeviceLinkAttempts(accountRef) else null
    }

private suspend fun WhiteNoiseAppState.readDeviceLinkAttempts(accountRef: String): DeviceLinkSnapshotFfi? =
    runCatchingCancellable { marmotIo { deviceLinkSnapshot(accountRef) } }.getOrNull()

private fun decodeAttempt(stored: Any?): DeviceLinkAttempt? {
    val fields = (stored as? String)?.split(':', limit = 3).orEmpty()
    val time = fields.firstOrNull()?.toLongOrNull()
    val reviewed = fields.getOrNull(1)?.toBooleanStrictOrNull()
    val id = fields.getOrNull(2)?.takeIf(String::isNotEmpty)
    return if (time != null && reviewed != null && id != null) DeviceLinkAttempt(id, time, reviewed) else null
}
