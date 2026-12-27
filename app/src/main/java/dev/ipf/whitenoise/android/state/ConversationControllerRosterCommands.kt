package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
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

/**
 * Reports a failure through [inConversation] while its account and group are in view, otherwise app-wide with its group
 * named. A closed chat leaves nothing on screen to say which group failed, unless the same group is open again.
 */
internal fun ConversationController.reportRosterFailure(
    owner: GroupRosterQueueOwner,
    @StringRes title: Int,
    inViewOverride: (() -> Boolean)? = null,
    inConversation: () -> Unit,
) {
    val groupInView =
        inViewOverride?.invoke()
            ?: appState.conversationControllers.isConversationRouteOpen(owner.accountRef, group.groupIdHex) {
                !rosterAuthorityClosed || mountedSuccessor(owner) != null
            }
    if (ownsRosterChange(owner) && groupInView) inConversation() else reportHiddenRosterFailure(owner, title)
}

/** Reports a failure app-wide with its group and account named, as neither has to be on screen. */
internal fun ConversationController.reportHiddenRosterFailure(
    owner: GroupRosterQueueOwner,
    @StringRes title: Int,
) {
    val name = this.title(notificationGroupTitleCopy(appState.appContext))
    appState.reportHiddenMemberChangeFailure(owner.accountRef, title, listOf(name)) { keepsRosterChange(owner) }
}

/**
 * Reports a change that ended at MDK's consent question. The user's own choice to wait needs no notice, whatever
 * happened to the account since. A question withdrawn before the user could decide does.
 */
internal fun ConversationController.reportUnconsentedRosterChange(
    owner: GroupRosterQueueOwner,
    @StringRes title: Int,
    declined: GroupChangeDeclinedException,
) {
    if (declined.withdrawn) reportHiddenRosterFailure(owner, title)
}

/**
 * Repeated caution attempts reuse the exact reviewed targets, and never acknowledge once [mayAsk] says that the account
 * left view. A teardown or switch that interrupts the recheck makes [mayAsk] pause the change.
 */
internal suspend fun ConversationController.recheckQueuedRosterConsent(
    owner: GroupRosterQueueOwner,
    mayAsk: () -> Boolean,
    valid: suspend ConversationController.() -> Boolean,
): Boolean {
    val stillValid =
        if (mayAsk()) {
            withRosterChangeAuthority<Boolean?>(owner, refresh = true, unavailable = null, block = valid)
        } else {
            null
        }
    val ok = stillValid == true && mayAsk()
    if (!ok && mayAsk()) throw QueuedRosterChangedException(unread = stillValid == null)
    return ok
}

/** Whether this controller can no longer read its group: its route closed or its account left view. */
internal val ConversationController.rosterAuthorityClosed: Boolean
    get() = controllerCleared || isAccountTeardownRequested()

/** Another mounted controller of [owner]'s group that can still read it, or null. */
private fun ConversationController.mountedSuccessor(owner: GroupRosterQueueOwner): ConversationController? =
    appState.conversationControllers.newestMatching(owner.accountRef, group.groupIdHex)?.takeIf {
        it !== this && !it.rosterAuthorityClosed && it.maySendRosterChange(owner)
    }

/** Supplies current group authority under the commit lock, including after the route closes or the account changes. */
internal suspend fun <T> ConversationController.withRosterChangeAuthority(
    owner: GroupRosterQueueOwner,
    refresh: Boolean,
    unavailable: T,
    block: suspend ConversationController.() -> T,
): T {
    val stillWanted = { maySendRosterChange(owner) }
    val visit = appState.accountSwitchHandoff.capture()
    return when {
        !stillWanted() -> unavailable
        !rosterAuthorityClosed && (!refresh || refreshRosterAuthority(stillWanted)) -> block()
        // A visit change retires the read, but the confirmed action still belongs to its original account.
        (rosterAuthorityClosed || !appState.accountSwitchHandoff.isCurrent(visit)) && stillWanted() ->
            withReplacementRosterAuthority(owner, stillWanted, unavailable, block)
        else -> unavailable
    }
}

/**
 * Supplies authority for a change that is about to be sent, or null when the roster cannot be read. A teardown or a
 * new runtime generation that interrupted the read says nothing about the change, so the attempt starts over.
 */
internal suspend fun <T : Any> ConversationController.withStartingRosterAuthority(
    owner: GroupRosterQueueOwner,
    refresh: Boolean,
    block: suspend ConversationController.() -> T?,
): T? {
    val generation = appState.runtimeGeneration
    val result = withRosterChangeAuthority(owner, refresh, null, block)
    if (result == null && mayStartRosterChange(owner) && appState.runtimeGeneration != generation) {
        throw MemberChangePausedException()
    }
    return result
}

/** A mounted successor may supply authority. A disposed controller falls back to one temporary reader. */
private suspend fun <T> ConversationController.withReplacementRosterAuthority(
    owner: GroupRosterQueueOwner,
    stillWanted: () -> Boolean,
    unavailable: T,
    block: suspend ConversationController.() -> T,
): T {
    val mounted = mountedSuccessor(owner)
    if (mounted != null && mounted.refreshRosterAuthority(stillWanted)) return mounted.block()
    return if (mounted != null && !mounted.rosterAuthorityClosed) {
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
