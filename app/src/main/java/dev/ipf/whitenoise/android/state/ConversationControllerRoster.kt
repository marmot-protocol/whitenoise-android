package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Pins each confirmation to its account until that account signs out or is wiped, so a switch keeps it. */
internal fun ConversationController.currentRosterChangeOwner(): GroupRosterQueueOwner? {
    val account = conversationAccountRef ?: return null
    return GroupRosterQueueOwner(account, group.groupIdHex, appState.captureMemberChanges(account))
        .forVisit(appState.accountSwitchHandoff.capture())
        .takeIf(this::ownsRosterChange)
}

/** Whether a confirmed change still belongs to its account, even while a sign-out or wipe that may fail is running. */
internal fun ConversationController.keepsRosterChange(owner: GroupRosterQueueOwner): Boolean =
    conversationAccountRef == owner.accountRef &&
        group.groupIdHex == owner.groupIdHex &&
        appState.keepsMemberChange(owner.accountRef, owner.memberChanges, conversationMarmot)

/** Whether a confirmed change may still be sent for its own account, in view or not. */
internal fun ConversationController.maySendRosterChange(owner: GroupRosterQueueOwner): Boolean =
    conversationAccountRef == owner.accountRef &&
        group.groupIdHex == owner.groupIdHex &&
        appState.mayStillChangeMembers(owner.accountRef, owner.memberChanges, conversationMarmot)

/** The check just before a confirmed change is sent. See [mayStartMemberChange]. */
internal fun ConversationController.mayStartRosterChange(owner: GroupRosterQueueOwner): Boolean =
    keepsRosterChange(owner) &&
        appState.mayStartMemberChange(owner.accountRef, owner.memberChanges, conversationMarmot)

/** Whether [owner]'s account is also in view, so its change may be confirmed, shown and asked about here. */
internal fun ConversationController.ownsRosterChange(owner: GroupRosterQueueOwner): Boolean =
    maySendRosterChange(owner) &&
        appState.runtimeGeneration == conversationRuntimeGeneration &&
        owner.feedbackVisit?.let(appState.accountSwitchHandoff::isCurrent) != false &&
        appState.mayAskAboutMemberChange(owner.accountRef)

/** The [memberChangeQuestionCheck] of one attempt at [owner]'s change. */
internal fun ConversationController.rosterQuestionCheck(owner: GroupRosterQueueOwner): () -> Boolean {
    val mayAsk = appState.memberChangeQuestionCheck(owner.accountRef)
    return { mayAsk() && keepsRosterChange(owner) }
}

/** Pending overlays for the currently owned account, runtime and group. */
internal val ConversationController.queuedRosterChanges: List<OptimisticGroupRosterMutation>
    get() = currentRosterChangeOwner()?.let(appState.groupRosterChanges::pending).orEmpty()

/** Presentation captured at review time for a pending recipient. */
internal fun ConversationController.pendingInviteLabel(memberIdHex: String): SubmittedMemberLabel? =
    queuedRosterChanges
        .filterIsInstance<OptimisticGroupRosterMutation.Invite>()
        .firstNotNullOfOrNull { invite -> invite.memberLabels[memberIdHex.lowercase()] }

/** An authorized admin may cancel only their own invitation before native handoff. */
internal fun ConversationController.canCancelPendingInvite(memberIdHex: String): Boolean =
    canAdministerMembersFromAuthoritativeRoster() &&
        currentRosterChangeOwner()?.let { appState.groupRosterChanges.canCancelPendingInvite(it, memberIdHex) } == true

/** Drops the exact unsent recipient from this group's queue. */
internal fun ConversationController.cancelPendingInvite(memberIdHex: String): Boolean =
    canAdministerMembersFromAuthoritativeRoster() &&
        currentRosterChangeOwner()?.let { appState.groupRosterChanges.cancelPendingInvite(it, memberIdHex) } == true

/** Pending roster work and other group commands keep separate admission slots. */
internal val ConversationController.rosterMutationInFlight: Boolean get() = queuedRosterChanges.isNotEmpty()
internal val ConversationController.otherGroupMutationInFlight: Boolean get() = mutationPresentation.inFlight
internal val ConversationController.invitationInFlight: Boolean
    get() = queuedRosterChanges.any { it is OptimisticGroupRosterMutation.Invite }

/** Removals and role changes are exclusive for a member already in the roster. */
internal fun OptimisticGroupRosterMutation.ownsMember(target: String): Boolean =
    when (this) {
        is OptimisticGroupRosterMutation.Removal -> memberIds.any { it.equals(target, ignoreCase = true) }
        is OptimisticGroupRosterMutation.SetAdmin -> memberIdHex.equals(target, ignoreCase = true)
        is OptimisticGroupRosterMutation.Invite -> false
    }

/** An independent roster target stays available while a different roster change is pending. */
internal fun ConversationController.isRosterTargetBusy(memberIdHex: String): Boolean {
    if (otherGroupMutationInFlight) return true
    return isMemberMutationPending(memberIdHex)
}

/** True if this account and group already accepted any of the selected recipients. */
internal fun ConversationController.inviteAlreadyAdmitted(refs: List<String>): Boolean =
    queuedRosterChanges.filterIsInstance<OptimisticGroupRosterMutation.Invite>().any { invite ->
        invite.memberRefs.any { pending -> refs.any { it.equals(pending, ignoreCase = true) } }
    }

/** Starts a roster read only while this controller still owns its account presentation. */
private fun ConversationController.beginMemberRosterRefresh(): Long? =
    synchronized(liveSubscriptionLock) {
        val resolvingElsewhere = inviteAcceptanceResolutionPending && inviteAuthorityReadInFlight
        val cannotRefresh = accountTeardownRequested || controllerCleared || resolvingElsewhere
        if (cannotRefresh) null else memberRosterRefreshGeneration.advance()
    }

/** Resolves conflicting list snapshots only while the opening controller still owns the read. */
private suspend fun ConversationController.resolveInitialInviteConfirmation(
    account: String,
    refreshGeneration: Long,
): Boolean {
    if (!inviteConfirmationUnresolved) return true
    val epoch = mutationPresentation.groupAuthorityEpoch
    val runtimeGeneration = appState.runtimeGeneration
    val canonical =
        try {
            inviteAuthorityReadInFlight = true
            liveSubscriptions.readInviteConfirmation(account, group.groupIdHex)
        } finally {
            inviteAuthorityReadInFlight = false
        }
    val currentRead = memberRosterRefreshGeneration.isCurrent(refreshGeneration)
    val ownsRead =
        ownsInviteAcceptanceResult &&
            epoch == mutationPresentation.groupAuthorityEpoch &&
            currentRead &&
            appState.runtimeGeneration == runtimeGeneration
    if (ownsRead) applyGroupState(canonical)
    // A newer canonical nonterminal update already resolved consent. Discard this
    // older snapshot, but let the same owner load a fresh roster for that group.
    val resolvedByUpdate = !inviteConfirmationUnresolved && group.acceptsInviteResults()
    return ownsCurrentMemberRead(refreshGeneration, runtimeGeneration) && (ownsRead || resolvedByUpdate)
}

// Publication holds the generation lock; never acquire liveSubscriptionLock here.
internal fun ConversationController.ownsCurrentMemberRead(
    generation: Long,
    runtimeGeneration: Int,
): Boolean =
    !controllerCleared &&
        !accountTeardownRequested &&
        memberRosterRefreshGeneration.isCurrent(generation) &&
        appState.runtimeGeneration == runtimeGeneration

/**
 * Publishes the latest authoritative roster while rejecting older refresh completions.
 * [automaticRetryAttempt] counts the bounded re-reads already spent by this chain (#2861).
 */
internal suspend fun ConversationController.refreshMembers(
    automaticRetryAttempt: Int = 0,
    prefetchedRoster: Deferred<Result<GroupRosterFfi>>? = null,
) {
    val account = conversationAccountRef ?: return
    val generation = beginMemberRosterRefresh() ?: return
    val runtimeGeneration = appState.runtimeGeneration
    val recoveringFromBlock = automaticRetryAttempt > 0 || rosterBlockReason != null
    if (inviteAcceptanceResolutionPending) inviteAcceptanceResolutionState = GroupRosterLoadState.LOADING
    memberRosterLoadTracker.transition(GroupRosterRefreshEvent.STARTED)
    try {
        runCatchingCancellable {
            readAndApplyMembers(account, generation, runtimeGeneration, prefetchedRoster)
        }.onSuccess {
            if (recoveringFromBlock && memberRosterState == GroupRosterLoadState.READY) {
                logRosterRead("recovered", kind = null, attempt = automaticRetryAttempt)
            }
        }.onFailure { failure ->
            if (ownsCurrentMemberRead(generation, runtimeGeneration)) {
                handleMemberReadFailure(account, generation, runtimeGeneration, failure, automaticRetryAttempt)
            }
        }
    } catch (cancel: CancellationException) {
        memberRosterRefreshGeneration.runIfCurrent(generation) {
            if (ownsCurrentMemberRead(generation, runtimeGeneration)) {
                memberRosterLoadTracker.restoreAfterCancellation()
                if (inviteAcceptanceResolutionPending) inviteAcceptanceResolutionState = GroupRosterLoadState.FAILED
            }
        }
        throw cancel
    }
}

/** Reads consent before members and never publishes a roster across a canonical group edge. */
private suspend fun ConversationController.readAndApplyMembers(
    account: String,
    generation: Long,
    runtimeGeneration: Int,
    prefetchedRoster: Deferred<Result<GroupRosterFfi>>?,
) {
    val resolvingConflict = inviteConfirmationUnresolved
    if (!resolveInitialInviteConfirmation(account, generation)) return
    val authorityEpoch = mutationPresentation.groupAuthorityEpoch
    // A prefetched roster can predate the consent check and must not settle that check.
    val roster =
        prefetchedRoster.takeUnless { resolvingConflict }?.await()?.getOrThrow()
            ?: groupRosterReader(account, group.groupIdHex)
    memberRosterRefreshGeneration.runIfCurrent(generation) {
        if (ownsCurrentMemberRead(generation, runtimeGeneration)) {
            if (authorityEpoch != mutationPresentation.groupAuthorityEpoch) throw SupersededGroupRosterRead()
            val resolution = resolveAuthoritativeGroupRoster(group, roster, conversationAccountIdHex)
            applyResolvedGroupRoster(
                account = account,
                resolution = resolution,
                returnedRowCount = roster.members.size,
                returnedMembership = roster.selfMembership,
                // The lightweight roster can report LEFT before the leave request settles.
                settledDeparture = roster.selfMembership.isGroupEviction(),
            )?.let { publishAppliedGroupDetailsToChatList(account, it) }
        }
    }
}

/** Mirrors applied group details and members into the chat list. */
private fun ConversationController.publishAppliedGroupDetailsToChatList(
    account: String,
    applied: AppliedGroupDetails,
) {
    appState.attachedChatList.applyLocalGroupDetails(
        account,
        applied.group,
        applied.members,
        unconfirmedInviteJoin = inviteConfirmationAuthority.hasUnconfirmedOptimisticAcceptance(applied.group),
    )
}

/**
 * Re-reads a retryable failure with bounded backoff while the read is still owned, then
 * exposes manual Retry. An account switch, newer read, disposal or runtime change wins.
 * A blocked transcript's backoff runs on [controllerScope], so it never holds the caller's
 * mutation lock or stalls the group-state stream; other retries keep the old inline re-read.
 */
private suspend fun ConversationController.handleMemberReadFailure(
    account: String,
    generation: Long,
    runtimeGeneration: Int,
    failure: Throwable,
    attempt: Int,
) {
    val kind = classifyGroupRosterReadFailure(failure)
    if (kind == GroupRosterReadFailureKind.SUPERSEDED && !group.acceptsInviteResults()) return
    val transcriptBlocked = !hasKnownTranscriptPresentation
    val retryDelay =
        groupRosterReadRetryDelayMs(kind, attempt, transcriptBlocked)
            .takeUnless { failure.isUseAfterEviction() }
    val backgroundBackoff = transcriptBlocked && kind != GroupRosterReadFailureKind.SUPERSEDED
    if (retryDelay != null) {
        logRosterRead("retry", kind, attempt)
        if (backgroundBackoff) {
            controllerScope.launch { retryMemberReadAfter(retryDelay, generation, runtimeGeneration, attempt) }
        } else {
            retryMemberReadAfter(retryDelay, generation, runtimeGeneration, attempt)
        }
    } else {
        settleMemberReadFailure(account, generation, runtimeGeneration, failure, attempt)
    }
}

/** Waits [delayMs], then re-reads only if the failed read is still the current owned read. */
private suspend fun ConversationController.retryMemberReadAfter(
    delayMs: Long,
    generation: Long,
    runtimeGeneration: Int,
    attempt: Int,
) {
    if (delayMs > 0L) delay(delayMs)
    if (ownsCurrentMemberRead(generation, runtimeGeneration)) {
        refreshMembers(automaticRetryAttempt = attempt + 1)
    }
}

/** Settles a failure atomically with its roster generation, without holding a lock over IO. */
private fun ConversationController.settleMemberReadFailure(
    account: String,
    generation: Long,
    runtimeGeneration: Int,
    failure: Throwable,
    attempt: Int,
) {
    memberRosterRefreshGeneration.runIfCurrent(generation) {
        if (!ownsCurrentMemberRead(generation, runtimeGeneration)) return@runIfCurrent
        if (failure.isUseAfterEviction()) {
            markActiveAccountRemovedFromMembers(account)
        } else {
            val kind = classifyGroupRosterReadFailure(failure)
            memberRosterLoadTracker.transition(GroupRosterRefreshEvent.FAILED)
            if (memberRosterState == GroupRosterLoadState.FAILED) {
                rosterBlockReason = GroupRosterBlockReason.ReadFailed(kind, attempts = attempt + 1)
            }
            if (inviteAcceptanceResolutionPending) inviteAcceptanceResolutionState = GroupRosterLoadState.FAILED
            logRosterRead("failed", kind, attempt)
            if (BuildConfig.DEBUG) Log.w("DMConversation", "refresh members failed", failure)
        }
    }
}

/** Logs a roster read branch with gate facts only, never account, group or member IDs. */
private fun ConversationController.logRosterRead(
    event: String,
    kind: GroupRosterReadFailureKind?,
    attempt: Int,
) {
    Log.w(
        "DMConversation",
        groupRosterReadDiagnostic(
            event = event,
            kind = kind,
            attempt = attempt,
            transcriptBlocked = !hasKnownTranscriptPresentation,
            initialSnapshot = initialMemberSnapshot != null,
            targetAccountActive = conversationAccountRef == appState.activeAccountRef,
        ),
    )
}

/** Applies the engine's eviction proof and invalidates any in-flight group mutation result. */
internal fun ConversationController.markActiveAccountRemovedFromMembers(account: String) {
    val activeAccountIdHex = conversationAccountIdHex ?: return
    mutationPresentation.authoritativeGroupApplied()
    inviteConfirmationAuthority.invalidate()
    blockedLeave = BlockedLeave.NONE
    // Engine-confirmed removal (UseAfterEviction). Record the same
    // local-left marker the leaveGroup() success path sets so
    // a later authoritative roster result that races ahead of eviction can't re-add
    // self (issue #787).
    recordSelfLeft(settledDeparture = true)
    members = selfMembership.rosterHonoringSelfLeft(members, activeAccountIdHex)
    acceptedInvitePeerAccount = null
    membersLoaded = true
    membersVerified = true
    inviteAcceptanceAwaitingAuthority = null
    inviteConfirmationUnresolved = false
    memberRosterLoadTracker.transition(GroupRosterRefreshEvent.SUCCEEDED)
    rosterBlockReason = null
    // UseAfterEviction is authoritative: revoke capture before another result can write this chat's draft.
    appState.releaseCaptureTarget(account, group.groupIdHex)
    appState.cacheGroupMemberSnapshot(account, group.groupIdHex, members)
}

/** Latches the roster's read-only state and revokes transcript scopes when the departure settles. */
internal fun ConversationController.recordSelfLeft(settledDeparture: Boolean) {
    selfMembership.recordSelfLeft(accountStaysOnRoster = group.isDeviceRemovedCopy())
    if (settledDeparture) {
        boundAccountRef?.let { account ->
            appState.receivedVoiceTranscripts.updateGroupMembership(account, group.groupIdHex, departed = true)
        }
    }
}

/** Applies a verified roster, or records the failed invariant that keeps the transcript gated. */
private fun ConversationController.applyResolvedGroupRoster(
    account: String,
    resolution: GroupRosterResolution,
    returnedRowCount: Int,
    returnedMembership: SelfMembershipFfi,
    settledDeparture: Boolean,
    read: MemberRead = MemberRead.OTHER,
): AppliedGroupDetails? {
    val previousRetention = group.disappearingMessageSecs
    val previousGroup = group
    resolution.invariant?.let { invariant ->
        memberRosterLoadTracker.transition(GroupRosterRefreshEvent.INCONSISTENT)
        rosterBlockReason = GroupRosterBlockReason.Inconsistent(invariant)
        logGroupRosterInvariant(
            resolution = resolution,
            invariant = invariant,
            returnedRowCount = returnedRowCount,
            returnedMembership = returnedMembership,
        )
        return null
    }
    val applied = resolution.applied
    val restoredAfterCancel = reconcileBlockedLeaveReadback(resolution, read)
    mutationPresentation.authoritativeGroupApplied()
    val reconciled =
        if (restoredAfterCancel) applied.group else reconcileTerminalSelfMembership(applied.group, previousGroup)
    group = inviteConfirmationAuthority.reconcile(reconciled, establishesAcceptance = false)
    appState.releaseEvictedCapture(account, previousGroup, group)
    if (previousRetention != group.disappearingMessageSecs) publishTimelineFromIndexes()
    // The reconciled group record carries the newest terminal self-membership
    // observed by any snapshot. When it reports a non-member (evicted or
    // voluntarily left), latch the self-left marker so the composer goes
    // read-only and the roster line below drops self — no longer relying
    // solely on the UseAfterEviction string-match round-trip.
    if (group.selfMembership.isNonMember()) recordSelfLeft(settledDeparture = settledDeparture)
    // Once a self-leave has been recorded locally, refuse to re-add self
    // from a details round-trip that still predates the engine eviction —
    // otherwise the full roster (self included) would restore the member
    // count and re-enable the composer right after a leave (issue #787).
    members = selfMembership.rosterHonoringSelfLeft(applied.members, conversationAccountIdHex)
    if (
        members.any { member ->
            member.memberIdHex.isNotBlank() &&
                !GroupProjector.isActiveAccountMember(member, conversationAccountIdHex)
        }
    ) {
        acceptedInvitePeerAccount = null
    }
    membersLoaded = true
    membersVerified = true
    inviteAcceptanceAwaitingAuthority = null
    if (!inviteAcceptanceResolutionPending) inviteAcceptanceResolutionState = GroupRosterLoadState.READY
    memberRosterLoadTracker.transition(GroupRosterRefreshEvent.SUCCEEDED)
    rosterBlockReason = null
    cacheAppliedGroupMembers(appState, account, group.groupIdHex, members)
    appState.preWarmNpubs(members.map { it.memberIdHex })
    return AppliedGroupDetails(group = group, members = members)
}

/** Retires a provisional leave only after the current native roster proves the outcome. */
private fun ConversationController.reconcileBlockedLeaveReadback(
    resolution: GroupRosterResolution,
    read: MemberRead,
): Boolean {
    val incoming = resolution.applied.group
    // These reads leave out an outstanding leave, so only one that mentions it reports anything.
    if (incoming.leaveRequestPending) blockedLeave = blockedLeave.reportedBy(incoming)
    val restored =
        blockedLeave.endsWithMemberRead(read, window.capabilities?.participation, group.selfMembership) &&
            resolution.containsLocalMember &&
            incoming.isJoinedAfterLeave() &&
            !group.selfMembership.isGroupEviction()
    val settled =
        incoming.selfMembership.isGroupEviction() ||
            incoming.isRetired ||
            (read != MemberRead.OTHER && incoming.hasSettledDeparture() && !resolution.containsLocalMember)
    if (restored || settled) blockedLeave = BlockedLeave.NONE
    if (restored) {
        selfMembership.clearSelfLeft()
        window.endedLeave.mark(window.frame, timelineSubscription?.latestWindowFrame())
    }
    return restored
}

private fun ConversationController.logGroupRosterInvariant(
    resolution: GroupRosterResolution,
    invariant: GroupRosterInvariant,
    returnedRowCount: Int,
    returnedMembership: SelfMembershipFfi,
) {
    fun normalizedIds(rows: List<AppGroupMemberRecordFfi>): Set<String> =
        rows
            .mapNotNull { row ->
                row.memberIdHex
                    .trim()
                    .takeIf(String::isNotEmpty)
                    ?.lowercase()
            }.toSet()

    val returnedIds = normalizedIds(resolution.applied.members)
    // Before the first successful details read, `members` is the chat-list /
    // shared snapshot seed. Compare sets here, but log counts only: member IDs
    // and the group ID are intentionally excluded from this diagnostic.
    val cachedIds = normalizedIds(members)
    val cachedContainsLocal =
        members.any { member ->
            conversationAccountIdHex?.let { accountId ->
                member.memberIdHex.equals(accountId, ignoreCase = true)
            } ?: member.local
        }
    Log.e(
        "DMConversation",
        "joined roster invariant" +
            " reason=${invariant.name.lowercase()}" +
            " rows=$returnedRowCount" +
            " unique=${resolution.uniqueMemberCount}" +
            " mls=${resolution.mlsMemberCount}" +
            " cached_unique=${cachedIds.size}" +
            " overlap=${returnedIds.intersect(cachedIds).size}" +
            " cached_only=${cachedIds.subtract(returnedIds).size}" +
            " returned_only=${returnedIds.subtract(cachedIds).size}" +
            " returned_self=${resolution.containsLocalMember}" +
            " cached_self=$cachedContainsLocal" +
            " current_membership=${group.selfMembership.name.lowercase()}" +
            " returned_membership=${returnedMembership.name.lowercase()}",
    )
}

/** An agreeing point read cannot rule out older records still queued on the group-state stream. */
private fun ConversationController.resolveGroupDetails(details: GroupDetailsFfi): GroupRosterResolution {
    val resolution = resolveAuthoritativeGroupRoster(details, conversationAccountIdHex)
    if (resolution.invariant != null) return resolution
    val applied = resolution.applied
    val group = applied.group
    val name = localGroupNames.reconcileRecord(group.groupIdHex, group.name)
    val description = localGroupDescriptions.reconcileRecord(group.groupIdHex, group.description)
    return if (name == group.name && description == group.description) {
        resolution
    } else {
        val profile = group.copy(name = name, description = description)
        resolution.copy(applied = applied.copy(group = profile))
    }
}

/** Returns whether committed details were applied, invalidating any roster refresh launched earlier. */
internal fun ConversationController.applyMutationDetails(
    account: String,
    details: GroupDetailsFfi,
    read: MemberRead = MemberRead.OTHER,
): Boolean {
    memberRosterRefreshGeneration.advance()
    val current = details.keepingLeaveOf(group, conversationAccountIdHex)
    val resolution = resolveGroupDetails(current)
    val applied =
        applyResolvedGroupRoster(
            account = account,
            resolution = resolution,
            returnedRowCount = details.members.size,
            returnedMembership = details.group.selfMembership,
            settledDeparture = current.group.hasSettledDeparture(),
            read = read,
        ) ?: return false
    publishAppliedGroupDetailsToChatList(account, applied)
    return true
}
