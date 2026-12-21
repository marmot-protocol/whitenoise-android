package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException

/** The aggregate eligibility used by the in-chat prompt. */
internal suspend fun ConversationController.readAccountDevicesActivation(): AccountDevicesActivationFfi? {
    val readiness = readAccountDevicesReadiness()
    return readiness?.activation
}

/** Whether this conversation can read and display readiness for the active account and runtime. */
internal fun ConversationController.ownsAccountDevicesRead(): Boolean =
    conversationAccountRef != null &&
        appState.activeAccountRef == conversationAccountRef &&
        appState.runtimeGeneration == conversationRuntimeGeneration

/** Reads MDK's group and account readiness for this conversation's still-active runtime. */
internal suspend fun ConversationController.readAccountDevicesReadiness(): AccountDevicesReadinessFfi? {
    val account = conversationAccountRef ?: return null
    val groupId = group.groupIdHex
    return runCatchingCancellable {
        appState.marmotIo { accountDevicesActivation(account, groupId) }
    }.getOrNull()?.takeIf {
        ownsAccountDevicesRead() && acceptsConversationActionOwner(account, groupId)
    }
}

/** A remote MLS commit can change eligibility while the display group record stays equal. */
internal fun MarmotEventFfi.isAccountDevicesEpochChange(
    account: String,
    groupId: String,
): Boolean =
    this is MarmotEventFfi.GroupEvent &&
        accountLabel == account &&
        groupIdHex.equals(groupId, ignoreCase = true) &&
        event is GroupEventKindFfi.EpochChanged

/** What MDK's advisory answer depends on here: it is read again whenever any part of this changes. */
internal fun ConversationController.accountDevicesRevision(): Any {
    val mutation = Triple(mutationInFlight, mutationPresentation.settledActions, lastMutationError)
    return Triple(accountDevicesGroupRevision, managementState, mutation)
}

/**
 * Turns on linked-device membership for this group in one admin commit that no member can undo. MDK checks
 * eligibility again when it commits, so a group that stopped being eligible is refused with MDK's reason and
 * nothing is sent. The change goes through the shared group-change admission, so a group still catching up asks the
 * user rather than failing.
 */
internal suspend fun ConversationController.enableAccountDevices(): Boolean =
    withMutationLockResult(false) {
        lastMutationError = null
        val account = conversationAccountRef ?: return@withMutationLockResult false
        runCatchingCancellable {
            appState.enableGroupAccountDevices(account, group.groupIdHex, conversationRuntimeGeneration)
            refreshManagementState()
            true
        }.onFailure {
            recordMutationFailure(
                title = R.string.toast_couldnt_enable_account_devices,
                operationCode = "GROUP_ACCOUNT_DEVICES_ENABLE",
                throwable = it,
                detail = accountDevicesRefusalDetail(it),
            )
        }.getOrDefault(false)
    }

/** Uses the same admission and native eligibility checks from chat details and the Devices status page. */
internal suspend fun WhiteNoiseAppState.enableGroupAccountDevices(
    account: String,
    groupId: String,
    runtime: Int,
) {
    withGroupCommitLock(account, groupId) {
        runGroupChange(
            account,
            groupId,
            stillWanted = { runtimeGeneration == runtime },
            actionLabel = R.string.group_account_devices_enable,
        ) {
            val admitted = isAdmittedGroupChange()
            marmotIo {
                // A retry that recorded consent must reach MDK to spend the one-attempt acknowledgement.
                if (!admitted && (activeAccountRef != account || runtimeGeneration != runtime)) {
                    throw CancellationException("Linked-device activation owner changed")
                }
                enableAccountDevices(account, groupId)
            }
        }
    }
    LinkedDeviceNotices.shared(appContext).chatsOpened()
}

/**
 * The detail for a failed enable: MDK's own reason when it refused the activation, otherwise the generic retry
 * copy. The reason is the same aggregate answer the advisory read gives.
 */
internal fun accountDevicesRefusalDetail(error: Throwable): AppText {
    val reason = (error as? MarmotKitException.AccountDevicesActivationRefused)?.reason
    return AppText.Resource(reason?.let(::accountDevicesActivationReason) ?: R.string.error_try_again)
}

/**
 * The sentence for why a group cannot take linked devices yet, or null where no sentence applies: an eligible group
 * is offered the action, an enabled one says so on its own row, and a member who is not an admin is told nothing,
 * because MDK tells a non-admin nothing more.
 */
internal fun accountDevicesActivationReason(activation: AccountDevicesActivationFfi): Int? =
    when (activation) {
        AccountDevicesActivationFfi.ELIGIBLE,
        AccountDevicesActivationFfi.NOT_ADMIN,
        AccountDevicesActivationFfi.ALREADY_ENABLED,
        -> null
        AccountDevicesActivationFfi.LEGACY_GROUP -> R.string.group_account_devices_legacy
        AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE -> R.string.group_account_devices_members_need_update
        AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT -> R.string.group_account_devices_need_replacement
        AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED -> R.string.group_account_devices_limit
    }
