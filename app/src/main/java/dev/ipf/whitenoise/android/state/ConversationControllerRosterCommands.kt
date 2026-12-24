package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R

/** Runs one admitted action while the app-owned roster queue retains its intent. */
internal suspend fun ConversationController.submitRosterChange(
    owner: GroupRosterQueueOwner,
    mutation: OptimisticGroupRosterMutation,
    onAdmitted: () -> Unit = {},
    execute: suspend (GroupRosterChangeTurn, refreshAuthority: Boolean) -> GroupRosterChangeResult,
): Boolean =
    try {
        appState.groupRosterChanges.submit(owner, mutation, onAdmitted, execute)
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

@Suppress("TooGenericExceptionCaught")
internal class QueuedRosterChangedException : IllegalStateException("Roster authority changed after consent")

/** Reports a failure through [inConversation] while its account is in view, otherwise app-wide with its group named. */
internal fun ConversationController.reportRosterFailure(
    owner: GroupRosterQueueOwner,
    @StringRes title: Int,
    inConversation: () -> Unit,
) {
    if (ownsRosterChange(owner)) {
        inConversation()
    } else if (maySendRosterChange(owner)) {
        val name = this.title(notificationGroupTitleCopy(appState.appContext))
        appState.presentHiddenMemberChangeFailure(owner.accountRef, title, listOf(name))
    }
}

/**
 * Reports a change that ended at MDK's consent question. In view the user chose to wait, which needs no notice. Out of
 * view the question was withdrawn before the change was made.
 */
internal fun ConversationController.reportUnconsentedRosterChange(
    owner: GroupRosterQueueOwner,
    @StringRes title: Int,
) = reportRosterFailure(owner, title) {}

/** Repeated caution attempts reuse the exact reviewed targets, and never acknowledge once the account left view. */
internal suspend fun ConversationController.recheckQueuedRosterConsent(
    owner: GroupRosterQueueOwner,
    valid: suspend ConversationController.() -> Boolean,
): Boolean {
    val stillValid =
        ownsRosterChange(owner) &&
            withRosterChangeAuthority(owner, refresh = true, unavailable = false, block = valid) &&
            ownsRosterChange(owner)
    if (!stillValid && ownsRosterChange(owner)) throw QueuedRosterChangedException()
    return stillValid
}

/** Whether this controller can no longer read its group: its route closed or its account left view. */
internal val ConversationController.rosterAuthorityClosed: Boolean
    get() = controllerCleared || isAccountTeardownRequested()

/** Supplies current group authority under the commit lock, including after the route closes or the account changes. */
internal suspend fun <T> ConversationController.withRosterChangeAuthority(
    owner: GroupRosterQueueOwner,
    refresh: Boolean,
    unavailable: T,
    retrySuperseded: Boolean = false,
    block: suspend ConversationController.() -> T,
): T {
    val stillWanted = { maySendRosterChange(owner) }
    return when {
        !stillWanted() -> unavailable
        !rosterAuthorityClosed && refreshRemovalAuthority(refresh, stillWanted, retrySuperseded) -> block()
        rosterAuthorityClosed && stillWanted() ->
            withReplacementRosterAuthority(owner, stillWanted, unavailable, retrySuperseded, block)
        else -> unavailable
    }
}

/** A mounted successor may supply authority. A disposed controller falls back to one temporary reader. */
private suspend fun <T> ConversationController.withReplacementRosterAuthority(
    owner: GroupRosterQueueOwner,
    stillWanted: () -> Boolean,
    unavailable: T,
    retrySuperseded: Boolean,
    block: suspend ConversationController.() -> T,
): T {
    val mounted =
        appState.conversationControllers.newestMatching(owner.accountRef, group.groupIdHex)?.takeIf {
            it !== this && !it.rosterAuthorityClosed && it.maySendRosterChange(owner)
        }
    if (mounted != null && mounted.refreshRemovalAuthority(true, stillWanted, retrySuperseded)) return mounted.block()
    return if (mounted != null && !mounted.rosterAuthorityClosed) {
        unavailable
    } else {
        withDetachedRosterAuthority(owner, stillWanted, unavailable, retrySuperseded, block)
    }
}

/** Reads authority without extending the lifetime of a closed route or creating a new runtime. */
private suspend fun <T> ConversationController.withDetachedRosterAuthority(
    owner: GroupRosterQueueOwner,
    stillWanted: () -> Boolean,
    unavailable: T,
    retrySuperseded: Boolean,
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
        if (detached.refreshRemovalAuthority(true, stillWanted, retrySuperseded)) detached.block() else unavailable
    } finally {
        detached.onCleared()
    }
}
