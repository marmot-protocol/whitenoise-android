package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.HistoryNoticeFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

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

    private val chatRepair = ChatRepairRequest()

    /** Linked-device repair progress or failure. Pending offers are exposed through [pendingSiblingRepairOffer]. */
    val chatRepairNotice: ChatRepairNotice?
        get() = chatRepair.notice(groupRecoveryStatus)

    // Held from before each native call that returns or changes the status until its answer is published, so a call
    // that starts later always has the newer answer. Nothing that opens the chat or sends a message waits for it.
    private val recoveryLock = Mutex()

    // Status reads begun, and the last one that ended, so a refresh that waited can use a read that began after it.
    @Volatile private var recoveryReadsBegun = 0L
    private var recoveryReadEnded = 0L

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
        val noticeIds = groupRecoveryStatus?.historyNoticeIds.orEmpty()
        if (groupRecoveryMutationInFlight || noticeIds.isEmpty()) return
        groupRecoveryMutationInFlight = true
        try {
            recoveryLock.withLock {
                val call = captureRecoveryCall() ?: return
                val firstFailure = dismissHistoryNoticeIds(noticeIds) { historyNoticeDismisser(call.accountRef, it) }
                readGroupRecoveryStatus(call)
                firstFailure?.let { failure ->
                    publishRecovery(call) {
                        host.recordMutationFailure(
                            R.string.history_notice_dismiss_failed,
                            "GROUP_HISTORY_NOTICE_DISMISS",
                            failure,
                        )
                    }
                }
            }
        } finally {
            groupRecoveryMutationInFlight = false
        }
    }

    /**
     * Asks the account's other linked devices for a working copy of this chat. MDK runs the repair and its own
     * automatic attempts; this sends one request per tap, and later progress arrives with each group-state event. The
     * request can wait for a read, so it is sent only if the chat is [stillOffered] a repair by then.
     */
    suspend fun requestChatRepair(stillOffered: () -> Boolean = { true }) {
        if (groupRecoveryMutationInFlight) return
        groupRecoveryMutationInFlight = true
        chatRepair.confirmed()
        try {
            recoveryLock.withLock {
                val call = captureRecoveryCall() ?: return
                // MDK can start or finish finding a copy on its own while the user confirms or this call waits.
                if (!stillOffered() || groupRecoveryStatus?.siblingRecovery?.isActive == true) return
                chatRepair.sent()
                runCatchingCancellable { host.marmotIo { requestSiblingChatResync(call.accountRef, call.groupIdHex) } }
                    .onSuccess { publishGroupRecoveryStatus(call, it) }
                    .onFailure { failure ->
                        // A failed request can still end an attempt, so the refusal stands beside the status it left.
                        val read = readGroupRecoveryStatus(call)
                        if (ownsRecovery(call)) {
                            Log.w("DMConversation", releaseFailureMarker("GROUP_CHAT_REPAIR", failure))
                            chatRepair.refused(failure, groupRecoveryStatus?.siblingRecovery, read)
                        }
                    }
            }
            // A group update can make the answer stale without reading the status itself, so it is read here.
            if (chatRepair.needsStatus) refreshGroupRecoveryStatus()
        } finally {
            chatRepair.ended()
            groupRecoveryMutationInFlight = false
        }
    }

    /** SDK decisions are group-scoped. See [MDK #5440](https://github.com/marmot-protocol/mdk/issues/5440). */
    suspend fun answerChatRepairOffer(
        offer: SiblingChatRecoveryStatusFfi,
        confirm: Boolean,
    ) {
        if (groupRecoveryMutationInFlight) return
        val call = captureRecoveryCall() ?: return

        /** Checks the original offer against the current conversation and recovery lifetime. */
        fun ownsOffer() =
            groupRecoveryLifetime.isCurrent(call.epoch) &&
                ownsRecovery(call) &&
                groupRecoveryStatus.pendingSiblingRepairOffer == offer
        groupRecoveryMutationInFlight = true
        try {
            recoveryLock.withLock {
                if (!ownsOffer() || !readGroupRecoveryStatus(call)) return
                chatRepair.decisionStarted()
                runCatchingCancellable {
                    host.marmotIo {
                        if (!ownsOffer()) return@marmotIo null
                        if (confirm) {
                            confirmSiblingChatResync(call.accountRef, call.groupIdHex)
                        } else {
                            cancelSiblingChatResync(call.accountRef, call.groupIdHex)
                        }
                    }
                }.onSuccess { status ->
                    if (status != null && !publishGroupRecoveryStatus(call, status)) readGroupRecoveryStatus(call)
                }.onFailure { failure ->
                    readGroupRecoveryStatus(call)
                    if (ownsRecovery(call)) {
                        Log.w("DMConversation", releaseFailureMarker("CHAT_REPAIR_OFFER", failure))
                        chatRepair.decisionRefused(groupRecoveryStatus?.siblingRecovery)
                    }
                }
            }
        } finally {
            groupRecoveryMutationInFlight = false
        }
    }

    /** Accepts exactly the still-present invitation that the user confirmed. */
    suspend fun confirmGroupRejoin(invitation: GroupRejoinInvitationFfi) {
        if (groupRecoveryMutationInFlight) return
        groupRecoveryMutationInFlight = true
        try {
            val rejoinedAccount =
                recoveryLock.withLock {
                    val call = captureRecoveryCall() ?: return
                    val current = groupRecoveryStatus?.matchingRejoinInvitation(invitation) ?: return
                    runCatchingCancellable {
                        host.marmotIo {
                            confirmGroupRejoin(call.accountRef, current.welcomeIdHex, current.localStateToken)
                        }
                    }.onFailure { failure ->
                        readGroupRecoveryStatus(call)
                        host.recordMutationFailure(R.string.group_rejoin_failed, "GROUP_REJOIN_CONFIRM", failure)
                    }.getOrNull()
                        ?.takeIf { publishGroupRecoveryStatus(call, it) }
                        ?.let { call.accountRef }
                }
            if (rejoinedAccount != null) {
                host.presentConversationTransient(R.string.group_rejoin_success)
                runCatchingCancellable { host.reloadMembers() }
                runCatchingCancellable { host.reloadTimeline(rejoinedAccount) }
            }
        } finally {
            groupRecoveryMutationInFlight = false
        }
    }

    /** Declines exactly the still-present invitation selected by the user. */
    suspend fun declineGroupRejoin(invitation: GroupRejoinInvitationFfi) {
        if (groupRecoveryMutationInFlight) return
        groupRecoveryMutationInFlight = true
        try {
            recoveryLock.withLock {
                val call = captureRecoveryCall() ?: return
                val declined = groupRecoveryStatus?.matchingRejoinInvitation(invitation)?.welcomeIdHex ?: return
                val result = runCatchingCancellable { host.marmotIo { declineGroupRejoin(call.accountRef, declined) } }
                if (result.isSuccess) {
                    publishRecovery(call) {
                        // Only the declined invitation leaves. The notice ids, and with them the rejoin wording, stay
                        // as they are until the read below replaces both.
                        groupRecoveryStatus = groupRecoveryStatus?.withoutInvitation(declined)
                    }
                }
                readGroupRecoveryStatus(call)
                result.exceptionOrNull()?.let {
                    host.recordMutationFailure(R.string.group_rejoin_decline_failed, "GROUP_REJOIN_DECLINE", it)
                }
            }
        } finally {
            groupRecoveryMutationInFlight = false
        }
    }

    /**
     * Re-reads group recovery after each group-state edge. The raw-event loop reads the parked flag, so this open-path
     * read stays a single account-worker command. Refreshes that wait together share one read, and one that arrives
     * during a read gets another, since its edge may be newer. The lock is free between a transient failure's attempts.
     */
    @Suppress("TooGenericExceptionCaught") // Every non-cancellation native failure is classified for presentation.
    suspend fun refreshGroupRecoveryStatus() =
        chatRepair.checking {
            val call = captureRecoveryCall() ?: return@checking
            val begunBefore = recoveryReadsBegun
            try {
                retryTransientGroupRecoveryRead {
                    recoveryLock.withLock {
                        if (recoveryReadEnded <= begunBefore) readGroupRecoveryStatus(call, throwTransient = true)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                recoveryLock.withLock { if (recoveryReadEnded <= begunBefore) publishReadFailure(call, failure) }
            }
        }

    /**
     * Reads and publishes the status for a [caller] that still applies and holds [recoveryLock]. With [throwTransient]
     * a failure that is worth another attempt is thrown and not shown. Returns whether a status was published.
     */
    private suspend fun readGroupRecoveryStatus(
        caller: GroupRecoveryCall,
        throwTransient: Boolean = false,
    ): Boolean {
        val call = captureRecoveryCall()?.takeIf { ownsRecovery(caller) } ?: return false
        val read = ++recoveryReadsBegun
        val result = runCatchingCancellable { groupRecoveryStatusReader(call.accountRef, call.groupIdHex) }
        result.exceptionOrNull()?.let { failure ->
            if (throwTransient && isTransientRuntimeWorkerError(failure)) throw failure
            publishReadFailure(call, failure)
        }
        val published = result.getOrNull()?.let { publishGroupRecoveryStatus(call, it) } == true
        if (!published) chatRepair.missed()
        recoveryReadEnded = read
        return published
    }

    /** Shows a failed read, unless [groupRecoveryReadFailureIsPresentable] says it is evidence of nothing. */
    private fun publishReadFailure(
        call: GroupRecoveryCall,
        failure: Throwable,
    ) {
        chatRepair.missed()
        val fresh = host.freshGroupCreations.isFresh(call.accountRef, call.groupIdHex, call.runtimeGeneration)
        publishRecovery(call) {
            groupRecoveryReadFailed = groupRecoveryReadFailureIsPresentable(groupRecoveryStatus, fresh, failure)
        }
    }

    /** Shows the [status] that [call] returned, unless it went stale. Returns whether it did. */
    private suspend fun publishGroupRecoveryStatus(
        call: GroupRecoveryCall,
        status: GroupRecoveryStatusFfi,
    ): Boolean {
        if (status.groupIdHex != call.groupIdHex) return false
        val rejoined = status.firstNoticeRejoined { historyNoticesReader(call.accountRef) }
        return publishRecovery(call) {
            groupRecoveryStatus = status
            groupHistoryNoticeRejoined = rejoined
            groupRecoveryReadFailed = false
            chatRepair.answered(status.siblingRecovery)
            host.freshGroupCreations.settle(call.accountRef, call.groupIdHex, call.runtimeGeneration)
        }
    }

    /** Snapshots the account, group, runtime generation and group lifetime before a call. Null when it may not run. */
    private fun captureRecoveryCall(): GroupRecoveryCall? {
        val account = host.conversationAccountRef ?: return null
        val runtime = host.conversationRuntimeGeneration
        val call = GroupRecoveryCall(account, host.groupIdHex, runtime, groupRecoveryLifetime.capture())
        return call.takeIf(::ownsRecovery)
    }

    /** Whether the account, group and runtime of [call] are still the ones shown, checked again before publication. */
    @Suppress("MaxLineLength") // One call reads best as a single predicate.
    private fun ownsRecovery(call: GroupRecoveryCall): Boolean = with(call) { ownsGroupRecoveryRead(accountRef, groupIdHex, runtimeGeneration) }

    /** Runs [publication] while the account, group, runtime and group state of [call] still apply. */
    private fun publishRecovery(
        call: GroupRecoveryCall,
        publication: () -> Unit,
    ): Boolean {
        var published = false
        groupRecoveryLifetime.runIfCurrent(call.epoch) {
            if (ownsRecovery(call)) {
                publication()
                published = true
            }
        }
        return published
    }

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
     * path never waits on this account-worker read. Every successful open reads it and the recovery status once, since
     * an edge may pass before the stream exists. A stream that ends or fails is destroyed and reopened after a pause.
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
        coroutineScope {
            while (isActive && ownsStream()) {
                val stream = runCatchingCancellable { runtimeEventStreamOpener() }.getOrNull()
                if (stream != null) {
                    try {
                        if (!invalidateEligibility()) break
                        requestGroupConvergenceRead()
                        launch { refreshGroupRecoveryStatus() }
                        runCatchingCancellable {
                            watchGroupConvergenceEvents(stream, account, groupId, ::ownsStream, ::invalidateEligibility)
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { runCatching { stream.destroy() } }
                    }
                }
                if (ownsStream()) delay(retryMillis)
            }
            coroutineContext.cancelChildren()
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
    private suspend fun CoroutineScope.watchGroupConvergenceEvents(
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
                    // The read may wait for a running repair request, which must not hold up the next event.
                    launch { refreshGroupRecoveryStatus() }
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
