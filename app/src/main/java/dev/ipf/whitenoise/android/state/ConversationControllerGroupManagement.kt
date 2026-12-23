package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector

/**
 * Set the per-group disappearing-message retention. `0` disables it; any
 * positive value is the NIP-40 expiration the engine applies to outgoing
 * kind:445 events. The timer's row shows the new value at once. The group
 * itself keeps the confirmed one until the change succeeds, so nothing
 * expires because of a timer that may still fail.
 */
suspend fun ConversationController.updateMessageRetention(disappearingMessageSecs: ULong): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        // Stay bound to the conversation's account (like every other mutation
        // here); activeAccountRef could shift if the user switches accounts
        // before this completes, sending the retention change to the wrong store.
        val account = conversationAccountRef ?: return@withMutationLockResult false
        runCatchingCancellable {
            whileShowing(PendingGroupEdit(retentionSeconds = disappearingMessageSecs)) {
                commitMessageRetention(account, disappearingMessageSecs)
            }
            appState.retentionWakes.invalidate()
            val previousRetention = group.disappearingMessageSecs
            group = group.copy(disappearingMessageSecs = disappearingMessageSecs)
            // The engine prunes plaintext older than the new window during the
            // call above. Reload the open timeline so the admin who just set
            // the timer sees the pruned state immediately, instead of only
            // after leaving and re-entering the chat. The retention change has
            // already succeeded, so a refresh failure must NOT flip this to a
            // failure toast — log it and fall back to an in-memory re-filter.
            runCatchingCancellable { refreshCurrentTimeline(account) }
                .onFailure { refreshError ->
                    if (BuildConfig.DEBUG) Log.w("DMConversation", "retention refresh failed", refreshError)
                    publishTimelineFromIndexes()
                }
            // No success banner: the header timer and the timeline's system row already show the new
            // setting, and a banner here covered the chat header right after the sheet closed.
            true
        }.onFailure {
            recordMutationFailure(R.string.toast_couldnt_update_disappearing, "GROUP_RETENTION_UPDATE", it)
        }.getOrDefault(false)
    }

/** Commits the timer with the existing group-change admission flow, which can ask the user first. */
private suspend fun ConversationController.commitMessageRetention(
    account: String,
    seconds: ULong,
) = appState.withGroupCommitLock(account, group.groupIdHex) {
    appState.runGroupChange(
        account,
        group.groupIdHex,
        actionLabel = R.string.disappearing_messages,
        retentionSeconds = seconds,
    ) {
        appState.marmotIo { updateMessageRetention(account, group.groupIdHex, seconds) }
    }
}

/** Cancel the durable leave for the bound account, then read membership from MDK. */
internal suspend fun ConversationController.cancelBlockedLeave(): Boolean =
    withMutationLockResult(false) {
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val groupId = group.groupIdHex
        if (!ownsBlockedLeaveAction(account, groupId) || !canCancelBlockedLeave) return@withMutationLockResult false
        lastMutationError = null
        val result = runCatchingCancellable { cancelNativeBlockedLeave(account, groupId) }
        if (!ownsBlockedLeaveAction(account, groupId) || result.getOrNull() == false) {
            return@withMutationLockResult false
        }
        // MDK can durably cancel before its membership projection is updated.
        // Read back even after a native error or an already-cancelled request.
        refreshManagementState()
        if (!ownsBlockedLeaveAction(account, groupId)) return@withMutationLockResult false
        val stayed = isSelfMember && !showsBlockedLeave && !group.leaveRequestPending
        if (!stayed) {
            result.exceptionOrNull()?.let {
                recordMutationFailure(R.string.toast_couldnt_cancel_leave, "GROUP_CANCEL_LEAVE", it)
            }
        }
        stayed
    }

/** Details and capabilities share one native frontier; later group updates supersede this read. */
suspend fun ConversationController.refreshManagementState(): Boolean {
    val account = conversationAccountRef ?: return false
    var applied = false
    val requestToken = managementStateLifetime.advance()
    val authorityEpoch = mutationPresentation.groupAuthorityEpoch
    val rosterGeneration = memberRosterRefreshGeneration.capture()
    val runtimeGeneration = appState.runtimeGeneration
    val groupId = group.groupIdHex
    val activeAccount = appState.activeAccountRef
    val startingGroup = group
    runCatchingCancellable {
        groupSnapshotReader(account, groupId)
    }.onSuccess { refreshed ->
        managementStateLifetime.runIfCurrent(requestToken) {
            val staleRead =
                !ownsCurrentMemberRead(rosterGeneration, runtimeGeneration) ||
                    mutationPresentation.groupAuthorityEpoch != authorityEpoch
            val changedOwner = group != startingGroup || appState.activeAccountRef != activeAccount
            val wrongTarget =
                !refreshed.details.group.groupIdHex
                    .equals(groupId, ignoreCase = true) ||
                    !refreshed.managementState.myAccountIdHex.equals(conversationAccountIdHex, ignoreCase = true) ||
                    !matchesConversation(account, groupId)
            if (staleRead || changedOwner || wrongTarget) return@runIfCurrent
            applied = applyManagementSnapshot(account, refreshed.details, refreshed.managementState)
        }
    }.onFailure {
        if (BuildConfig.DEBUG) Log.w("DMConversation", "management state refresh failed", it)
    }
    return applied
}

/** Install and require the lifecycle component in one admin commit. */
suspend fun ConversationController.enableGroupDisbanding(): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        runCatchingCancellable {
            appState.withGroupCommitLock(account, group.groupIdHex) {
                val result =
                    appState.runGroupChange(
                        account,
                        group.groupIdHex,
                        actionLabel = R.string.group_disband_enable_action,
                    ) {
                        appState.marmotIo { enableGroupDisbanding(account, group.groupIdHex) }
                    }
                applyMutationDetails(account, result.details)
            }
            refreshManagementState()
            true
        }.onFailure {
            recordMutationFailure(R.string.toast_couldnt_enable_disbanding, "GROUP_DISBAND_ENABLE", it)
        }.getOrDefault(false)
    }

/**
 * Durably accept the irreversible disband. Completion converges through
 * normal group-state updates; the request itself survives restarts.
 */
suspend fun ConversationController.disbandGroup(): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        runCatchingCancellable {
            appState.withGroupCommitLock(account, group.groupIdHex) {
                appState.runGroupChange(account, group.groupIdHex, actionLabel = R.string.group_disband_action) {
                    appState.marmotIo { disbandGroup(account, group.groupIdHex) }
                }
            }
            refreshManagementState()
            true
        }.onFailure {
            recordMutationFailure(R.string.toast_couldnt_disband, "GROUP_DISBAND", it)
        }.getOrDefault(false)
    }

/** Clear a failed disband request so the action can be retried. */
suspend fun ConversationController.acknowledgeDisbandFailure(): Boolean =
    withMutationLockResult(false) {
        val account = conversationAccountRef ?: return@withMutationLockResult false
        runCatchingCancellable {
            appState.marmotIo { acknowledgeDisbandFailure(account, group.groupIdHex) }
            refreshManagementState()
            true
        }.onFailure {
            if (BuildConfig.DEBUG) Log.w("DMConversation", "acknowledge disband failure failed", it)
        }.getOrDefault(false)
    }

/**
 * Leave the open conversation. [displayName], when non-blank, selects the
 * named success snackbar ("Left <name>") the group-settings Leave action
 * wants (#416); callers without a display name (e.g. the conversation
 * overflow) fall back to the generic "Left chat" copy.
 */
suspend fun ConversationController.leaveGroup(displayName: String? = null): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        val activeAccountIdHex = conversationAccountIdHex
        // Decide the leave from a live roster read rather than the in-memory
        // `members` count, which can be stale (#811). If the roster is just
        // you there is no one to coordinate an MLS commit with, so bypass the
        // sole-admin transfer gate and dissolve the group with local cleanup.
        val liveMembers =
            runCatchingCancellable { appState.marmotIo { groupMembers(account, group.groupIdHex) } }
                .getOrNull()
        val liveMemberCount = liveMembers?.let(GroupProjector::uniqueMemberCount) ?: memberCount
        val soleMember =
            GroupProjector.shouldDissolveAsSoleMember(
                liveMembers,
                activeAccountIdHex,
            )
        if (!soleMember && !GroupProjector.canLeaveGroup(group, activeAccountIdHex, liveMemberCount)) {
            appState.present(R.string.toast_make_another_admin_before_leaving, R.string.toast_group_needs_admin)
            return@withMutationLockResult false
        }
        var demotedBeforeLeave = false
        runCatchingCancellable {
            val left =
                appState.withGroupCommitLock(account, group.groupIdHex) {
                    leaveWithRoster(account, soleMember, activeAccountIdHex) { demotedBeforeLeave = true }
                }
            if (!left) return@runCatchingCancellable false
            appState.removeComposerExpansionForGroup(account, group.groupIdHex)
            // Latch the local read-only state before the
            // synchronous snapshot drop so any subsequent
            // authoritative roster round-trip that still
            // sees the engine pre-eviction cannot re-add self and re-enable
            // the composer / restore the full member count (issue #787).
            recordSelfLeft(settledDeparture = false)
            // Drop self from the cached member snapshot synchronously so
            // re-opening the just-left group seeds a roster without self
            // and renders the disabled notice immediately, instead of
            // flashing the active composer (issue #545). The subscription's
            // markActiveAccountRemovedFromMembers() may not fire before the
            // UI navigates back and disposes this controller, so this is the
            // authoritative invalidation.
            appState.removeActiveAccountFromGroupMemberSnapshot(account, group.groupIdHex)
            // Flip the chat-list row to its left state too: the engine
            // pushes no chat-list update for a self-leave, and the
            // chat-list controller's removedGroupIds/memberCache (which
            // drive the row's left state) are only updated by its own
            // leaveGroup, not this Details path — so without this the row
            // stays active until the next bind (issue #767).
            appState.attachedChatList.markGroupLeftOnChatList(account, group.groupIdHex)
            val name = displayName?.takeIf { it.isNotBlank() }
            if (name != null) {
                presentConversationTransient(AppText.Resource(R.string.toast_left_named, listOf(name)))
            } else {
                presentConversationTransient(R.string.toast_left_chat)
            }
            true
        }.getOrElse {
            recordMutationFailure(
                if (demotedBeforeLeave) {
                    R.string.toast_demoted_but_couldnt_leave
                } else {
                    R.string.toast_couldnt_leave_chat
                },
                if (demotedBeforeLeave) "GROUP_LEAVE_AFTER_DEMOTE" else "GROUP_LEAVE",
                it,
            )
            false
        }
    }

/**
 * Archive or restore this conversation with a presentation-only optimistic
 * intent: the conversation surfaces and the bound chat-list row acknowledge
 * the accepted action before the engine commit starts or waits behind the
 * group commit lock. MDK stays authoritative — success settles into the
 * returned group in the same frame the intent retires, while failure or
 * cancellation clears only the matching intent so the newest authoritative
 * projection shows through instead of a captured snapshot. The mutation
 * lock drops repeated taps while one logical mutation is in flight, so no
 * duplicate commits or conflicting overlays can start.
 */
suspend fun ConversationController.setArchived(archived: Boolean): Boolean =
    mutationPresentation.runIfIdle(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@runIfIdle false
        val groupIdHex = group.groupIdHex
        val intent = mutationPresentation.beginArchive(archived)
        val chatListIntent = appState.attachedChatList.beginChatListArchiveIntent(account, groupIdHex, archived)
        val authorityEpochBefore = mutationPresentation.groupAuthorityEpoch
        try {
            runCatchingCancellable {
                appState.withGroupCommitLock(account, groupIdHex) {
                    val updated = groupArchivedUpdater(account, groupIdHex, archived)
                    // A newer authoritative application (subscription update
                    // or details round-trip) that landed while this commit
                    // was in flight wins over the late success; the engine's
                    // own archive-change event reconverges the projection.
                    if (mutationPresentation.groupAuthorityEpoch == authorityEpochBefore) {
                        if (mutationPresentation.ownsCurrentPresentation()) group = updated
                        appState.attachedChatList.applyLocalGroupUpdate(updated, account)
                    }
                }
                presentConversationTransient(
                    if (archived) R.string.toast_chat_archived else R.string.toast_chat_restored,
                )
                true
            }.onFailure {
                recordMutationFailure(R.string.toast_couldnt_update_chat, "GROUP_ARCHIVE_UPDATE", it)
            }.getOrDefault(false)
        } finally {
            // Identity-compared so a newer action's intent is never cleared
            // by an older completion, and account/group switches (which
            // rebind the chat list) cannot receive this stale settle.
            mutationPresentation.finishArchive(intent)
            appState.attachedChatList.finishChatListArchiveIntent(account, groupIdHex, chatListIntent)
        }
    }

suspend fun ConversationController.deleteGroupLocal(): Boolean =
    runLocalGroupRemoval(R.string.toast_couldnt_delete_chat, "GROUP_LOCAL_DELETE") { account ->
        appState.deleteGroupLocalWithClientCleanup(account, group.groupIdHex)
        R.string.toast_chat_deleted_local
    }

/**
 * Confirmed local abandonment (#3310) of this DM or group: MDK 0.10.0's forget behind the durable cleanup
 * journal. It sends no leave, admin change or disband, so a refused handover or an absent peer cannot block it.
 */
suspend fun ConversationController.forgetGroupLocal(): Boolean {
    val dm = isDm
    val failure = if (dm) R.string.toast_couldnt_delete_chat else R.string.toast_couldnt_reset_group
    return runLocalGroupRemoval(failure, "GROUP_LOCAL_RESET") { account ->
        val runtime = appState.runtimeGeneration
        val reset =
            appState.forgetGroupLocalWithClientCleanup(account, group.groupIdHex) {
                conversationAccountRef == account &&
                    appState.runtimeGeneration == runtime &&
                    !appState.signOutInProgress &&
                    !appState.wipeInProgress
            }
        when {
            !reset && dm -> R.string.toast_chat_already_abandoned
            !reset -> R.string.toast_group_reset_already_waiting
            dm -> R.string.toast_chat_deleted_local
            else -> R.string.toast_group_reset_done
        }
    }
}
