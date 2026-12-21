package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.GroupPendingCommitFfi
import dev.ipf.marmotkit.MarmotEventFfi

/** Reads native delivery state off Main without treating an unavailable runtime as confirmation. */
internal suspend fun ConversationController.readGroupPendingCommit(
    account: String,
    groupIdHex: String,
): PendingCommitRead =
    runCatchingCancellable { appState.marmotIo { groupPendingCommit(account, groupIdHex) } }
        .fold(onSuccess = { pendingCommitRead(it, groupIdHex) }, onFailure = { PendingCommitRead.Failed })

/** Never presents a record belonging to another group, even if a native read returned one. */
internal fun pendingCommitRead(
    record: GroupPendingCommitFfi?,
    groupIdHex: String,
): PendingCommitRead.Known =
    PendingCommitRead.Known(
        record?.takeIf { it.groupIdHex.equals(groupIdHex, ignoreCase = true) },
    )

/** Rejects an account, chat, runtime, or teardown change before publishing an asynchronous answer. */
internal fun ConversationController.ownsGroupPendingCommitRead(
    account: String,
    groupIdHex: String,
    runtime: Int,
): Boolean =
    appState.activeAccountRef == account &&
        appState.runtimeGeneration == runtime &&
        conversationRuntimeGeneration == runtime &&
        acceptsConversationActionOwner(account, groupIdHex)

/**
 * Local mutations, applied group records and native group events can start or end the displayed pending change.
 * The settled-action count, not the in-flight flag, marks a mutation that starts and ends within one frame.
 */
internal fun ConversationController.groupPendingCommitRevision(): Any =
    listOf(
        accountDevicesGroupRevision,
        managementState,
        mutationPresentation.settledActions,
        mutationInFlight,
        lastMutationError,
        group,
    )

/** Recovery and both direct/queued give-up events wake the existing group-scoped convergence collector. */
internal fun MarmotEventFfi.isGroupPendingCommitChange(
    account: String,
    groupId: String,
): Boolean =
    this is MarmotEventFfi.GroupEvent &&
        accountLabel == account &&
        groupIdHex.equals(groupId, ignoreCase = true) &&
        (
            event is GroupEventKindFfi.PendingCommitRecovered ||
                event is GroupEventKindFfi.GroupChangeNotDelivered ||
                event is GroupEventKindFfi.QueuedIntentRefused
        )
