package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R

/** Runs one admitted action while the app-owned queue retains its intent. MDK may keep it, see [onStillSending]. */
internal suspend fun ConversationController.submitRosterChange(
    owner: GroupRosterQueueOwner,
    mutation: OptimisticGroupRosterMutation,
    onAdmitted: () -> Unit = {},
    onStillSending: () -> Unit = {},
    execute: suspend (GroupRosterChangeTurn, refreshAuthority: Boolean) -> GroupRosterChangeResult,
): Boolean =
    try {
        appState.groupRosterChanges.submit(owner, mutation, onAdmitted, onStillSending, execute)
    } finally {
        mutationPresentation.actionSettled()
    }

/** Keeps the existing exclusion with other group mutations and explains a rejected member confirmation. */
internal fun ConversationController.rosterAdmissionOwner(title: Int): GroupRosterQueueOwner? {
    val owner = currentRosterChangeOwner() ?: return null
    if (!ownsRosterChange(owner) || group.reinitialized || otherGroupMutationInFlight) return null
    lastMutationError = null
    if (!appState.groupRosterChanges.canAdmit(owner)) {
        appState.present(title, R.string.toast_group_member_changes_busy)
        return null
    }
    return owner
}

/** Stops a member change before it is sent: the group changed under it, or could not be read when [unread]. */
internal class QueuedRosterChangedException(
    val unread: Boolean = false,
) : IllegalStateException(if (unread) "Roster authority not read" else "Roster authority changed after consent")

/** Repeated caution attempts reuse the exact reviewed targets; only a current owner sees a late refusal. */
internal suspend fun ConversationController.recheckQueuedRosterConsent(
    owner: GroupRosterQueueOwner,
    valid: suspend ConversationController.() -> Boolean,
): Boolean {
    val stillValid = withRosterChangeAuthority<Boolean?>(owner, refresh = true, unavailable = null, block = valid)
    if (stillValid != true && ownsRosterChange(owner)) throw QueuedRosterChangedException(unread = stillValid == null)
    return stillValid == true
}

/** Supplies current group authority under the commit lock, including after the originating route closes. */
internal suspend fun <T> ConversationController.withRosterChangeAuthority(
    owner: GroupRosterQueueOwner,
    refresh: Boolean,
    unavailable: T,
    block: suspend ConversationController.() -> T,
): T {
    val stillWanted = { ownsRosterChange(owner) }
    return when {
        !stillWanted() -> unavailable
        !controllerCleared && (!refresh || refreshRosterAuthority(stillWanted)) -> block()
        controllerCleared && stillWanted() ->
            withReplacementRosterAuthority(owner, stillWanted, unavailable, block)
        else -> unavailable
    }
}

/** A mounted successor may supply authority. A disposed controller falls back to one temporary reader. */
private suspend fun <T> ConversationController.withReplacementRosterAuthority(
    owner: GroupRosterQueueOwner,
    stillWanted: () -> Boolean,
    unavailable: T,
    block: suspend ConversationController.() -> T,
): T {
    val mounted =
        appState.conversationControllers.newestMatching(owner.accountRef, group.groupIdHex)?.takeIf {
            it !== this && !it.controllerCleared && it.ownsRosterChange(owner)
        }
    if (mounted != null && mounted.refreshRosterAuthority(stillWanted)) return mounted.block()
    return if (mounted != null && !mounted.controllerCleared) {
        unavailable
    } else {
        withDetachedRosterAuthority(owner, stillWanted, unavailable, block)
    }
}

/** Reads authority without extending the lifetime of a closed route or creating a new runtime. */
private suspend fun <T> ConversationController.withDetachedRosterAuthority(
    owner: GroupRosterQueueOwner,
    stillWanted: () -> Boolean,
    unavailable: T,
    block: suspend ConversationController.() -> T,
): T {
    val detached =
        ConversationController(
            appState = appState,
            initialGroup = group,
            accountRefOverride = owner.accountRef,
            groupSnapshotReader = groupSnapshotReader,
            initialAdminInviteWriter = initialAdminInviteWriter,
            invitePlansReader = invitePlansReader,
        )
    return try {
        if (detached.refreshRosterAuthority(stillWanted)) detached.block() else unavailable
    } finally {
        detached.onCleared()
    }
}
