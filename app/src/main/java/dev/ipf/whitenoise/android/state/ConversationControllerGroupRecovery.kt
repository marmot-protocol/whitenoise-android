package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.GroupCommitRefusedRelayFfi
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.HistoryNoticeFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Controller inputs the group recovery owner reads at call time. */
internal interface ConversationGroupRecoveryHost {
    val conversationAccountRef: String?
    val groupIdHex: String
    val runtimeGeneration: Int
    val conversationRuntimeGeneration: Int
    val controllerCleared: Boolean
    val timelineSessionLock: Any
    val freshGroupCreations: FreshGroupCreationRegistry
    val groupSync: GroupSyncStatus

    fun isAccountTeardownRequested(): Boolean

    /** Invalidates the details screen's advisory account-devices capability read. */
    fun advanceAccountDevicesGroupRevision()

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    suspend fun readGroupCommitRefusal(
        account: String,
        groupIdHex: String,
    ): List<GroupCommitRefusedRelayFfi>?

    fun publishGroupCommitRefusal(refused: List<GroupCommitRefusedRelayFfi>)

    fun recordMutationFailure(
        @StringRes title: Int,
        operationCode: String,
        throwable: Throwable,
    )

    fun presentConversationTransient(
        @StringRes titleRes: Int,
    )

    suspend fun reloadMembers()

    suspend fun reloadTimeline(account: String)
}

/**
 * One conversation's group recovery and convergence state: the engine's recovery evidence, whether MDK parked
 * convergence, and the single-flight actions that change them. The controller exposes the state read-only.
 */
@Suppress("TooManyFunctions") // ConversationController delegates each recovery entry point here.
internal class ConversationGroupRecovery(
    private val host: ConversationGroupRecoveryHost,
    private val groupRecoveryStatusReader: suspend (String, String) -> GroupRecoveryStatusFfi,
    private val groupConvergenceReader: suspend (String, String) -> GroupConvergenceState,
    private val groupConvergenceRetrier: suspend (String, String) -> Unit,
    private val historyNoticeDismisser: suspend (String, String) -> Boolean,
    private val historyNoticesReader: suspend (String) -> List<HistoryNoticeFfi>,
    private val runtimeEventStreamOpener: suspend () -> RuntimeEventStream,
) {
    /** Current engine-owned recovery evidence for this conversation. */
    var groupRecoveryStatus by mutableStateOf<GroupRecoveryStatusFfi?>(null)
        private set
    internal val groupRecoveryLifetime = StalenessGuard()

    /** Whether the latest recovery-status read failed while prior evidence stays inspectable. */
    var groupRecoveryReadFailed by mutableStateOf(false)
        private set

    /** Whether this group's first shown history notice says the account rejoined, so older messages may be missing. */
    var groupHistoryNoticeRejoined by mutableStateOf(false)
        private set

    /** Prevents duplicate accept/decline actions while MDK verifies the selected invitation. */
    var groupRecoveryMutationInFlight by mutableStateOf(false)
        private set

    /** The last answer MDK gave to whether it parked this chat's convergence, kept when a later read fails. */
    var groupConvergenceParked by mutableStateOf(false)
        private set

    /** Whether the user's explicit convergence retry is running. */
    var groupConvergenceRetrying by mutableStateOf(false)
        private set

    /** Why the latest convergence retry left the chat parked, as a localized message, or null. */
    @get:StringRes
    var groupConvergenceRetryFailure by mutableStateOf<Int?>(null)
        private set

    // The last request MDK did not accept, with the repair status it left, so any newer status replaces it.
    private var chatRepairFailure by mutableStateOf<Pair<ChatRepairNotice, SiblingChatRecoveryStatusFfi?>?>(null)
    private var chatRepairRequested by mutableStateOf(false)

    // Counts published statuses. A read or repair answer that another one overlapped may be older, so it is read again.
    @Volatile private var recoveryPublications = 0L

    /** The latest repair from another linked device, or why it could not start. Null when none was ever tried. */
    val chatRepairNotice: ChatRepairNotice?
        get() {
            // An earlier repair's result must not read as the answer to the request MDK has yet to take.
            if (chatRepairRequested) return chatRepairRequestedNotice
            val latest = groupRecoveryStatus?.siblingRecovery
            return chatRepairFailure?.takeIf { it.second == latest }?.first ?: latest?.repairNotice()
        }

    // Only the newest parked-flag read may publish, so a slow earlier read cannot overwrite a later answer.
    private val groupConvergenceReads = StalenessGuard()

    // One parked-flag read runs at a time, and requests made meanwhile fold into a single read after it.
    private val groupConvergenceReadGate = Mutex()
    private val groupConvergenceReadRequested = AtomicBoolean(false)

    /** Consecutive rereads scheduled because the group state or captured stall changed during the last read. */
    private var groupConvergenceStaleRereads = 0

    // Completes once the conversation's first open settles, so the parked read never waits ahead of it.
    private val groupConvergenceOpenSettled = CompletableDeferred<Unit>()

    /** Releases the parked read, which waits for the conversation's first open to settle. */
    fun markOpenSettled() {
        groupConvergenceOpenSettled.complete(Unit)
    }

    /** Makes every earlier recovery capture stale once an authoritative group state applies. */
    fun advanceLifetime() {
        groupRecoveryLifetime.advance()
    }

    /** Explicit retry for an advisory recovery-status read failure, which also re-reads the parked flag. */
    suspend fun retryGroupRecoveryStatus() {
        refreshGroupRecoveryStatus()
        requestGroupConvergenceRead()
    }

    /**
     * Re-reads the parked flag when the conversation returns to the foreground. MDK's event firehose skips events
     * when it lags, so a park or resume edge can be lost while the stream stays open; this keeps a dropped resume
     * from leaving a stale notice. It waits for the first open, which already reads the flag once.
     */
    suspend fun refreshGroupConvergenceOnStart() {
        if (groupConvergenceOpenSettled.isCompleted) requestGroupConvergenceRead()
    }

    /**
     * Asks MDK to resume this chat's parked convergence, then re-reads the parked flag to learn whether it worked.
     * While it runs the card shows progress and the other recovery actions wait. A chat that stays parked gets a
     * localized reason, never the engine's own text.
     */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure is mapped to a localized reason.
    suspend fun retryGroupConvergence() {
        if (groupRecoveryMutationInFlight || !groupConvergenceParked) return
        val accountRef = host.conversationAccountRef ?: return
        val groupIdHex = host.groupIdHex
        val runtimeGeneration = host.runtimeGeneration
        groupRecoveryMutationInFlight = true
        groupConvergenceRetrying = true
        groupConvergenceRetryFailure = null
        try {
            val failure =
                try {
                    groupConvergenceRetrier(accountRef, groupIdHex)
                    null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (throwable: Throwable) {
                    Log.w("DMConversation", releaseFailureMarker("GROUP_CONVERGENCE_RETRY", throwable))
                    throwable
                }
            val stillParked = readGroupConvergenceParkedAfterRetry()
            if (ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration)) {
                groupConvergenceRetryFailure = groupConvergenceRetryFailureMessage(failure, stillParked)
            }
        } finally {
            groupConvergenceRetrying = false
            groupRecoveryMutationInFlight = false
        }
    }

    /** Dismisses this group's shown notice ids, keeping the action busy until refresh completes. */
    suspend fun dismissGroupHistoryNotices() {
        val accountRef = host.conversationAccountRef
        val noticeIds = groupRecoveryStatus?.historyNoticeIds.orEmpty()
        if (groupRecoveryMutationInFlight || accountRef == null || noticeIds.isEmpty()) return
        val groupIdHex = host.groupIdHex
        val recoveryEpoch = groupRecoveryLifetime.capture()
        groupRecoveryMutationInFlight = true
        try {
            val firstFailure =
                dismissHistoryNoticeIds(noticeIds) { id ->
                    historyNoticeDismisser(accountRef, id)
                }
            var shouldRefresh = false
            groupRecoveryLifetime.runIfCurrent(recoveryEpoch) {
                shouldRefresh = ownsGroupRecoveryGroup(groupIdHex) && host.conversationAccountRef == accountRef
            }
            if (shouldRefresh) {
                refreshGroupRecoveryStatus()
                firstFailure?.let { failure ->
                    groupRecoveryLifetime.runIfCurrent(recoveryEpoch) {
                        if (ownsGroupRecoveryGroup(groupIdHex) && host.conversationAccountRef == accountRef) {
                            host.recordMutationFailure(
                                R.string.history_notice_dismiss_failed,
                                "GROUP_HISTORY_NOTICE_DISMISS",
                                failure,
                            )
                        }
                    }
                }
            }
        } finally {
            // Single-flight excludes another recovery mutation until this operation releases its slot.
            groupRecoveryMutationInFlight = false
        }
    }

    /**
     * Asks the account's other linked devices for a working copy of this chat. MDK runs the repair and its own
     * automatic attempts; this sends one request per tap, and later progress arrives with each group-state event.
     */
    suspend fun requestChatRepair() {
        val accountRef = host.conversationAccountRef
        if (groupRecoveryMutationInFlight || accountRef == null) return
        val groupIdHex = host.groupIdHex
        val runtimeGeneration = host.runtimeGeneration
        val recoveryEpoch = groupRecoveryLifetime.capture()
        val owns = { ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration) }
        val publications = recoveryPublications
        groupRecoveryMutationInFlight = true
        chatRepairRequested = true
        chatRepairFailure = null
        try {
            val result =
                runCatchingCancellable { host.marmotIo { requestSiblingChatResync(accountRef, groupIdHex) } }
            val published =
                result.getOrNull()?.let {
                    publishGroupRecoveryStatus(it, accountRef, runtimeGeneration, recoveryEpoch, publications)
                }
            // A failed request can still end an attempt, and any update meanwhile makes the answer stale.
            if (published != true && owns()) refreshGroupRecoveryStatus()
            result.exceptionOrNull()?.takeIf { owns() }?.let { failure ->
                Log.w("DMConversation", releaseFailureMarker("GROUP_CHAT_REPAIR", failure))
                chatRepairFailure = chatRepairRefusal(failure) to groupRecoveryStatus?.siblingRecovery
            }
        } finally {
            chatRepairRequested = false
            groupRecoveryMutationInFlight = false
        }
    }

    /** Accepts exactly the still-present invitation that the user confirmed. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation rejoin failure is recorded as a mutation failure.
    suspend fun confirmGroupRejoin(invitation: GroupRejoinInvitationFfi) {
        if (groupRecoveryMutationInFlight) return
        val accountRef = host.conversationAccountRef
        val current = groupRecoveryStatus?.matchingRejoinInvitation(invitation)
        if (accountRef == null || current == null) return
        val groupIdHex = host.groupIdHex
        val recoveryEpoch = groupRecoveryLifetime.capture()
        groupRecoveryMutationInFlight = true
        try {
            val status =
                host.marmotIo {
                    confirmGroupRejoin(accountRef, current.welcomeIdHex, current.localStateToken)
                }
            val rejoined = status.firstNoticeRejoined { historyNoticesReader(accountRef) }
            var published = false
            groupRecoveryLifetime.runIfCurrent(recoveryEpoch) {
                if (ownsGroupRecoveryGroup(groupIdHex) && status.groupIdHex == groupIdHex) {
                    recoveryPublications++
                    groupRecoveryStatus = status
                    groupHistoryNoticeRejoined = rejoined
                    groupRecoveryReadFailed = false
                    host.presentConversationTransient(R.string.group_rejoin_success)
                    published = true
                }
            }
            if (published) {
                runCatchingCancellable { host.reloadMembers() }
                runCatchingCancellable { host.reloadTimeline(accountRef) }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (throwable: Throwable) {
            refreshGroupRecoveryStatus()
            host.recordMutationFailure(R.string.group_rejoin_failed, "GROUP_REJOIN_CONFIRM", throwable)
        } finally {
            groupRecoveryMutationInFlight = false
        }
    }

    /** Declines exactly the still-present invitation selected by the user. */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation decline failure is recorded as a mutation failure.
    suspend fun declineGroupRejoin(invitation: GroupRejoinInvitationFfi) {
        if (groupRecoveryMutationInFlight) return
        val accountRef = host.conversationAccountRef
        val current = groupRecoveryStatus?.matchingRejoinInvitation(invitation)
        if (accountRef == null || current == null) return
        val groupIdHex = host.groupIdHex
        val recoveryEpoch = groupRecoveryLifetime.capture()
        groupRecoveryMutationInFlight = true
        try {
            host.marmotIo {
                declineGroupRejoin(accountRef, current.welcomeIdHex)
            }
            groupRecoveryLifetime.runIfCurrent(recoveryEpoch) {
                if (ownsGroupRecoveryGroup(groupIdHex)) {
                    // Only the declined invitation leaves. The notice ids, and with them the rejoin wording, stay
                    // as they are until the refresh below rereads both.
                    groupRecoveryStatus =
                        groupRecoveryStatus?.copy(
                            rejoinInvitations =
                                groupRecoveryStatus?.rejoinInvitations.orEmpty().filterNot {
                                    it.welcomeIdHex == current.welcomeIdHex
                                },
                        )
                }
            }
            refreshGroupRecoveryStatus()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (throwable: Throwable) {
            refreshGroupRecoveryStatus()
            host.recordMutationFailure(R.string.group_rejoin_decline_failed, "GROUP_REJOIN_DECLINE", throwable)
        } finally {
            groupRecoveryMutationInFlight = false
        }
    }

    /**
     * Re-reads group recovery after each authoritative group-state edge. The parked flag is read separately, by the
     * raw-event loop, so this open-path read stays a single account-worker command.
     */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure is classified for presentation.
    suspend fun refreshGroupRecoveryStatus() {
        val accountRef = host.conversationAccountRef ?: return
        val groupIdHex = host.groupIdHex
        val runtimeGeneration = host.runtimeGeneration
        val recoveryEpoch = groupRecoveryLifetime.capture()
        val publications = recoveryPublications
        val status =
            try {
                retryTransientGroupRecoveryRead { groupRecoveryStatusReader(accountRef, groupIdHex) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                // An advisory read that has never succeeded for a group this account just created
                // is not evidence of anything; see groupRecoveryReadFailureIsPresentable.
                val presentable =
                    groupRecoveryReadFailureIsPresentable(
                        lastConfirmedStatus = groupRecoveryStatus,
                        freshlyCreated = isFreshlyCreatedGroup(groupIdHex),
                        failure = failure,
                    )
                groupRecoveryLifetime.runIfCurrent(recoveryEpoch) {
                    val newest = publications == recoveryPublications
                    if (newest && ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration)) {
                        groupRecoveryReadFailed = presentable
                    }
                }
                return
            }
        val shown = publishGroupRecoveryStatus(status, accountRef, runtimeGeneration, recoveryEpoch, publications)
        val overlapped = !shown && publications != recoveryPublications
        if (overlapped && ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration)) refreshGroupRecoveryStatus()
    }

    /**
     * Shows [status] while its account, group, runtime and [recoveryEpoch] still apply and no other status was
     * published since [publications] was read. Returns whether it did.
     */
    private suspend fun publishGroupRecoveryStatus(
        status: GroupRecoveryStatusFfi,
        accountRef: String,
        runtimeGeneration: Int,
        recoveryEpoch: Long,
        publications: Long,
    ): Boolean {
        val rejoined = status.firstNoticeRejoined { historyNoticesReader(accountRef) }
        var published = false
        groupRecoveryLifetime.runIfCurrent(recoveryEpoch) {
            val newest = publications == recoveryPublications
            if (newest && ownsGroupRecoveryRead(accountRef, status.groupIdHex, runtimeGeneration)) {
                recoveryPublications++
                groupRecoveryStatus = status
                groupHistoryNoticeRejoined = rejoined
                groupRecoveryReadFailed = false
                host.freshGroupCreations.settle(accountRef, status.groupIdHex, runtimeGeneration)
                published = true
            }
        }
        return published
    }

    /** Whether this conversation is the group whose creation was opened most recently. */
    private fun isFreshlyCreatedGroup(groupIdHex: String): Boolean =
        host.freshGroupCreations.isFresh(host.conversationAccountRef, groupIdHex, host.runtimeGeneration)

    /**
     * Reads the parked flag now, or, when a read is already running, makes that reader read once more after it
     * finishes. A burst of events therefore costs at most one read in flight and one after it.
     */
    @VisibleForTesting
    suspend fun requestGroupConvergenceRead() {
        groupConvergenceReadRequested.set(true)
        while (groupConvergenceReadRequested.get() && groupConvergenceReadGate.tryLock()) {
            try {
                while (groupConvergenceReadRequested.getAndSet(false)) refreshGroupConvergenceParked()
            } finally {
                groupConvergenceReadGate.unlock()
            }
        }
    }

    /**
     * Reads the parked flag for Retry through the same gate as event reads, so a reread that a stale answer asks for
     * still runs. Returns the newest published answer, or null when none was published.
     */
    suspend fun readGroupConvergenceParkedAfterRetry(): Boolean? {
        val answer =
            groupConvergenceReadGate.withLock {
                var latest = refreshGroupConvergenceParked()
                while (groupConvergenceReadRequested.getAndSet(false)) {
                    refreshGroupConvergenceParked()?.let { latest = it }
                }
                latest
            }
        // A request made just as the gate was released still gets its read.
        if (groupConvergenceReadRequested.get()) requestGroupConvergenceRead()
        return answer
    }

    /**
     * Publishes whether MDK parked convergence and reconciles the captured stall with the same read's epoch.
     * Returns the published parked flag, or null when the read failed or lost ownership. A failed read keeps the
     * last known answer.
     */
    private suspend fun refreshGroupConvergenceParked(): Boolean? {
        val accountRef = host.conversationAccountRef ?: return null
        val groupIdHex = host.groupIdHex
        val runtimeGeneration = host.conversationRuntimeGeneration
        if (!ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration)) return null
        val recoveryEpoch = groupRecoveryLifetime.capture()
        val readEpoch = groupConvergenceReads.advance()
        val sync = host.groupSync
        val progressRead = sync.captureGroupProgressRead(accountRef, groupIdHex, runtimeGeneration)
        // A relay's lasting refusal of a confirmed change is read beside the flag, each keeping its own last answer.
        val refused = host.readGroupCommitRefusal(accountRef, groupIdHex)
        // Any non-cancellation native failure keeps the last known answer.
        val convergence = runCatchingCancellable { groupConvergenceReader(accountRef, groupIdHex) }.getOrNull()
        var published = false
        var rereadProgress = false
        groupRecoveryLifetime.runIfCurrent(recoveryEpoch) {
            if (
                groupConvergenceReads.isCurrent(readEpoch) &&
                ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration)
            ) {
                refused?.let(host::publishGroupCommitRefusal)
                if (convergence != null) {
                    groupConvergenceParked = convergence.parked
                    if (!convergence.parked) groupConvergenceRetryFailure = null
                    rereadProgress = sync.confirmGroupProgress(progressRead, convergence.epoch)
                    published = true
                }
            }
        }
        if (convergence == null) return null
        // A state edge can make the answer stale, or a queued escalation can give it a different stall to confirm.
        // Use the same bounded rereads for both. The next event or foreground return can try again.
        if (published && !rereadProgress) {
            groupConvergenceStaleRereads = 0
        } else if (
            groupConvergenceStaleRereads < MAX_GROUP_CONVERGENCE_STALE_REREADS &&
            groupConvergenceReads.isCurrent(readEpoch) &&
            ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration)
        ) {
            groupConvergenceStaleRereads++
            groupConvergenceReadRequested.set(true)
        }
        return if (published) convergence.parked else null
    }

    /**
     * Reads the parked flag on entry and on each raw group-state event for this chat, which MDK fires whenever the
     * group's state changes, parks and resumes included. It starts only after the first open settles, so the open
     * path never waits on this account-worker read. Every successful open, the first included, reads it and the
     * recovery status once, since an edge may pass before the stream exists. A stream that ends or fails is destroyed
     * and reopened after a pause.
     */
    @VisibleForTesting
    suspend fun runGroupConvergenceEventLoop(
        account: String,
        awaitOpen: suspend () -> Unit = { groupConvergenceOpenSettled.await() },
        retryMillis: Long = GROUP_CONVERGENCE_EVENT_RETRY_MILLIS,
    ) {
        val groupId = host.groupIdHex
        val runtime = host.conversationRuntimeGeneration

        fun ownsStream() = ownsGroupRecoveryRead(account, groupId, runtime)

        // Retirement and publication share the session lock, including a native read that completes after teardown.
        fun invalidateEligibility(): Boolean =
            synchronized(host.timelineSessionLock) {
                val owned = ownsStream()
                if (owned) host.advanceAccountDevicesGroupRevision()
                owned
            }

        awaitOpen()
        while (currentCoroutineContext().isActive && ownsStream()) {
            val stream = runCatchingCancellable { runtimeEventStreamOpener() }.getOrNull()
            if (stream != null) {
                try {
                    if (!invalidateEligibility()) return
                    requestGroupConvergenceRead()
                    refreshGroupRecoveryStatus()
                    runCatchingCancellable {
                        watchGroupConvergenceEvents(stream, account, groupId, ::ownsStream, ::invalidateEligibility)
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { stream.destroy() } }
                }
            }
            if (ownsStream()) delay(retryMillis)
        }
    }

    /**
     * Reads the epoch again for each stall recorded for this chat. A rejoin or rollback retires what earlier reads
     * confirmed, so a stall the chat has already passed would otherwise stay until the next group update.
     */
    @VisibleForTesting
    suspend fun recheckRecordedStalls(
        account: String,
        awaitOpen: suspend () -> Unit = { groupConvergenceOpenSettled.await() },
    ) {
        awaitOpen()
        host.groupSync.recordedStalls(account, host.groupIdHex).collect { requestGroupConvergenceRead() }
    }

    /** Checks ownership again after each native read before applying any group capability change. */
    private suspend fun watchGroupConvergenceEvents(
        stream: RuntimeEventStream,
        account: String,
        groupId: String,
        ownsStream: () -> Boolean,
        invalidateEligibility: () -> Boolean,
    ) {
        while (currentCoroutineContext().isActive && ownsStream()) {
            val event = stream.next() ?: return
            val groupUpdated = event.isGroupStateUpdateFor(account, groupId)
            if (groupUpdated ||
                event.isAccountDevicesEpochChange(account, groupId) ||
                event.isGroupPendingCommitChange(account, groupId)
            ) {
                if (!invalidateEligibility()) return
                if (groupUpdated) {
                    requestGroupConvergenceRead()
                    // The group-state subscription skips edges that leave the group record as it was, repairs included.
                    refreshGroupRecoveryStatus()
                }
            }
        }
    }

    /** Whether this controller still owns UI publication for the captured group. */
    @Suppress("MaxLineLength") // One expression keeps the ownership check readable as a single predicate.
    fun ownsGroupRecoveryGroup(groupIdHex: String): Boolean = !host.controllerCleared && !host.isAccountTeardownRequested() && host.groupIdHex == groupIdHex

    /** Whether the captured account, group, and runtime still own recovery-read publication. */
    fun ownsGroupRecoveryRead(
        accountRef: String,
        groupIdHex: String,
        runtimeGeneration: Int,
    ): Boolean =
        host.conversationAccountRef == accountRef &&
            host.runtimeGeneration == runtimeGeneration &&
            ownsGroupRecoveryGroup(groupIdHex)
}
