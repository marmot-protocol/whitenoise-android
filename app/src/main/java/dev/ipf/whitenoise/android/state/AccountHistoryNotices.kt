package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.HistoryNoticeFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Presents one account's account-wide "history may be incomplete" notices.
 *
 * The runtime owns the notices durably; this holder only mirrors the latest read
 * for the chat list. Group-scoped occurrences are left to that conversation's
 * recovery status, so each notice appears on exactly one surface. Notice ids
 * change whenever recovery re-arms, so they are never kept past the next read.
 */
@Stable
internal class AccountHistoryNotices(
    private val accountRef: String,
    private val readNotices: suspend (accountRef: String) -> List<HistoryNoticeFfi>,
    private val dismissNotice: suspend (accountRef: String, noticeId: String) -> Boolean,
    private val reportDismissFailure: (Throwable) -> Unit = {},
) {
    var notices by mutableStateOf<List<HistoryNoticeFfi>>(emptyList())
        private set

    var dismissing by mutableStateOf(false)
        private set

    // Serializes read-and-publish so an older read can never replace a newer one.
    private val reads = Mutex()

    /** Re-reads the account's notices; a failed advisory read keeps what is shown. */
    suspend fun refresh() {
        reads.withLock {
            val current = runCatchingCancellable { readNotices(accountRef) }.getOrNull() ?: return
            notices = current.filter { it.groupIdHex == null }
        }
    }

    /** Reads once, then re-reads whenever the runtime reports this account's notices changed. */
    suspend fun observe(nextEvent: suspend () -> MarmotEventFfi?) {
        refresh()
        runCatchingCancellable {
            while (true) {
                val event = nextEvent() ?: return
                if (event is MarmotEventFfi.HistoryNoticesChanged && event.accountLabel == accountRef) refresh()
            }
        }
    }

    /**
     * Records dismissal of the shown ids and refreshes before enabling the action.
     * A false result means the id was already gone; native failures are reported.
     */
    suspend fun dismissAll() {
        if (dismissing) return
        val noticeIds = notices.map { it.noticeId }
        if (noticeIds.isEmpty()) return
        dismissing = true
        try {
            val firstFailure = dismissHistoryNoticeIds(noticeIds) { noticeId -> dismissNotice(accountRef, noticeId) }
            refresh()
            firstFailure?.let(reportDismissFailure)
        } finally {
            dismissing = false
        }
    }
}

/**
 * Tries every notice id captured when the user tapped Dismiss. A false result
 * means the id was already gone. Returns the first native failure after trying
 * the other ids; coroutine cancellation stops immediately.
 */
internal suspend fun dismissHistoryNoticeIds(
    ids: List<String>,
    dismiss: suspend (String) -> Boolean,
): Throwable? {
    var firstFailure: Throwable? = null
    ids.forEach { id ->
        runCatchingCancellable {
            dismiss(id)
        }.getOrElse { failure ->
            if (firstFailure == null) firstFailure = failure
        }
    }
    return firstFailure
}

internal class VoiceNotePreferences(
    private val preferences: SharedPreferences,
) {
    var sendHeldOnRelease by mutableStateOf(preferences.getBoolean(SEND_HELD_ON_RELEASE, false))
        private set

    fun updateSendHeldOnRelease(enabled: Boolean) {
        sendHeldOnRelease = enabled
        preferences.edit().putBoolean(SEND_HELD_ON_RELEASE, enabled).apply()
    }

    private companion object {
        const val SEND_HELD_ON_RELEASE = "voice_note_send_held_on_release"
    }
}

/**
 * Short-lived presentation intent for a roster mutation that MDK has not
 * reconciled yet. The authoritative [ConversationController.members] and
 * [ConversationController.group] values are never changed by this overlay.
 */
internal sealed interface OptimisticGroupRosterMutation {
    data class Invite(
        val memberRefs: List<String>,
    ) : OptimisticGroupRosterMutation

    data class Remove(
        val memberIdHex: String,
    ) : OptimisticGroupRosterMutation

    data class SetAdmin(
        val memberIdHex: String,
        val admin: Boolean,
    ) : OptimisticGroupRosterMutation
}

internal suspend fun canonicalGroupInviteRefs(
    memberRefs: List<String>,
    resolveAccountIdHex: suspend (String) -> String?,
): List<String> {
    val canonicalRefs = mutableListOf<String>()
    val seenInputs = mutableSetOf<String>()
    val seenAccountIds = mutableSetOf<String>()
    memberRefs.forEach { rawRef ->
        val memberRef = rawRef.trim()
        if (memberRef.isEmpty() || !seenInputs.add(memberRef)) return@forEach
        val accountIdHex =
            resolveAccountIdHex(memberRef)
                ?: throw IllegalArgumentException("Invalid member reference")
        if (seenAccountIds.add(accountIdHex.lowercase())) canonicalRefs += accountIdHex
    }
    return canonicalRefs
}

internal fun projectedGroupMembers(
    authoritativeMembers: List<AppGroupMemberRecordFfi>,
    mutation: OptimisticGroupRosterMutation?,
): List<AppGroupMemberRecordFfi> =
    if (mutation is OptimisticGroupRosterMutation.Remove) {
        authoritativeMembers.filterNot {
            it.memberIdHex.equals(mutation.memberIdHex, ignoreCase = true)
        }
    } else {
        authoritativeMembers
    }

internal fun pendingGroupInviteRefs(
    authoritativeMembers: List<AppGroupMemberRecordFfi>,
    mutation: OptimisticGroupRosterMutation?,
): List<String> {
    val refs = (mutation as? OptimisticGroupRosterMutation.Invite)?.memberRefs.orEmpty()
    if (refs.isEmpty()) return emptyList()
    val memberIds = authoritativeMembers.map { it.memberIdHex.lowercase() }.toSet()
    return refs.filterNot { it.lowercase() in memberIds }
}

internal fun projectedGroupAdmin(
    authoritativeAdmin: Boolean,
    memberIdHex: String,
    mutation: OptimisticGroupRosterMutation?,
): Boolean =
    (mutation as? OptimisticGroupRosterMutation.SetAdmin)
        ?.takeIf { it.memberIdHex.equals(memberIdHex, ignoreCase = true) }
        ?.admin
        ?: authoritativeAdmin

/** Immutable local action identity; never an authoritative timeline row or permission grant. */
internal data class PendingGroupMembershipActivity(
    val id: String,
    val mutation: OptimisticGroupRosterMutation,
)

/** Projects against the latest authoritative roster and rejects completion from superseded attempts. */
internal class OptimisticGroupRosterMutationTracker(
    private val onMembershipStarted: (String) -> Unit = {},
    private val onMembershipSettled: (String) -> Unit = {},
) {
    var current by mutableStateOf<OptimisticGroupRosterMutation?>(null)
        private set

    var pendingMembershipActivity by mutableStateOf<PendingGroupMembershipActivity?>(null)
        private set

    private val mutations = StalenessGuard()

    /** Retires only this invitation/removal presentation; late results cannot retire a newer attempt. */
    fun settleMembershipActivity(id: String?) {
        if (id != null && pendingMembershipActivity?.id == id) {
            pendingMembershipActivity = null
            onMembershipSettled(id)
        }
    }

    /** Projects [mutation] until its own completion, without clearing a newer mutation. */
    suspend fun <T> track(
        mutation: OptimisticGroupRosterMutation,
        block: suspend () -> T,
    ): T {
        val token =
            mutations.advance {
                current = mutation
                pendingMembershipActivity =
                    if (mutation is OptimisticGroupRosterMutation.SetAdmin) {
                        null
                    } else {
                        PendingGroupMembershipActivity(UUID.randomUUID().toString(), mutation).also {
                            onMembershipStarted(it.id)
                        }
                    }
            }
        return try {
            block()
        } finally {
            mutations.runIfCurrent(token) {
                current = null
                settleMembershipActivity(pendingMembershipActivity?.id)
            }
        }
    }
}
