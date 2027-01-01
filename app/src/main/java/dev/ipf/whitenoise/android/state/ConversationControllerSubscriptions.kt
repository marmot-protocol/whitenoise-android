@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.ui.conversation.agent.openAgents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Updates host-started state for the open conversation and wakes/pauses background sweep and convergence loops. */
internal fun ConversationController.updateConversationHostStarted(started: Boolean) {
    val current = conversationHostStarted.value
    if (controllerCleared || current.started == started) return
    val nextGeneration = if (started) current.startGeneration + 1L else current.startGeneration
    conversationHostStarted.value = ConversationHostStartState(started = started, startGeneration = nextGeneration)
    signalForegroundSweepScheduleChanged()
}

/** Presents startup outcomes while the timeline session owns admission and finalization. */
internal suspend fun ConversationController.runStart(account: String) {
    isLoading = true
    terminalConversationUnavailable = false
    subscriptionError = null
    pageError = null
    terminalLoadFailure = false
    try {
        timelineSession.runReadScope {
            // Undispatched, so the first composition already knows whether its composer waits for the chat's agents.
            val agentsJob = launch(start = CoroutineStart.UNDISPATCHED) { openAgents() }
            // Global relay catch-up is owned by the chat-list/foreground
            // lifecycle. The timeline and group handles below subscribe to
            // local projections, so opening them does not need another
            // account-worker sync; reactions render their optimistic overlay
            // before any authoritative commit waits for that worker.
            // Local NIP-40 enforcement (#333) + secure delete (#334): on open
            // and then at the next loaded row's expiry boundary, securely wipe
            // plaintext past the retention window via the engine and re-publish
            // so rows leave the open timeline while the user is still watching.
            // The timer is lifecycle-bound to this conversation and is
            // rescheduled by timeline/group-state publishes; when there is no
            // loaded row near expiry it falls back to the old slow cadence.
            val foregroundSweepJob = launch { runForegroundDisappearingMessageSweep(account) }
            val seedThumbnailWarmJob =
                launch(start = CoroutineStart.UNDISPATCHED) { warmInitialSeedDisplayThumbnails(account) }
            val convergenceEventsJob =
                launch {
                    var resumedFromStop = false
                    conversationHostStarted.collectLatest { hostState ->
                        if (hostState.started) {
                            if (resumedFromStop) groupRecovery.requestGroupConvergenceRead()
                            // Scoped to this foreground period, so both stop when the conversation does.
                            coroutineScope {
                                launch { groupRecovery.recheckRecordedStalls(account) }
                                groupRecovery.runGroupConvergenceEventLoop(account)
                            }
                        } else {
                            resumedFromStop = true
                        }
                    }
                }
            try {
                runConversationSubscriptionLoop(account)
            } finally {
                // A terminal initial-open failure returns normally from
                // the subscription loop. Stop its infinite sibling so
                // runStart can finish and release its lifecycle state.
                agentsJob.cancel()
                foregroundSweepJob.cancel()
                seedThumbnailWarmJob.cancel()
                convergenceEventsJob.cancel()
                timelineSession.cancelReadStateInitialization()
            }
        }
    } catch (cancel: CancellationException) {
        // Expected when the conversation screen leaves the composition.
        // Re-throw so cancellation propagates and we don't log it as an
        // error.
        throw cancel
    } catch (throwable: Throwable) {
        windowPresentationTiming.fail()
        if (throwable.isUseAfterEviction()) {
            markEvictedConversationUnavailable(account)
            pageError = null
            return
        }
        discardInitialTimelineSeedForFailure(preserveOptimisticMessages = true)
        isLoading = false
        subscriptionError = privacySafeErrorPresentation("CONVERSATION_LOAD", throwable)
        terminalLoadFailure = true
    }
}

private fun ConversationController.discardInitialTimelineSeedForFailure(preserveOptimisticMessages: Boolean) {
    if (!shouldDiscardInitialTimelineSeedForFailure(hasPublishedAuthoritativeTimeline)) return
    // A failure resolves the first presentation, so a page held for its cards must not stay hidden.
    isHoldingInitialPageForEventCards = false
    initialTimelineSeedActive = false
    if (preserveOptimisticMessages) {
        publishTimelineFromIndexes()
    } else {
        // Use-after-eviction means this account no longer owns the group.
        // Do not keep any plaintext row visible under an unavailable owner.
        publishTimelineSnapshot(
            nextTimeline = emptyList(),
            mayContainHiddenRows = false,
            mayHaveRetentionExpiries = false,
            mayContainAgentItems = false,
            mayContainAgentSettlements = false,
            mayContainEmojiSources = false,
        )
    }
    // Failure is an authoritative resolution of the initial presentation:
    // there is no page left to await. Let the route reconcile/reveal the
    // retained optimistic rows or switch to its terminal-unavailable surface.
    hasPublishedAuthoritativeTimeline = true
    hasPreparedInitialPresentation = true
}

/** Publishes an empty first page, which names no card, so any earlier card hold ends with it. */
private fun ConversationController.publishAuthoritativeEmptyInitialTimeline() {
    isHoldingInitialPageForEventCards = false
    hasPublishedAuthoritativeTimeline = true
    hasPreparedInitialPresentation = true
    initialTimelineSeedActive = false
    publishTimelineFromIndexes()
    windowPresentationTiming.timelinePublished()
}

internal fun ConversationController.isAccountTeardownRequested(): Boolean = timelineSession.accountTeardownRequested

/**
 * Applies the opening snapshot as the first authoritative page. Every subscription open, including reconnects
 * with a retained window, consumes its bounded one-shot snapshot before waiting for live updates.
 */
internal suspend fun ConversationController.publishInitialTimelineSnapshot(
    account: String,
    opening: InitialTimelineSnapshot,
) {
    val snapshot = opening.page
    val timelineStream = opening.handle
    awaitStoredStills(snapshot)
    windowPresentationTiming.begin(
        receivedAtElapsedMs = SystemClock.elapsedRealtime(),
        ticket = appState.productObservationTicket(),
    )
    val recoveryGeneration =
        appState.recoveryDiagnostics.recordTimelineSubscriptionReceived(
            count = snapshot?.messages?.size ?: 0,
        )
    if (snapshot == null) {
        if (timelineRecords.isEmpty()) publishAuthoritativeEmptyInitialTimeline()
        publishRecoveryTimelineProjection(recoveryGeneration)
    } else {
        hasLoadedOlderPages = false
        protectedTimelineMessageIds.clear()
        // A reconnect's snapshot reads its cards first; a first page has its own hold.
        val warmedSnapshot = warmLaterPageEventCards(snapshot)
        appState.measureHostPerformance(HostPerformanceOperationFfi.TIMELINE_APPLY) {
            applyTimelinePage(
                warmedSnapshot,
                replaceWindow = true,
                updatePagination = true,
            )
        }
        reconcileInitialReadState(account, timelineStream)
        publishRecoveryTimelineProjection(recoveryGeneration)
        publishReadyTimelineSubscription(timelineStream, reconcileReadState = false)
    }
}

/**
 * Reconciles MDK read-state initialization for an opened timeline subscription without blocking initial publication.
 *
 * Reads the current handle's installed window frame (never a retained frame from an earlier handle). When that frame
 * already reports initialized read state, seeds [ConversationController.visitStartRead] directly and skips the
 * redundant `initializeChatReadState` RW transaction. Otherwise launches [initializeReadState] asynchronously inside
 * the active read scope so subscription readiness and loading settlement never block behind SQLite write contention.
 */
internal fun ConversationController.reconcileInitialReadState(
    account: String,
    timelineStream: ConversationTimelineSubscriptionHandle,
) {
    val stillCurrent =
        synchronized(liveSubscriptionLock) {
            !accountTeardownRequested && timelineSubscription === timelineStream
        }
    if (!stillCurrent) return
    val readState = timelineStream.latestWindowFrame()?.readState
    if (readState?.initialized == true) {
        captureVisitStartRead(VisitStartRead.of(readState))
    } else {
        timelineSession.launchReadStateInitialization { initializeReadState(account) }
    }
}

/** Reconciles read state for a live-only first window or captures an initialized live frame on [handle]. */
internal fun ConversationController.reconcileReadySubscriptionReadState(
    handle: ConversationTimelineSubscriptionHandle,
    newlyReady: Boolean,
) {
    if (newlyReady) {
        conversationAccountRef?.let { reconcileInitialReadState(it, handle) }
    } else {
        handle.latestWindowFrame()?.readState?.takeIf { it.initialized }?.let {
            captureVisitStartRead(VisitStartRead.of(it))
        }
    }
}

/** Opens this conversation's live window. A group name saved before now is part of what it reads. */
private suspend fun ConversationController.openLiveTimeline(account: String): ConversationTimelineSubscriptionHandle {
    window.savedNameAtOpen = savedGroupName
    return liveSubscriptions.openTimeline(account, group.groupIdHex, ConversationTimelinePageLimit)
}

/** Fills a sparse initial transcript before first publication. */
private suspend fun ConversationController.selectInitialTimelineSnapshot(
    account: String,
    openedTimeline: ConversationTimelineSubscriptionHandle,
): InitialTimelineSnapshot {
    val initial = InitialTimelineSnapshot(openedTimeline, timelineSession.snapshot(openedTimeline))
    if (hasPublishedAuthoritativeTimeline) return initial
    return timelineSession.widenInitialTimeline(initial) {
        liveSubscriptions.openTimeline(account, group.groupIdHex, CONVERSATION_WINDOW_MAX_ROWS)
    }
}

/** Publishes a captured recovery generation only after timeline state changed. */
internal fun ConversationController.publishRecoveryTimelineProjection(generation: Long?) {
    if (
        generation != null &&
        appState.recoveryDiagnostics.recordTimelineProjectionPublished(generation, timeline.size)
    ) {
        recoveryProjectionGeneration = generation
    }
}

/**
 * Retry loop for the timeline + group-state live subscriptions. Extracted
 * from [start] so R8 can compile the smaller suspend entrypoint (the
 * monolithic method hit an invalid stack-map-table bug in release builds).
 */
private suspend fun ConversationController.runConversationSubscriptionLoop(account: String) {
    timelineSession.runReconnectLoop { runConversationSubscriptionIteration(account) }
}

/**
 * One connect/reconnect attempt. Returns whether the caller should exit
 * until explicit retry (account evicted or a native open timed out) and
 * whether the subscriptions connected successfully (so the retry backoff
 * can reset).
 */
private suspend fun ConversationController.runConversationSubscriptionIteration(account: String): Pair<Boolean, Boolean> {
    val timelineOpen = appState.beginHostPerformance(HostPerformanceOperationFfi.TIMELINE_OPEN)
    val groupSubscriptionHolder = GroupSubscriptionHolder()
    var timelineStream: ConversationTimelineSubscriptionHandle? = null
    // A notification-routed group hides its transcript until the roster lands (#586).
    val rosterPrefetch = conversationScope?.prefetchGroupRoster(group.groupIdHex, account, groupRosterReader)
    try {
        var connected = false
        var terminalReturn: Pair<Boolean, Boolean>? = null
        coroutineScope {
            // Start opening group state and reading its initial snapshot concurrently with the
            // timeline stream open so metadata settles immediately after the first page lands.
            // Errors stay deferred to the group branch so timeline open/publish semantics remain unchanged.
            val initialGroupDeferred =
                async { runCatchingCancellable { openInitialGroupState(account, groupSubscriptionHolder) } }
            val openedTimeline =
                timelineSession.openTimeline { openLiveTimeline(account) }
            if (openedTimeline == null) {
                initialGroupDeferred.cancel()
                terminalReturn = true to false
                return@coroutineScope
            }
            timelineStream = openedTimeline
            val opening = selectInitialTimelineSnapshot(account, openedTimeline)
            timelineStream = opening.handle
            if (accountTeardownRequested || controllerCleared) {
                initialGroupDeferred.cancel()
                terminalReturn = true to false
                return@coroutineScope
            }
            publishInitialTimelineSnapshot(account, opening)
            timelineOpen.success()
            // Don't blanket-mark the absolute newest as read here — the UI
            // layer now drives mark-read as the user scrolls so partial-read
            // sessions retain accurate unread counts on the chat list.

            val initialMetadataReady = CompletableDeferred<Unit>()
            runUntilFirstLiveSubscriptionEnds(
                first = {
                    runTimelineSubscriptionPipeline(opening.handle)
                    // Normal EOF must not cancel the initial roster before it can settle
                    // loading/disclosure. Failures still unwind the paired attempt immediately.
                    initialMetadataReady.await()
                },
                second = {
                    // The authoritative timeline is already installed. Keep consuming its
                    // bounded replacements while independent group/roster reads settle;
                    // transcript consent and membership presentation retain their own gates.
                    // Otherwise a slow roster can leave background messages queued until
                    // well after the retained conversation's first foreground frame (#3178).
                    withRecoveryReads {
                        val initialGroup = initialGroupDeferred.await().getOrThrow()
                        val groupStream =
                            settleInitialGroupMetadata(initialGroup, rosterPrefetch, this) ?: return@withRecoveryReads
                        connected = true
                        initialMetadataReady.complete(Unit)
                        runGroupStateSubscriptionLoop(groupStream, this)
                    }
                },
            )
        }
        return terminalReturn ?: (false to connected)
    } catch (cancel: CancellationException) {
        timelineOpen.cancel()
        throw cancel
    } catch (throwable: Throwable) {
        timelineOpen.failure()
        windowPresentationTiming.fail()
        return handleSubscriptionIterationFailure(account, throwable)
    } finally {
        timelineOpen.unavailable()
        rosterPrefetch?.cancel() // A no-op once awaited; an early return must not leave it running.
        timelineSession.closeHandles(groupSubscriptionHolder.closeAndTake(), timelineStream)
    }
}

/** Marks the conversation unavailable after [account] was removed from the group. */
private fun ConversationController.markEvictedConversationUnavailable(account: String) {
    discardInitialTimelineSeedForFailure(preserveOptimisticMessages = false)
    markActiveAccountRemovedFromMembers(account)
    isLoading = false
    terminalConversationUnavailable = true
    subscriptionError = null
}

private fun ConversationController.handleSubscriptionIterationFailure(
    account: String,
    throwable: Throwable,
): Pair<Boolean, Boolean> =
    if (throwable.isUseAfterEviction()) {
        markEvictedConversationUnavailable(account)
        true to false
    } else {
        val initialOpenTimedOut = isTerminalOpenFailure(throwable)
        discardInitialTimelineSeedForFailure(preserveOptimisticMessages = true)
        isLoading = false
        val operationCode = if (timelineRecords.isEmpty()) "CONVERSATION_LOAD" else "CONVERSATION_REFRESH"
        if (!BuildConfig.DEBUG) Log.e("DMConversation", releaseFailureMarker(operationCode, throwable))
        subscriptionError =
            privacySafeErrorPresentation(
                operationCode = operationCode,
                throwable = throwable,
                message = AppText.Resource(conversationLoadFailureMessage(throwable, initialOpenTimedOut)),
                retryable = shouldOfferConversationLoadRetry(throwable),
            )
        if (initialOpenTimedOut) {
            // A timed-out FFI call may still occupy its native blocking
            // worker. Automatic retries would accumulate more stuck calls;
            // stop here. The user must restart rather than launch another
            // native open while the single-flight owner is unresolved.
            timelineSession.cancelInitialOpen()
            terminalLoadFailure = true
            true to false
        } else {
            false to false
        }
    }

private class GroupSubscriptionHolder {
    private val lock = Any()
    private var handle: ConversationGroupStateSubscriptionHandle? = null
    private var closed = false

    /** Adopts [stream] unless closed, and reports whether it was adopted. */
    fun accept(stream: ConversationGroupStateSubscriptionHandle): Boolean =
        synchronized(lock) {
            (!closed).also { if (it) handle = stream }
        }

    fun closeAndTake(): ConversationGroupStateSubscriptionHandle? =
        synchronized(lock) {
            closed = true
            handle
        }
}

private suspend fun ConversationController.openInitialGroupState(
    account: String,
    holder: GroupSubscriptionHolder,
): Pair<ConversationGroupStateSubscriptionHandle, AppGroupRecordFfi?>? {
    val stream =
        timelineSession.openGroup { liveSubscriptions.openGroupState(account, group.groupIdHex) }
            ?: return null
    return if (!holder.accept(stream)) {
        withContext(NonCancellable + Dispatchers.IO) { runCatching { stream.close() } }
        null
    } else {
        stream to withContext(Dispatchers.IO) { stream.snapshot() }
    }
}

/** Publishes the initial group and roster state before the group stream enters its live loop. */
private suspend fun ConversationController.settleInitialGroupMetadata(
    initialGroup: Pair<ConversationGroupStateSubscriptionHandle, AppGroupRecordFfi?>?,
    rosterPrefetch: Deferred<Result<GroupRosterFfi>>?,
    recoveryReads: CoroutineScope,
): ConversationGroupStateSubscriptionHandle? {
    val (groupStream, groupSnapshot) = initialGroup ?: return null
    groupSnapshot?.let(::applyGroupState)
    refreshRecoveryAndMembers(recoveryReads, rosterPrefetch)
    isLoading = false
    groupRecovery.markOpenSettled()
    subscriptionError = null
    return groupStream
}

/** Applies a canonical group update while retaining only a still-unresolved stale action fence. */
internal fun ConversationController.applyGroupState(incoming: AppGroupRecordFfi) {
    val named = localGroupNames.reconciled(incoming)
    val description = localGroupDescriptions.reconcile(named.groupIdHex, named.description)
    val update = if (description == named.description) named else named.copy(description = description)
    val previousGroup = group
    blockedLeave = blockedLeave.reportedBy(update)
    selfMembership.stays = blockedLeave != BlockedLeave.NONE && update.isJoinedAfterLeave()
    groupRecovery.advanceLifetime()
    val previousRetention = group.disappearingMessageSecs
    mutationPresentation.authoritativeGroupApplied()
    val reconciled =
        reconcileTerminalSelfMembership(
            update = update,
            previous = previousGroup,
        )
    val confirmed = inviteConfirmationAuthority.reconcile(reconciled)
    inviteConfirmationUnresolved = false
    val awaitingAuthority = inviteAcceptanceAwaitingAuthority
    val freshTerminalReinvite = isDistinctWelcomeReinvite(previousGroup, update)
    group =
        if (awaitingAuthority?.matches(confirmed) == true && confirmed.pendingConfirmation) {
            confirmed.copy(pendingConfirmation = false)
        } else {
            inviteAcceptanceAwaitingAuthority = null
            confirmed
        }
    if (!inviteAcceptanceResolutionPending) inviteAcceptanceResolutionState = GroupRosterLoadState.READY
    if (!automaticMediaBlockedByPendingInvite) {
        appState.attachedChatList.unconfirmedInviteJoins.setUnconfirmed(
            conversationAccountRef,
            group.groupIdHex,
            unconfirmed = false,
        )
    }
    if (freshTerminalReinvite) {
        memberRosterRefreshGeneration.advance()
        selfMembership.clearSelfLeft()
        membersVerified = false
        memberRosterLoadTracker.transition(GroupRosterRefreshEvent.STARTED)
    }
    // The reconciled presentation can still show provisional LEFT while a cancellation awaits a roster read.
    if (group.selfMembership.isNonMember()) recordSelfLeft(settledDeparture = update.hasSettledDeparture())
    appState.releaseEvictedCapture(conversationAccountRef, previousGroup, group)
    if (previousRetention != update.disappearingMessageSecs) {
        publishTimelineFromIndexes()
    }
}

/**
 * Applies each group update until the stream ends, and makes the page read-only when one says this device is out. Every
 * update refreshes the members here and the recovery status in [recoveryReads].
 */
private suspend fun ConversationController.runGroupStateSubscriptionLoop(
    groupStream: ConversationGroupStateSubscriptionHandle,
    recoveryReads: CoroutineScope,
) {
    while (coroutineContext.isActive) {
        val update =
            withContext(Dispatchers.IO) {
                groupStream.next()
            } ?: break
        val previousGroup = group
        applyGroupState(update)
        if (groupStateUpdateRemovesSelf(previousGroup, update)) {
            conversationAccountRef?.let(::markActiveAccountRemovedFromMembers)
        }
        refreshRecoveryAndMembers(recoveryReads)
    }
}

/** Runs [block] and then ends its recovery reads: the next subscription reads again and must not wait for them. */
private suspend fun withRecoveryReads(block: suspend CoroutineScope.() -> Unit) {
    coroutineScope {
        block()
        coroutineContext.cancelChildren()
    }
}

/**
 * Refreshes members, reusing a prefetched [roster], and the group recovery status beside them in [recoveryReads]. That
 * read can wait for a repair request that is still running, so neither the opening nor a later group update waits.
 */
private suspend fun ConversationController.refreshRecoveryAndMembers(
    recoveryReads: CoroutineScope,
    roster: Deferred<Result<GroupRosterFfi>>? = null,
) {
    recoveryReads.launch { groupRecovery.refreshGroupRecoveryStatus() }
    refreshMembersAfterGroupState(prefetchedRoster = roster)
}

/** The first snapshot and live updates both require full readback after a blocked leave clears. */
@VisibleForTesting
internal suspend fun ConversationController.refreshMembersAfterGroupState(prefetchedRoster: Deferred<Result<GroupRosterFfi>>? = null) {
    if (blockedLeave == BlockedLeave.NONE || group.leaveRequestPending || !refreshManagementState()) {
        refreshMembers(prefetchedRoster = prefetchedRoster)
    }
}

/**
 * Parse the sent text into the same Markdown AST projected records carry
 * and rebind it onto the already-published optimistic bubble. The chat-list
 * preview is not published until this attempt finishes, so it never exposes
 * a raw-Markdown intermediate frame. Native admission runs independently;
 * only presentation reconciliation waits for this document, so it cannot
 * overwrite the styled bubble with the pre-parse snapshot.
 * A parse failure keeps the plain-text presentation. The chat list publishes
 * that fallback only after the parse attempt completes, so it cannot flash a
 * raw frame before replacing it with styled content. In either case,
 * a bubble already reconciled or rolled back is left alone. The parsed
 * record still backs preview reconciliation when an early echo removed
 * the optimistic bubble, so the chat list cannot lose its styled tokens.
 */
internal suspend fun ConversationController.hydrateOptimisticSendMarkdown(
    optimisticKey: String,
    optimistic: AppMessageRecordFfi,
): AppMessageRecordFfi {
    val tokens =
        runCatchingCancellable { markdownParser(optimistic.plaintext) }
            .getOrNull()
            ?.takeIf { it.blocks.isNotEmpty() }
            ?: return optimistic
    val pending = optimisticMessages[optimisticKey]
    return if (pending == null || pending.record.messageIdHex != optimistic.messageIdHex) {
        optimistic.copy(contentTokens = tokens)
    } else {
        val hydrated = pending.record.copy(contentTokens = tokens)
        optimisticMessages[optimisticKey] = pending.copy(record = hydrated)
        messageById[optimistic.messageIdHex] = hydrated
        publishTimelineFromIndexes()
        hydrated
    }
}
