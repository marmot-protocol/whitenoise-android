package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

/** Publish the applied roster for other screens and request the members' display profiles. */
internal fun cacheAppliedGroupMembers(
    appState: WhiteNoiseAppState,
    account: String,
    groupIdHex: String,
    members: List<AppGroupMemberRecordFfi>,
) {
    appState.cacheGroupMemberSnapshot(account, groupIdHex, members)
    appState.requestProfiles(members.map { it.memberIdHex })
}

/** Invalidates authoritative roster state while retaining display-only continuity; false when nothing was held. */
internal fun ChatsController.invalidateMemberCacheForGroup(groupIdHex: String): Boolean {
    val hasSnapshot =
        memberCacheByGroup.containsKey(groupIdHex) ||
            presentationMembersByGroup.containsKey(groupIdHex)
    val hasPendingFetch = memberFetches.isFetchPending(groupIdHex)
    memberFetches.forgetForInvalidation(groupIdHex)
    // An open picker may already have missed this roster without holding a cache entry or a pending read.
    if (!hasSnapshot && !hasPendingFetch) return false
    memberCacheByGroup[groupIdHex]?.let { members ->
        val activeAccountIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex
        presentationMembersByGroup =
            presentationMembersByGroup +
            (groupIdHex to chatListMemberPresentation(members, activeAccountIdHex))
        memberSnapshotEvictions.forEach { it(groupIdHex, members) }
        if (groupIdHex !in invalidatedPictureRosters) {
            invalidatedPictureRosters = invalidatedPictureRosters + groupIdHex
        }
        memberCacheByGroup = memberCacheByGroup - groupIdHex
    }
    memberCacheLifetime.advance()
    return true
}

/**
 * Hydrates the open picker's off-window rows through the existing bounded local roster reader.
 * These rows never enter the native window. Cancellation and both controller lifetimes guard publication.
 * With [retryIncomplete] false, a roster too incomplete to cache starts no background retry. With
 * [leaveSelfOnly], a direct chat whose list last held only this account is not read, because the caller takes
 * that second read after its delay.
 */
internal suspend fun ChatsController.resolveForwardTargetMembers(
    presented: List<PresentedChatRowFfi>,
    awaitInFlight: Boolean = false,
    retryIncomplete: Boolean = true,
    leaveSelfOnly: Boolean = false,
) {
    resolveForwardTargetRows(presented.map { it.row }, awaitInFlight, retryIncomplete, leaveSelfOnly)
}

/** A people picker can fill a retained roster even when the chat list is hidden or its wider read failed. */
internal suspend fun ChatsController.readRetainedPickerMembersLocally(groupIds: Set<String>) {
    readPickerMembersLocally(groupIds.mapNotNull { chatRowsByGroup[chatRowKey(it)] })
}

/** Reads just local rosters. A direct chat with only this account left is confirmed after the normal grace. */
internal suspend fun ChatsController.readPickerMembersLocally(rows: List<ChatListRowFfi>) {
    if (rows.isEmpty()) return
    val epoch = bindEpoch
    resolveForwardTargetRows(rows, awaitInFlight = true, retryIncomplete = false, leaveSelfOnly = true)
    if (!isActiveBindEpoch(epoch)) return
    val selfOnly = memberFetches.awaitSelfOnlyDirectConfirmation(rows.mapTo(hashSetOf()) { it.groupIdHex })
    if (selfOnly.isNotEmpty() && isActiveBindEpoch(epoch)) {
        resolveForwardTargetRows(
            rows.filter { it.groupIdHex in selfOnly },
            awaitInFlight = true,
            retryIncomplete = false,
        )
    }
}

private suspend fun ChatsController.resolveForwardTargetRows(
    rows: List<ChatListRowFfi>,
    awaitInFlight: Boolean = false,
    retryIncomplete: Boolean = true,
    leaveSelfOnly: Boolean = false,
) {
    val account = accountRef ?: return
    val epoch = bindEpoch
    val distinct = rows.distinctBy { it.groupIdHex }
    do {
        val cacheEpoch = memberCacheEpoch
        val needingFetch = distinct.filter { memberSnapshotNeedsFetch(it.groupIdHex) }
        // Claims are taken now: one that ends while this call reads its own chats is gone by the time it is awaited.
        val joined =
            if (awaitInFlight) memberFetches.claimsOf(needingFetch.map { it.groupIdHex }) else emptyMap()
        val left = { id: String -> leaveSelfOnly && memberFetches.isSelfOnlyDirectGraceElapsed(id) }
        val pending = needingFetch.filterNot { memberFetches.isInFlight(it.groupIdHex) || left(it.groupIdHex) }
        val ids = pending.map { it.groupIdHex }
        memberFetches.markInFlight(ids)
        val reader = currentCoroutineContext().job
        try {
            if (pending.isNotEmpty()) loadForwardTargetMembers(account, pending, epoch, cacheEpoch, retryIncomplete)
        } finally {
            if (isActiveBindEpoch(epoch)) {
                memberFetches.finishInFlight(ids, read = readCounts(reader, cacheEpoch))
            }
        }
        val read = if (isActiveBindEpoch(epoch)) joined.filterValues { it.await() }.keys else emptySet()
        // A read discarded after another chat's list changed may already be running again, so that one is awaited too.
        // A joined read that completed and failed is settled here, so it is not repeated at once.
        val retryUnresolved = joined.keys.any { joinedReadNeedsRetry(it, read, leaveSelfOnly) }
        // A live roster invalidation or cancelled sibling fetch supersedes this read; retry under this coroutine.
    } while (isActiveBindEpoch(epoch) && (!memberCacheLifetime.isCurrent(cacheEpoch) || retryUnresolved))
}

/** Whether a joined roster read for [groupIdHex] still needs another wait or retry pass. */
private fun ChatsController.joinedReadNeedsRetry(
    groupIdHex: String,
    completedReads: Set<String>,
    leaveSelfOnly: Boolean,
): Boolean {
    if (!memberSnapshotNeedsFetch(groupIdHex)) return false
    if (leaveSelfOnly && memberFetches.isSelfOnlyDirectGraceElapsed(groupIdHex)) return false
    return groupIdHex !in completedReads ||
        memberFetches.isInFlight(groupIdHex) ||
        memberFetches.isSelfOnlyDirectGraceElapsed(groupIdHex)
}

/** Whether [reader] finished its read, rather than leaving, and no list changed since [cacheEpoch] to discard it. */
private fun ChatsController.readCounts(
    reader: Job,
    cacheEpoch: Long,
): Boolean = reader.isActive && memberCacheLifetime.isCurrent(cacheEpoch)

/** Prefers identifier-only local pages; failure falls back to the existing shared permit pool. */
internal suspend fun ChatsController.loadForwardTargetMembers(
    account: String,
    pending: List<ChatListRowFfi>,
    epoch: Long,
    cacheEpoch: Long,
    retryIncomplete: Boolean = true,
) {
    val projections = loadInitialMemberIdProjections(account, pending.map { it.groupIdHex })
    if (projections != null) {
        val byGroup = projections.associateBy { it.groupIdHex }
        pending.forEach { row ->
            val projection = byGroup[row.groupIdHex] ?: return@forEach
            applyForwardTargetMembers(
                row,
                memberRecordsFromIds(projection.memberIdsHex, boundAccountIdHex()),
                epoch,
                cacheEpoch,
                retryIncomplete,
            )
        }
    } else {
        coroutineScope {
            pending
                .map { row ->
                    async {
                        memberFetches.withPermit {
                            val current = isActiveBindEpoch(epoch) && memberCacheLifetime.isCurrent(cacheEpoch)
                            if (!current) return@withPermit
                            if (!memberSnapshotNeedsFetch(row.groupIdHex)) return@withPermit
                            val members =
                                runCatchingCancellable { memberSnapshotLoader(account, row.groupIdHex) }.getOrNull()
                                    ?: return@withPermit
                            applyForwardTargetMembers(row, members, epoch, cacheEpoch, retryIncomplete)
                        }
                    }
                }.awaitAll()
        }
    }
}

/** Uses the native snapshot's conversation kind when the retained window has no context for a roster. */
internal fun ChatsController.applyForwardTargetMembers(
    row: ChatListRowFfi,
    members: List<AppGroupMemberRecordFfi>,
    epoch: Long,
    cacheEpoch: Long,
    retryIncomplete: Boolean = true,
) {
    applyFetchedMemberSnapshot(
        groupIdHex = row.groupIdHex,
        members = members,
        epoch = epoch,
        cacheEpoch = cacheEpoch,
        directConversationOverride =
            isDirectConversationRosterCandidate(row.conversationKind, members, row.groupName),
        requestProfileRefresh = false,
        retryIncomplete = retryIncomplete,
    )
}

/** Publishes a roster only while both its binding and invalidation tokens remain current. */
internal fun ChatsController.applyFetchedMemberSnapshot(
    groupIdHex: String,
    members: List<AppGroupMemberRecordFfi>,
    epoch: Long,
    cacheEpoch: Long,
    scheduleRecomputeAfterPublish: Boolean = true,
    directConversationOverride: Boolean? = null,
    requestProfileRefresh: Boolean = true,
    retryIncomplete: Boolean = true,
) {
    if (!isActiveBindEpoch(epoch) || !memberCacheLifetime.isCurrent(cacheEpoch)) return
    val activeAccountIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex
    val knownSelfRemoval = knownSelfRemovalFor(groupIdHex)
    val directConversationCandidate =
        directConversationOverride ?: directConversationCandidateFor(
            groupIdHex,
            members,
        )
    val selfOnlyDirectRoster =
        isSelfOnlyDirectRoster(
            members = members,
            directConversation = directConversationCandidate,
            activeAccountIdHex = activeAccountIdHex,
        )
    if (
        !memberSnapshotReadyToCache(
            members = members,
            knownSelfRemoval = knownSelfRemoval,
            directConversation = directConversationCandidate,
            activeAccountIdHex = activeAccountIdHex,
            selfOnlyDirectGraceElapsed = memberFetches.isSelfOnlyDirectGraceElapsed(groupIdHex),
        )
    ) {
        if (selfOnlyDirectRoster) memberFetches.noteSelfOnlyDirectRoster(groupIdHex)
        memberFetches.markMemberSnapshotFetchFailed(groupIdHex)
        if (retryIncomplete) memberFetches.scheduleMemberSnapshotRetry(groupIdHex, epoch)
        return
    }
    if (requestProfileRefresh) {
        requestChatListRosterProfiles(groupIdHex, members, activeAccountIdHex)
    }
    appState.preWarmNpubs(members.map { it.memberIdHex })
    memberCacheByGroup = memberCacheByGroup + (groupIdHex to members)
    presentationMembersByGroup = presentationMembersByGroup - groupIdHex
    memberFetches.forget(groupIdHex)
    memberSnapshotsRevision += 1L
    recordMemberDerivedLocalReadyIfComplete()
    // A loaded roster that omits self is known removal evidence (admin
    // eviction / self-leave the engine has already applied). Marking it
    // makes an empty self-only roster suppress the badge too, where the
    // snapshot path alone reads empty as ambiguous.
    if (activeAccountIdHex != null &&
        members.none { GroupProjector.isActiveAccountMember(it, activeAccountIdHex) }
    ) {
        removedGroupIds = removedGroupIds + groupIdHex
    }
    // Coalesce: a burst of member-fetch completions on account open/switch
    // would otherwise drive N un-debounced full recomputes. Defer into one.
    scheduleRecomputeIfRequested(scheduleRecomputeAfterPublish)
}
