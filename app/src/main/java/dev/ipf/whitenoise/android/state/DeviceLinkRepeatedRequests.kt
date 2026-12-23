package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi

/** How long a refused link request counts towards a profile's repeated requests. */
internal const val REPEATED_LINK_REQUEST_WINDOW_MS = 60 * 60 * 1000L

/**
 * How many link requests, refused within [REPEATED_LINK_REQUEST_WINDOW_MS] or still waiting, make a profile's requests
 * repeated. The second one is enough: someone linking their own device answers the first, and anyone who asks again
 * after a refusal is the pattern that wears people into approving.
 */
internal const val REPEATED_LINK_REQUESTS = 2

/** Marks a stored request as refused. */
private const val REFUSED_PREFIX = "refused:"

/** Whether a request in this state still waits for this user's answer. */
internal fun DeviceLinkPromptStateFfi.isWaiting(): Boolean =
    when (this) {
        DeviceLinkPromptStateFfi.Preparing,
        is DeviceLinkPromptStateFfi.Comparing,
        -> true
        else -> false
    }

/**
 * Whether a request in this state was refused by this user, or the two sides could not be matched. The warning says
 * the key may be compromised, so everyday trouble does not count: a request that timed out, was cancelled on the other
 * device, or can't proceed until something is updated.
 */
internal fun DeviceLinkPromptStateFfi.isRefused(): Boolean =
    when ((this as? DeviceLinkPromptStateFfi.Ended)?.reason) {
        DeviceLinkEndReasonFfi.CANCELLED,
        DeviceLinkEndReasonFfi.CODES_DIFFER,
        DeviceLinkEndReasonFfi.VERIFICATION_FAILED,
        DeviceLinkEndReasonFfi.REJECTED,
        -> true
        else -> false
    }

/**
 * Per profile in [snapshots], when each refused request was first seen ([nowMs]), from [before] and MDK's latest
 * prompts. A refused request MDK no longer lists keeps the place it had. A request that merely vanished is not added:
 * it may have timed out while the app was closed. A listed one leaves once it is approved or ends another way, and
 * entries older than [REPEATED_LINK_REQUEST_WINDOW_MS], and profiles no longer watched, drop.
 */
internal fun refusedLinkRequests(
    before: Map<String, Map<String, Long>>,
    snapshots: Map<String, DeviceLinkSnapshotFfi>,
    nowMs: Long,
): Map<String, Map<String, Long>> =
    snapshots
        .mapValues { (account, snapshot) ->
            val seen = before[account].orEmpty()
            val listed = snapshot.prompts.associate { it.promptId to it.state }
            val kept = seen.filterKeys { id -> listed[id]?.let { it.isRefused() || it.isWaiting() } ?: true }
            val added = listed.filter { (id, state) -> state.isRefused() && id !in seen }.mapValues { nowMs }
            (kept + added).filterValues { nowMs - it in 0 until REPEATED_LINK_REQUEST_WINDOW_MS }
        }.filterValues { it.isNotEmpty() }

/**
 * The profiles whose requests are repeated, so Link is no longer offered for any of them: at least
 * [REPEATED_LINK_REQUESTS] that were [refused] or still wait, one of them refused. Two that merely wait side by side
 * are not a sign of anything, and a refusal MDK has yet to apply still counts as waiting. A profile without a snapshot
 * can't be judged, so it is left out.
 */
internal fun repeatedLinkRequestAccounts(
    refused: Map<String, Map<String, Long>>,
    snapshots: Map<String, DeviceLinkSnapshotFfi>,
): Set<String> =
    refused
        .filter { (account, requests) ->
            val prompts = snapshots[account]?.prompts ?: return@filter false
            val waiting = prompts.filter { it.state.isWaiting() }.mapTo(mutableSetOf()) { it.promptId }
            (requests.keys + waiting).size >= REPEATED_LINK_REQUESTS && requests.keys.any { it !in waiting }
        }.keys

/** Local notice history only. MDK remains the owner of link requests and their answers. */
internal class DeviceLinkRequestHistory(
    context: Context,
) {
    private val lock = Any()
    private val pendingRemovedAccounts = mutableSetOf<String>()
    private val preferences = context.getSharedPreferences("device_link_request_history", Context.MODE_PRIVATE)

    fun read(): Map<String, Map<String, Long>> =
        synchronized(lock) {
            preferences.all
                .mapValues { (_, stored) ->
                    (stored as? Set<*>)
                        .orEmpty()
                        .mapNotNull { item ->
                            // Older versions stored every unanswered request without a prefix. Those are ignored.
                            val tagged = (item as? String)?.takeIf { it.startsWith(REFUSED_PREFIX) }
                            val value = tagged?.removePrefix(REFUSED_PREFIX) ?: return@mapNotNull null
                            val seen = value.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
                            val prompt = value.substringAfter(':', "")
                            prompt.takeIf(String::isNotEmpty)?.let { it to seen }
                        }.toMap()
                }.filterValues { it.isNotEmpty() }
        }

    fun write(
        history: Map<String, Map<String, Long>>,
        commit: Boolean = false,
    ) {
        synchronized(lock) {
            val removedKeys = preferences.all.keys - history.keys
            pendingRemovedAccounts.removeAll(history.keys)
            val edit = preferences.edit().clear()
            history.forEach { (account, requests) ->
                val stored = requests.mapTo(mutableSetOf()) { (prompt, seen) -> "$REFUSED_PREFIX$seen:$prompt" }
                edit.putStringSet(account, stored)
            }
            if (commit) {
                if (edit.commit()) pendingRemovedAccounts.clear() else pendingRemovedAccounts.addAll(removedKeys)
            } else {
                pendingRemovedAccounts.addAll(removedKeys)
                edit.apply()
            }
        }
    }

    /** Marks matching stored accounts for durable commit even if an async write evicts them first. */
    fun markPendingRemoval(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            pendingRemovedAccounts.addAll(preferences.all.keys.filter(removeAccount))
        }
    }

    /** Best-effort durable removal for an active wipe; retains failed deletes for later reconciliation. */
    fun forgetAccount(accountRef: String): Boolean =
        synchronized(lock) {
            val stale = preferences.all.keys.filter { it == accountRef }
            val toRemove = stale + pendingRemovedAccounts
            if (toRemove.isEmpty()) return@synchronized true
            val edit = preferences.edit()
            toRemove.forEach(edit::remove)
            val saved = edit.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
            } else {
                pendingRemovedAccounts.addAll(stale)
                pendingRemovedAccounts.add(accountRef)
            }
            saved
        }

    /** Durably removes refused link-request history for every account [removeAccount] selects. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            val stale = preferences.all.keys.filter(removeAccount)
            val toRemove = stale + pendingRemovedAccounts
            if (toRemove.isEmpty()) return
            val edit = preferences.edit()
            toRemove.forEach(edit::remove)
            val saved = edit.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
            } else {
                pendingRemovedAccounts.addAll(stale)
                error("device link request history cleanup not saved")
            }
        }
    }
}
