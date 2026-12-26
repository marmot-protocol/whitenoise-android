package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R

/** Neither a disbanded group nor a predecessor awaiting its successor can accept mutations. */
internal val AppGroupRecordFfi.isRetired: Boolean
    get() = disbanded || reinitialized

/** The chat list and roster can project retirement before the full group record arrives. */
internal val GroupLifecycleStateFfi.isRetired: Boolean
    get() =
        when (this) {
            GroupLifecycleStateFfi.DISBANDED, GroupLifecycleStateFfi.REINITIALIZED -> true
            GroupLifecycleStateFfi.STABLE,
            GroupLifecycleStateFfi.PENDING_PUBLISH,
            GroupLifecycleStateFfi.MERGING,
            GroupLifecycleStateFfi.RECOVERING,
            GroupLifecycleStateFfi.UNRECOVERABLE,
            -> false
        }

/**
 * Dismissal permanently gives up the pending successor on this device, so bind it to the reviewed group. A failure is
 * presented only while [reportsFailure] says the screen that asked is still in view.
 */
internal suspend fun ConversationController.dismissMissingSuccessor(
    reviewed: AppGroupRecordFfi,
    reportsFailure: () -> Boolean = { true },
    dismiss: suspend (String, String) -> Unit = { account, id ->
        appState.marmotIo { dismissReinitSuccessorNotice(account, id) }
    },
) {
    val account = boundAccountRef
    if (account == null || !ownsRetainedForegroundPresentation || !group.canDismissMissingSuccessor(reviewed)) return
    val result = runCatchingCancellable { dismiss(account, reviewed.groupIdHex) }
    if (!ownsRetainedForegroundPresentation || !group.canDismissMissingSuccessor(reviewed)) return
    result.fold(
        onSuccess = {
            applyGroupState(group.copy(successorStatus = ReInitSuccessorStatusFfi.DISMISSED))
        },
        onFailure = { failure ->
            if (reportsFailure()) {
                val title = R.string.group_commit_refusal_dismiss_failed
                appState.presentFailure(title, "DISMISS_SUCCESSOR_NOTICE", failure)
            }
        },
    )
}

/** A moved, replaced, or already acknowledged chat invalidates the outstanding confirmation. */
internal fun AppGroupRecordFfi.canDismissMissingSuccessor(reviewed: AppGroupRecordFfi): Boolean =
    reinitialized &&
        successorStatus == ReInitSuccessorStatusFfi.NOT_RECEIVED &&
        reviewed.reinitialized &&
        reviewed.successorStatus == ReInitSuccessorStatusFfi.NOT_RECEIVED &&
        groupIdHex == reviewed.groupIdHex &&
        successorGroupIdHex == reviewed.successorGroupIdHex

/**
 * A late roster or stream snapshot cannot revive a retired group or undo a local acknowledgement.
 * A verified successor always has its own group id and gets its own lifecycle.
 */
internal fun AppGroupRecordFfi.retainUpgrade(previous: AppGroupRecordFfi?): AppGroupRecordFfi {
    if (previous?.reinitialized != true || groupIdHex != previous.groupIdHex) return this
    val status =
        when {
            previous.successorStatus == ReInitSuccessorStatusFfi.DISMISSED -> previous.successorStatus
            successorStatus == null -> previous.successorStatus
            else -> successorStatus
        }
    return copy(
        reinitialized = true,
        successorGroupIdHex = successorGroupIdHex ?: previous.successorGroupIdHex,
        successorStatus = status,
    )
}
