package dev.ipf.whitenoise.android.state

import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** One reviewed destination and its role choice, retained for an explicit retry. */
internal data class ProfileGroupInviteTarget(
    val groupIdHex: String,
    val title: String,
    val makeAdmin: Boolean = false,
)

/** What became of the membership change for one selected group. */
internal sealed interface ProfileGroupInviteResult {
    data object Pending : ProfileGroupInviteResult

    data object Adding : ProfileGroupInviteResult

    data class Accepted(
        val acceptance: InviteAcceptance,
    ) : ProfileGroupInviteResult

    data object Waited : ProfileGroupInviteResult

    /** The change stopped applying before the user chose to wait. The strip lists the group as [Waited]. */
    data object Unanswered : ProfileGroupInviteResult

    data class Failed(
        val error: ErrorPresentation,
    ) : ProfileGroupInviteResult

    data object Cancelled : ProfileGroupInviteResult
}

/** The reviewed destination and its latest result in the current operation. */
internal data class ProfileGroupInviteProgress(
    val target: ProfileGroupInviteTarget,
    val result: ProfileGroupInviteResult = ProfileGroupInviteResult.Pending,
)

/** The lifecycle of the app-wide invite operation. Cancelling leaves a dispatched commit to settle. */
internal enum class ProfileGroupInvitePhase {
    Running,
    Cancelling,
    Finished,
    Cancelled,
}

/** The visible app-wide status, pinned to the account that confirmed the reviewed destinations. */
internal data class ProfileGroupInviteSnapshot(
    val id: Long,
    val account: String,
    val recipientName: String,
    val groups: List<ProfileGroupInviteProgress>,
    val phase: ProfileGroupInvitePhase = ProfileGroupInvitePhase.Running,
    val attempt: Long = 1L,
) {
    val isTerminal: Boolean
        get() = phase == ProfileGroupInvitePhase.Finished || phase == ProfileGroupInvitePhase.Cancelled

    val canRetry: Boolean
        get() = isTerminal && groups.any { it.result is ProfileGroupInviteResult.Failed }
}

/** Runs one profile invite operation at a time in the app mutation scope, independent of any picker. */
@MainThread
internal class ProfileGroupInvites(
    private val scope: CoroutineScope,
) {
    private val snapshots = MutableStateFlow<ProfileGroupInviteSnapshot?>(null)
    val state: StateFlow<ProfileGroupInviteSnapshot?> = snapshots.asStateFlow()

    /** The shell observes operation changes without collecting every per-group update. */
    val operationId = state.map { it?.id }.distinctUntilChanged()

    /** Seeds the shell's operation ID observation when a strip is already visible. */
    val currentOperationId: Long?
        get() = state.value?.id

    @Volatile // Read by the admission fence on the native dispatcher.
    private var request: InviteRequest? = null
    private var nextId = 0L

    /** Shows an operation only while its own account is in view. Switching away hides it and leaves it running. */
    fun isVisible(id: Long): Boolean = state.value?.id == id && request?.let { owns(it) && it.isShown() } == true

    /** Whether an operation still has work to do, in view or not. Only one runs at a time, whatever its account. */
    val isRunning: Boolean
        get() = state.value?.isTerminal == false && request?.let(::owns) == true

    /** The person the running operation invites, or null when nothing runs for the account in view. */
    val runningRecipientIdHex: String?
        get() = request?.recipientIdHex?.takeIf { isRunning && request?.isShown?.invoke() == true }

    /**
     * Publishes the review immediately and dispatches its first destination after the caller can navigate. The
     * operation runs for as long as [stillOwned] holds. [isShown] says whether [account] is in view, and [staysInView]
     * also that no switch is taking it away. Otherwise [reportHidden] gets the destinations that failed once the
     * operation settles, and those whose question closed unanswered once another account's operation replaces it.
     */
    @Suppress("LongParameterList")
    fun start(
        account: String,
        recipientIdHex: String,
        recipientName: String,
        targets: List<ProfileGroupInviteTarget>,
        stillOwned: () -> Boolean,
        isShown: () -> Boolean = { true },
        staysInView: () -> Boolean = isShown,
        reportHidden: (notAdded: List<ProfileGroupInviteTarget>) -> Unit = {},
        invite: suspend (ProfileGroupInviteTarget, stillWanted: () -> Boolean) -> ProfileGroupInviteResult,
    ): Boolean {
        if (isRunning || targets.isEmpty() || !stillOwned()) return false
        request?.takeIf { state.value?.account != account }?.reportUnanswered()
        val next = InviteRequest(recipientIdHex, stillOwned, isShown, staysInView, reportHidden, invite)
        request = next
        val groups = targets.map { ProfileGroupInviteProgress(it) }
        nextId += 1
        launch(next, ProfileGroupInviteSnapshot(nextId, account, recipientName, groups))
        return true
    }

    /** Stops admission of further destinations and withdraws any unanswered group-change question. */
    fun cancel(expectedId: Long? = null): Boolean {
        val current = state.value
        val matchesId = expectedId == null || current?.id == expectedId
        if (!matchesId || current?.phase != ProfileGroupInvitePhase.Running || !isVisible(current.id)) return false
        snapshots.value = current.copy(phase = ProfileGroupInvitePhase.Cancelling)
        return true
    }

    /** Requeues only failed destinations, with their original role and ordering. */
    fun retry(expectedId: Long? = null): Boolean {
        val current = state.value?.takeIf { expectedId == null || it.id == expectedId }
        val lastRequest = request
        if (current?.canRetry != true) return false
        if (lastRequest?.stillOwned() != true) {
            clear()
            return false
        }
        if (!lastRequest.isShown()) return false
        val groups =
            current.groups.map { group ->
                if (group.result is ProfileGroupInviteResult.Failed) {
                    group.copy(result = ProfileGroupInviteResult.Pending)
                } else {
                    group
                }
            }
        lastRequest.attemptFailures.clear()
        lastRequest.hiddenFailures.clear()
        launch(
            lastRequest,
            current.copy(groups = groups, phase = ProfileGroupInvitePhase.Running, attempt = current.attempt + 1L),
        )
        return true
    }

    /** Clears a finished operation and its retry inputs, rejecting deferred dismisses from earlier attempts. */
    fun dismiss(
        expectedId: Long? = null,
        expectedAttempt: Long? = null,
    ): Boolean {
        val current = state.value?.takeIf { it.isTerminal }
        val matchesId = expectedId == null || current?.id == expectedId
        val matchesAttempt = expectedAttempt == null || current?.attempt == expectedAttempt
        if (current == null || !matchesId || !matchesAttempt) return false
        clear()
        return true
    }

    /** Runs the queued destinations serially on the main dispatcher so state snapshots stay ordered. */
    private fun launch(
        current: InviteRequest,
        snapshot: ProfileGroupInviteSnapshot,
    ) {
        snapshots.value = snapshot
        scope.launch(Dispatchers.Main) {
            val stillWanted = { owns(current) && state.value?.phase == ProfileGroupInvitePhase.Running }
            try {
                val pending = snapshot.groups.withIndex().filter { it.value.result == ProfileGroupInviteResult.Pending }
                for ((index, group) in pending) {
                    if (!stillWanted()) break
                    publishResult(index, ProfileGroupInviteResult.Adding)
                    val reply = current.invite(group.target, stillWanted)
                    if (owns(current)) {
                        val unanswered = reply == ProfileGroupInviteResult.Unanswered
                        val result = if (unanswered) ProfileGroupInviteResult.Waited else reply
                        // Stopping while a question is open cancels that destination too.
                        val cancelledQuestion = !stillWanted() && result == ProfileGroupInviteResult.Waited
                        if (unanswered && !cancelledQuestion && !current.staysInView()) {
                            current.unanswered += group.target
                        }
                        if (result.needsHiddenNotice()) {
                            current.attemptFailures += group.target
                            if (!current.staysInView()) {
                                current.hiddenFailures += group.target
                            }
                        }
                        publishResult(index, if (cancelledQuestion) ProfileGroupInviteResult.Cancelled else result)
                    }
                }
            } finally {
                settle(current)
            }
        }
    }

    /** Publishes one destination's updated result without dropping other destinations. */
    private fun publishResult(
        index: Int,
        result: ProfileGroupInviteResult,
    ) {
        val current = requireNotNull(state.value)
        val groups = current.groups.toMutableList()
        groups[index] = groups[index].copy(result = result)
        snapshots.value = current.copy(groups = groups)
    }

    /** Finalizes remaining incomplete destinations or clears state if ownership was lost. */
    private fun settle(request: InviteRequest) {
        if (this.request !== request) return
        if (!request.stillOwned()) {
            clear()
            return
        }
        val current = requireNotNull(state.value)
        val groups =
            current.groups.map { group ->
                if (group.result.isIncomplete()) {
                    group.copy(result = ProfileGroupInviteResult.Cancelled)
                } else {
                    group
                }
            }
        val cancelled = groups.any { it.result == ProfileGroupInviteResult.Cancelled }
        val phase = if (cancelled) ProfileGroupInvitePhase.Cancelled else ProfileGroupInvitePhase.Finished
        snapshots.value = current.copy(groups = groups, phase = phase)
        val failed =
            if (!request.staysInView()) {
                request.attemptFailures.toList()
            } else {
                request.hiddenFailures.toList()
            }
        if (failed.isNotEmpty()) request.reportHidden(failed)
    }

    /** Drops both the visible snapshot and its retained retry handler. */
    fun clear() {
        request = null
        snapshots.value = null
    }

    /** Drops [account]'s operation, leaving another account's in place. */
    fun clear(account: String) {
        if (state.value?.account == account) clear()
    }

    /** True only while [current] is still the latest request and its account and runtime still allow it. */
    private fun owns(current: InviteRequest): Boolean = request === current && current.stillOwned()

    private data class InviteRequest(
        val recipientIdHex: String,
        val stillOwned: () -> Boolean,
        val isShown: () -> Boolean,
        val staysInView: () -> Boolean,
        val reportHidden: (notAdded: List<ProfileGroupInviteTarget>) -> Unit,
        val invite: suspend (ProfileGroupInviteTarget, stillWanted: () -> Boolean) -> ProfileGroupInviteResult,
    ) {
        /** Destinations still waiting although the user never chose to wait, as their account was leaving view. */
        val unanswered = mutableListOf<ProfileGroupInviteTarget>()

        /** Destinations that failed or settled unconfirmed during the current attempt. */
        val attemptFailures = mutableListOf<ProfileGroupInviteTarget>()

        /** Destinations that failed or settled unconfirmed out of view during the current attempt. */
        val hiddenFailures = mutableListOf<ProfileGroupInviteTarget>()

        /** Names those destinations in a notice, as another account's operation replaces the strip that lists them. */
        fun reportUnanswered() {
            if (stillOwned() && unanswered.isNotEmpty()) reportHidden(unanswered.toList())
        }
    }
}

/**
 * Lowercase ids of the groups the running operation has yet to settle for [recipientIdHex]. A group leaves the set
 * once its own result is known, so a failed or skipped one can be chosen again.
 */
@MainThread
internal fun ProfileGroupInvites.groupsInviting(recipientIdHex: String): Set<String> {
    if (!runningRecipientIdHex.equals(recipientIdHex, ignoreCase = true)) return emptySet()
    return state.value
        ?.groups
        .orEmpty()
        .filter { it.result.isIncomplete() }
        .mapTo(mutableSetOf()) { it.target.groupIdHex.lowercase() }
}

/** True for destinations that have not yet reached a terminal outcome. */
private fun ProfileGroupInviteResult.isIncomplete(): Boolean =
    when (this) {
        ProfileGroupInviteResult.Pending, ProfileGroupInviteResult.Adding -> true
        else -> false
    }

/** True for destinations whose outcome failed or could not be confirmed by MDK. */
private fun ProfileGroupInviteResult.needsHiddenNotice(): Boolean =
    this is ProfileGroupInviteResult.Failed ||
        (this is ProfileGroupInviteResult.Accepted && acceptance == InviteAcceptance.UNCONFIRMED)
