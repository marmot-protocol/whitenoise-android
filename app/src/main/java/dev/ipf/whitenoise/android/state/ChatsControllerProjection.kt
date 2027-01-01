package dev.ipf.whitenoise.android.state

import androidx.annotation.VisibleForTesting
import androidx.tracing.Trace
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.ui.chats.newchat.directChatPreferenceOrder
import kotlinx.coroutines.launch

/** Advances the chat-list binding epoch and cancels any scheduled cold-start discovery retry. */
internal fun ChatsController.advanceBindEpoch() {
    bindLifetime.advance()
    upgrades.cancelDiscoveryRetry()
}

/** Resets presentation scheduling and cancels any scheduled cold-start discovery retry for a new bind. */
internal fun ChatsController.resetPresentationAndUpgrades() {
    presentationLifetime.reset()
    upgrades.cancelDiscoveryRetry()
    if (accountRef == null) clearSmartFolderSummary()
}

/** Invalidates connection readiness and cancels scheduled cold-start discovery retries when detaching. */
internal fun ChatsController.detachReadinessAndUpgrades() {
    invalidateConnectionReadiness()
    upgrades.cancelDiscoveryRetry()
}

/** Folds an authoritative or locally committed group record even when no conversation is mounted. */
internal fun ChatsController.foldGroup(
    record: AppGroupRecordFfi,
    invalidateMembers: Boolean = true,
    fromSubscription: Boolean = true,
) {
    // A snapshot still carrying a name this device just renamed away from must not restore it
    // underneath the row; [chatListDisplayGroup] falls back to this record's name. A locally
    // committed record is the edit itself, so it neither needs the fence nor counts as the
    // record stream agreeing with it.
    val previous = groupRecordsById[record.groupIdHex]
    val retained = record.retainUpgrade(previous)
    val folded = if (fromSubscription) withRetainedName(retained) else retained
    appState.releaseEvictedCapture(accountRef, previous, folded)
    // An identical record from the stream would only copy the whole account map and re-run the projection.
    val unchanged = fromSubscription && previous == folded
    if (!unchanged) {
        groupRecordsById = groupRecordsById + (record.groupIdHex to folded)
        if (fromSubscription) upgrades.changed(folded, previous)
    }
    if (fromSubscription) {
        chatRowsByGroup.yieldToRecords(listOf(chatRowKey(record.groupIdHex)))
        if (!folded.pendingConfirmation) {
            appState.attachedChatList.unconfirmedInviteJoins.setUnconfirmed(
                accountRef,
                folded.groupIdHex,
                unconfirmed = false,
            )
        }
        // Local projections can combine a roster's LEFT with an older leave-request flag.
        syncVoiceTranscriptionMembership(folded)
        upgrades.retryDiscoveryIfNeeded()
        chatRowsByGroup[chatRowKey(record.groupIdHex)]?.let { settleInvitationFromMdk(it) }
    }
    val invalidated = invalidateMembers && invalidateMemberCacheForGroup(record.groupIdHex)
    if (!unchanged || invalidated) scheduleRecompute()
}

/** Restores the account's group projection, including groups outside the retained chat windows. */
internal fun ChatsController.installGroupRecordSnapshot(groups: Map<String, AppGroupRecordFfi>) {
    val previous = groupRecordsById
    groupRecordsById =
        groups.mapValues { (groupId, record) ->
            val retained = record.retainUpgrade(previous[groupId])
            appState.releaseEvictedCapture(accountRef, previous[groupId], retained)
            withRetainedName(retained)
        }
    presentationLifetime.outdatePublication()
    chatRowsByGroup.yieldToRecords(groups.keys.mapTo(HashSet(), ::chatRowKey))
    recomputeScope.launch { restoreChatUpgrades(previous) }
    groupRecordsById.values.forEach { record ->
        if (record.reinitialized || previous.isNotEmpty()) upgrades.changed(record, previous[record.groupIdHex])
        if (!record.pendingConfirmation) {
            appState.attachedChatList.unconfirmedInviteJoins.setUnconfirmed(
                accountRef,
                record.groupIdHex,
                unconfirmed = false,
            )
        }
        syncVoiceTranscriptionMembership(record)
    }
}

/** Updates the account-wide transcript scope even when this group is outside the visible chat list. */
private fun ChatsController.syncVoiceTranscriptionMembership(record: AppGroupRecordFfi) {
    val account = accountRef ?: return
    val departed = record.endsVoiceTranscription()
    if (departed || record.selfMembership == SelfMembershipFfi.MEMBER) {
        appState.receivedVoiceTranscripts.updateGroupMembership(account, record.groupIdHex, departed)
    }
}

/**
 * [record] carrying the retained local name in place of one this device just renamed away from.
 * A newer name ends the fence.
 */
internal fun ChatsController.withRetainedName(record: AppGroupRecordFfi): AppGroupRecordFfi {
    val name = localGroupNames.reconcileRecord(record.groupIdHex, record.name)
    return if (name == record.name) record else record.copy(name = name)
}

/** Folds one record exactly as the account-wide chats subscription does, for chats outside the window. */
@VisibleForTesting
internal fun ChatsController.foldGroupRecordForTest(record: AppGroupRecordFfi) = foldGroup(record)

/** Applies a successful archive write even when a picker still holds a pre-write account-wide snapshot. */
internal fun ChatsController.applyLocalArchiveUpdate(record: AppGroupRecordFfi) {
    archiveActions.committedArchives.record(record)
    applyLocalGroupUpdate(record)
}

/** Applies a local group mutation and invalidates any older roster fetch. */
internal fun ChatsController.applyLocalGroupProjection(
    record: AppGroupRecordFfi,
    members: List<AppGroupMemberRecordFfi>?,
    clearedName: String? = null,
) {
    if (accountRef == null) return
    // Archiving a chat MarmotKit has no loaded row for is announced nowhere else.
    if (members == null) noteOffWindowAction(record.groupIdHex)
    val rowKey = chatRowKey(record.groupIdHex)
    val retained = groupRecordsById[record.groupIdHex] != null || chatRowsByGroup.containsKey(rowKey)
    if (members != null) {
        memberCacheLifetime.advance()
        presentationMembersByGroup = presentationMembersByGroup - record.groupIdHex
        memberFetches.forget(record.groupIdHex)
        val activeAccountIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex
        requestChatListRosterProfiles(record.groupIdHex, members, activeAccountIdHex)
        val updated =
            applyAuthoritativeChatListMembers(
                groupIdHex = record.groupIdHex,
                members = members,
                activeAccountIdHex = activeAccountIdHex,
                memberCacheByGroup = memberCacheByGroup,
                removedGroupIds = removedGroupIds,
            )
        memberCacheByGroup = updated.memberCacheByGroup
        removedGroupIds = updated.removedGroupIds
        memberSnapshotsRevision += 1L
    }
    // Off-window profile management uses the same authoritative roster cache. Updating it must
    // not insert a chat into the retained native window or create a second group projection.
    if (!retained) {
        if (members != null) scheduleRecompute()
        return
    }
    // chatListItemFromProjection reads row.archived / row.pendingConfirmation
    // (not just the group record), so patch both the chat row and the group
    // record to keep them consistent.
    (optimisticChatListPreviewByGroup[rowKey]?.baselineRow ?: chatRowsByGroup[rowKey])?.let { row ->
        val updated = locallyProjectedChatRow(rowKey, row, record, clearedName)
        optimisticChatListPreviewByGroup[rowKey]?.let { state ->
            state.baselineRow = updated
            materializeOptimisticChatListPreview(rowKey, state)
        } ?: run {
            chatRowsByGroup[rowKey] = updated
        }
    }
    foldGroup(record, invalidateMembers = members == null, fromSubscription = false)
}

/**
 * Patches [row] from a locally committed [record].
 *
 * A rename, including clearing the name, also moves the prepared row title and the selected
 * presentation the list displays, searches and sorts by, and is retained against a stale
 * pre-rename snapshot (#2696).
 */
internal fun ChatsController.locallyProjectedChatRow(
    rowKey: String,
    row: ChatListRowFfi,
    record: AppGroupRecordFfi,
    clearedName: String?,
): ChatListRowFfi {
    // Only an explicit clear empties the row; any other blank record simply carries no name yet.
    // The caller states the intent because the subscription may already have folded the cleared
    // record, so the prior name cannot be read back from live state.
    val projectedName = if (clearedName != null) "" else record.name.ifBlank { row.groupName }
    val renamed = projectedName != row.groupName
    // A row that already shows the clear still fences the cleared name against the group record,
    // which arrives on its own stream and is what a blank row falls back to.
    if (clearedName != null && clearedName != row.groupName) {
        localGroupNames.record(record.groupIdHex, clearedName, projectedName)
    }
    if (renamed) {
        localGroupNames.record(record.groupIdHex, row.groupName, projectedName)
        selectedPresentationsByGroup =
            selectedPresentationsByGroup[rowKey]?.let { presentation ->
                selectedPresentationsByGroup + (rowKey to presentation.withLocalGroupTitle(projectedName))
            } ?: selectedPresentationsByGroup
    }
    return row.copy(
        archived = record.archived,
        pendingConfirmation = record.pendingConfirmation,
        groupName = projectedName,
        title = if (renamed) projectedName else row.title,
    )
}

internal fun ChatsController.applyProfileGroupDetails(
    account: String,
    details: GroupDetailsFfi,
) {
    // A late result for another account's group must not reach this account's chat list, even for a shared group.
    if (accountRef != account) return
    val applied = applyAuthoritativeGroupDetails(details)
    val groupIdHex = applied.group.groupIdHex
    if (groupRecordsById[groupIdHex] == null && !chatRowsByGroup.containsKey(chatRowKey(groupIdHex))) return
    cacheAppliedGroupMembers(appState, account, groupIdHex, applied.members)
    applyLocalGroupProjection(applied.group, applied.members)
}

// Project every current chat row into a ChatListItem. Reads chatRows (kept
// current by the bind loop even when recompute is deferred behind an open
// conversation, #6), so on-demand callers — shared groups, DM lookup,
// by-id resolution for navigation — see freshly created/updated groups
// instead of the stale `items` snapshot.
// Last-known roster presentation for a row whose live caches are cold: a
// fresh bind (cold start, account switch, controller recreation) starts
// with empty per-bind maps while the account-scoped snapshot cache may
// still hold the roster from the previous session's group-details or
// conversation reads. Falling back keeps a previously resolved title and
// avatar on screen instead of the Unknown placeholder until hydration
// catches up. No new state: this reads an existing cache.
internal fun ChatsController.lastKnownPresentation(
    groupIdHex: String,
    activeAccountIdHex: String?,
): ChatListMemberPresentation? {
    // An authoritative roster wins downstream — skip the fallback lookup
    // entirely so hydrated rows pay no per-recompute cache reads.
    if (memberCacheByGroup.containsKey(groupIdHex)) return null
    return presentationMembersByGroup[groupIdHex]
        ?: appState
            .cachedGroupMemberSnapshot(accountRef, groupIdHex)
            ?.members
            ?.let { chatListMemberPresentation(it, activeAccountIdHex) }
}

/** Resolves the bound account identity, falling back to the active account before binding completes. */
internal fun ChatsController.projectionAccountIdHex(): String? = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex

/** Trace slice for one full retained-window projection, the main-thread cost hidden updates must not pay. */
internal const val CHAT_LIST_PROJECTION_TRACE = "WhiteNoise.chatList.projection"

/** Projects the existing backing rows, except invitations being declined, without retaining another snapshot. */
internal fun ChatsController.currentProjectedItems(activeAccountIdHex: String? = projectionAccountIdHex()): List<ChatListItem> {
    Trace.beginSection(CHAT_LIST_PROJECTION_TRACE)
    try {
        val projector = rowProjector(activeAccountIdHex)
        val declines = appState.attachedChatList.inviteDeclines
        return chatRows
            .filterNot { declines.hides(activeAccountIdHex, it.groupIdHex, groupRecordsById[it.groupIdHex]) }
            .map(projector::retained)
    } finally {
        Trace.endSection()
    }
}

/**
 * What [currentProjectedItems] reads that an update replaces whole; a kept instance is unchanged. A chat without its
 * own roster takes its title and picture from the account's cached one, which an open conversation can replace.
 */
internal fun ChatsController.projectionInputs(): List<Any?> =
    listOf(
        groupRecordsById,
        memberCacheByGroup,
        presentationMembersByGroup,
        removedGroupIds,
        selectedPresentationsByGroup,
        selectedAvatarAssetsByGroup,
        selectedPreviewsByGroup,
        selectedActionsByGroup,
    ) + chatRows.mapNotNull { row -> row.groupIdHex.takeUnless(::hasOwnRoster)?.let(::cachedRoster) }

/** Whether this controller holds a roster for [groupIdHex] itself, so the account's cached one is not read. */
private fun ChatsController.hasOwnRoster(groupIdHex: String): Boolean =
    memberCacheByGroup.containsKey(groupIdHex) || presentationMembersByGroup.containsKey(groupIdHex)

/** The account's cached roster for the chat [id], or null when none is stored. */
private fun ChatsController.cachedRoster(id: String) = appState.cachedGroupMemberSnapshot(accountRef, id)

/** The chats in [projected] that a message can be forwarded into, recent first. */
internal fun ChatsController.eligibleForwardTargets(
    projected: List<ChatListItem>,
    blocks: BlockListMirror,
): List<ChatListItem> {
    val accountId = projectionAccountIdHex()
    return sortChatListItems(
        projected.filter { item ->
            isEligibleForwardTarget(item, accountId, isForwardTargetDmPeerBlocked(item, blocks))
        },
    )
}

/**
 * [ChatsController.forwardTargets] for Direct Share and launcher pins, which refresh shortly after every list change.
 * The list has just projected the same rows on the main thread, so they are reused unless an update is still waiting
 * to be published. That update's own publication refreshes the launcher again.
 */
internal fun ChatsController.launcherTargets(): List<ChatListItem> =
    if (presentationLifetime.isPublicationCurrent) {
        // The picture a row holds for its first frame is only for the list; the launcher reads the stored one.
        val published = (items + archivedItems).map { it.withoutListPicture() }
        eligibleForwardTargets(published, appState.runtimeMirrors.blocks)
    } else {
        forwardTargets()
    }

/** This row without its first-frame picture; the same instance when it has none. */
private fun ChatListItem.withoutListPicture() = if (firstFrameAvatar == null) this else copy(firstFrameAvatar = null)

/** Creates a synchronous projector over the current controller-owned inputs for the selected account. */
internal fun ChatsController.rowProjector(activeAccountIdHex: String?): ChatListRowProjector {
    val ownerAccountRef = accountRef
    val runtimeGeneration = appState.runtimeGeneration
    return ChatListRowProjector(
        activeAccountIdHex = activeAccountIdHex,
        groups = groupRecordsById,
        members = memberCacheByGroup,
        presentationMembers = { lastKnownPresentation(it, activeAccountIdHex) },
        tokens = previewEnrichment.previewTokensByText,
        mediaFallbacks = previewEnrichment.mediaPreviewFallbackByMessageId,
        removed = removedGroupIds,
        activitySequences = activitySequenceByGroup,
        optimisticPreviews = optimisticChatListPreviewByGroup,
        archiveActions = archiveActions,
        localGroupNames = localGroupNames,
        presentations = selectedPresentationsByGroup,
        avatars = selectedAvatarAssetsByGroup,
        previews = selectedPreviewsByGroup,
        actions = selectedActionsByGroup,
        projectReadRow = { row ->
            if (ownerAccountRef == null) {
                row
            } else {
                appState.attachedChatList.projectOptimisticReadRow(ownerAccountRef, runtimeGeneration, row)
            }
        },
    )
}

/** Projects an off-window MDK row without materializing it into the retained window. */
internal fun ChatsController.projectPresentedRow(
    presented: PresentedChatRowFfi,
    activeAccountIdHex: String? = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex,
): ChatListItem = rowProjector(activeAccountIdHex).presented(presented)

/** Groups [targetAccountIdHex] can be added to, including those [accountWide] holds beyond the window. */
internal fun ChatsController.profileAddableGroupsState(
    targetAccountIdHex: String,
    activeAccountIdHex: String?,
    accountWide: ProfileAccountWideGroups = ProfileAccountWideGroups(),
): ProfileGroupPickerState =
    profileAddableGroupsState(
        items = mergeForwardTargets(currentProjectedItems(activeAccountIdHex), accountWide.items()),
        targetAccountIdHex = targetAccountIdHex,
        activeAccountIdHex = activeAccountIdHex,
        failedGroupIds = memberFetches.failedGroupIds + accountWide.failedGroupIds,
    ).failedWhenAccountWideReadFailed(accountWide)

/** Groups [targetAccountIdHex] can be made an admin of, including those [accountWide] holds beyond the window. */
internal fun ChatsController.profilePromotableGroupsState(
    targetAccountIdHex: String,
    activeAccountIdHex: String?,
    accountWide: ProfileAccountWideGroups = ProfileAccountWideGroups(),
): ProfileGroupPickerState =
    profilePromotableGroupsState(
        items = mergeForwardTargets(currentProjectedItems(activeAccountIdHex), accountWide.items()),
        targetAccountIdHex = targetAccountIdHex,
        activeAccountIdHex = activeAccountIdHex,
        failedGroupIds = memberFetches.failedGroupIds + accountWide.failedGroupIds,
    ).failedWhenAccountWideReadFailed(accountWide)

/**
 * Every current implicit DM with [reference], best first per
 * [directChatPreferenceOrder]. Ordering matters because duplicates are
 * reachable — both sides can each have created a DM — and the tap that opens
 * one must land on the same conversation every time.
 */
internal fun ChatsController.existingDirectChatCandidates(reference: String): List<ChatListItem> {
    val normalizedReference = reference.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
    val activeAccountIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex
    return chatRows
        .asSequence()
        .filter { !it.pendingConfirmation }
        .mapNotNull { row ->
            val members = memberCacheByGroup[row.groupIdHex] ?: return@mapNotNull null
            val match =
                GroupProjector.isImplicitDmWith(
                    members = members,
                    name = row.groupName,
                    activeAccountIdHex = activeAccountIdHex,
                    targetIdHex = normalizedReference,
                    equivalentTarget = { other -> appState.npub(other).equals(normalizedReference, ignoreCase = true) },
                )
            if (match) projectChatRow(row) else null
        }.sortedWith(directChatPreferenceOrder)
        .toList()
}

/** Read-request dedupe reads the native flag without constructing a display item. */
internal fun ChatsController.hasManualUnreadReminder(groupIdHex: String): Boolean? {
    val row =
        chatRowsByGroup[chatRowKey(groupIdHex)]
            ?: chatRows.firstOrNull { it.groupIdHex.equals(groupIdHex, ignoreCase = true) }
    return row?.manuallyMarkedUnread
}

/** Lowercase IDs of every chat the bounded windows retain, as a read-only view of the raw rows. */
internal fun ChatsController.retainedGroupIds(): Set<String> = chatRowsByGroup.keys

/**
 * Warms the pictures a row's next notification may show, in this controller's own account's workers: a
 * replaced controller recomputing after an account switch never decodes its rows in the new account's worker.
 * Pending/unresolved invites, left chats, blocked DM peers, unavailable block state, and blocked latest senders are
 * skipped both immediately and on deferred profile-URL arrival. A direct chat whose peer's picture MDK already stores
 * downloads nothing for that peer; [warmStoredNotificationPictures] decodes the stored copy instead (#6081).
 */
internal fun ChatsController.preWarmNotificationAvatars(
    item: ChatListItem,
    lockChecked: Boolean = false,
) {
    if (!lockChecked && !appState.notificationRemoteAvatarFetchAllowed()) return
    val blocks = appState.runtimeMirrors.blocks
    val eligibility = appState.chatListAvatarFetchEligibility(item, accountRef)
    if (eligibility.picturesWithheld) return
    val profiles =
        dev.ipf.whitenoise.android.media.MediaTrustDomain
            .publicProfiles(accountRef)
    val pictures = ChatPictures(appState, accountRef, item.group.groupIdHex)
    val allowConversationPreWarm: () -> Boolean = { pictures.allows(null) && mayPreWarm(item) }
    if (eligibility.allowConversationRemoteFetch && item.selectedAvatarAsset == null) {
        val conversationAvatar =
            ProfileSanitizer.protocolImageUrl(item.group.avatarUrl)
                ?: ProfileSanitizer.protocolImageUrl(item.projection?.avatarUrl)
        // A group's own picture here is its URL, whose host chooses the bytes, so it decodes single-use, and a
        // direct chat's peer picture is a published one.
        val groupUrl = GroupProjector.ownsGroupPicture(item)
        val domain = if (groupUrl) dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique else profiles
        AvatarImageLoader.preWarm(
            conversationAvatar,
            domain,
            item.avatarAccount,
            groupUrl,
            allowConversationPreWarm,
            allowRemoteFetch = appState::notificationRemoteAvatarFetchAllowed,
        )
        item.avatarAccount
            ?.takeUnless { blocks.isBlockedOrUnresolved(accountRef, it) }
            ?.let { appState.preWarmProfileAvatar(it, profiles, allowConversationPreWarm) }
    }
    // A group’s last sender may have posted days ago. Warm their picture only for an incoming notification.
    if (item.isDm() && !eligibility.peerBlocked) {
        item.latest
            ?.sender
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !blocks.isBlockedOrUnresolved(accountRef, it) }
            ?.takeUnless { it.equals(item.selectedPicturePeer(), ignoreCase = true) }
            ?.let { appState.preWarmProfileAvatar(it, profiles, allowConversationPreWarm) }
    }
}

/** Whether neither the app lock nor [item]'s row as it is now holds a picture back that waited to be warmed. */
private fun ChatsController.mayPreWarm(item: ChatListItem): Boolean {
    val group = item.group.groupIdHex
    val retained = chatRowsByGroup.pictureRow(chatRowKey(group))
    if (retained?.hasSelectedAvatar == true || retained?.withholdsPictures == true) return false
    val current = currentChatListItemForPreWarm(group) ?: item
    val peer = retained?.directPeer
    if (peer != null && !peer.equals(item.avatarAccount, true)) return false
    return appState.appLock.notificationActionsAllowed &&
        (peer == null || !appState.runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, peer)) &&
        appState.chatListAvatarFetchEligibility(current, accountRef).allowConversationRemoteFetch
}

internal fun ChatsController.firstFrameAvatarSeed(item: ChatListItem): ChatListAvatarSeed? {
    val owner = accountRef
    return firstFrameGroupAvatarSeed(item, owner, appState::avatarUrl)
}

/** Sorts projected rows with one draft snapshot and partitions active vs archived in a single pass. */
internal fun ChatsController.partitionProjectedChatListItems(
    projected: List<ChatListItem>,
    unreadAccountRef: String?,
    warmRowsLimit: Int,
): Pair<List<ChatListItem>, List<ChatListItem>> {
    val draftsByGroup = unreadAccountRef?.let(appState.draftStore::draftedAtSecondsSnapshot).orEmpty()
    val all =
        if (draftsByGroup.isEmpty()) {
            sortChatListItems(projected)
        } else {
            sortChatListItems(projected) { item -> draftsByGroup[item.group.groupIdHex] }
        }
    val visible = ArrayList<ChatListItem>(all.size)
    val archived = ArrayList<ChatListItem>()
    for (item in all) {
        if (item.group.archived) {
            archived.add(item.withoutListPicture())
        } else {
            val nextAvatar = if (visible.size < warmRowsLimit) firstFrameAvatarSeed(item) else null
            visible.add(if (item.firstFrameAvatar == nextAvatar) item else item.copy(firstFrameAvatar = nextAvatar))
        }
    }
    return visible to archived
}
