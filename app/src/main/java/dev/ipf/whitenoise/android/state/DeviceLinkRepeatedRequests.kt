package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi

/** How long an unanswered link request counts towards a profile's repeated requests. */
internal const val REPEATED_LINK_REQUEST_WINDOW_MS = 60 * 60 * 1000L

/**
 * How many such requests within [REPEATED_LINK_REQUEST_WINDOW_MS] make a profile's requests repeated. The second one is
 * enough: someone linking their own device answers the first, and anyone who keeps asking after a refusal is the
 * pattern that wears people into approving.
 */
internal const val REPEATED_LINK_REQUESTS = 2

/**
 * Whether a request in this state suggests someone else is asking: it still waits for an answer, or this user refused
 * it, or the two sides could not be matched. The warning says the key may be compromised, so everyday trouble does not
 * count: a request that timed out, was cancelled on the other device, or can't proceed until something is updated.
 */
internal fun DeviceLinkPromptStateFfi.isUnanswered(): Boolean =
    when (this) {
        DeviceLinkPromptStateFfi.Preparing,
        is DeviceLinkPromptStateFfi.Comparing,
        -> true
        DeviceLinkPromptStateFfi.CompetingRequests,
        is DeviceLinkPromptStateFfi.RateLimited,
        is DeviceLinkPromptStateFfi.CannotLink,
        DeviceLinkPromptStateFfi.UpdateNewDevice,
        DeviceLinkPromptStateFfi.UpdateThisDevice,
        DeviceLinkPromptStateFfi.TooManyDevices,
        DeviceLinkPromptStateFfi.Linking,
        DeviceLinkPromptStateFfi.Linked,
        is DeviceLinkPromptStateFfi.AddedElsewhere,
        -> false
        is DeviceLinkPromptStateFfi.Ended ->
            when (reason) {
                DeviceLinkEndReasonFfi.CANCELLED,
                DeviceLinkEndReasonFfi.CODES_DIFFER,
                DeviceLinkEndReasonFfi.VERIFICATION_FAILED,
                DeviceLinkEndReasonFfi.REJECTED,
                -> true
                else -> false
            }
    }

/**
 * Per profile in [snapshots], when each unanswered request was first seen ([nowMs]), from [before] and MDK's latest
 * prompts. MDK removes a declined prompt at once and a settled one some minutes after it settles, so a request it no
 * longer lists keeps the place it had; a listed one is kept only while it is still unanswered, so a request the user
 * linked stops counting. Entries older than [REPEATED_LINK_REQUEST_WINDOW_MS], and profiles no longer watched, drop.
 * This holds only when requests were seen, in memory: it is not a second store of MDK's prompts.
 */
internal fun unansweredLinkRequests(
    before: Map<String, Map<String, Long>>,
    snapshots: Map<String, DeviceLinkSnapshotFfi>,
    nowMs: Long,
): Map<String, Map<String, Long>> =
    snapshots
        .mapValues { (account, snapshot) ->
            val seen = before[account].orEmpty()
            val listed = snapshot.prompts.associateBy { it.promptId }
            val kept = seen.filterKeys { id -> listed[id]?.state?.isUnanswered() ?: true }
            val added =
                snapshot.prompts
                    .filter { it.state.isUnanswered() && it.promptId !in seen }
                    .associate { it.promptId to nowMs }
            (kept + added).filterValues { nowMs - it in 0 until REPEATED_LINK_REQUEST_WINDOW_MS }
        }.filterValues { it.isNotEmpty() }

/**
 * The profiles whose [unanswered] requests are repeated, so Link is no longer offered for any of their requests: at
 * least [REPEATED_LINK_REQUESTS] of them, one of which was refused. Two that merely wait side by side are not a sign of
 * anything. A profile without a snapshot can't be judged, so it is left out.
 */
internal fun repeatedLinkRequestAccounts(
    unanswered: Map<String, Map<String, Long>>,
    snapshots: Map<String, DeviceLinkSnapshotFfi>,
): Set<String> =
    unanswered
        .filter { (account, requests) ->
            val prompts = snapshots[account]?.prompts ?: return@filter false
            val waiting =
                prompts
                    .filter { it.state.isUnanswered() && it.state !is DeviceLinkPromptStateFfi.Ended }
                    .map { it.promptId }
            requests.size >= REPEATED_LINK_REQUESTS && requests.keys.any { it !in waiting }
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
                            val value = item as? String ?: return@mapNotNull null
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
                edit.putStringSet(account, requests.mapTo(mutableSetOf()) { (prompt, seen) -> "$seen:$prompt" })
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

    /** Durably removes unanswered link-request history for every account [removeAccount] selects. */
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
