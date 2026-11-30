package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R

/** One active chat that cannot take this account's linked devices yet, with MDK's reason. */
internal data class ClosedChat(
    val groupIdHex: String,
    val title: String?,
    val activation: AccountDevicesActivationFfi,
)

/**
 * This device's active chats that cannot take linked devices yet, sorted by title and grouped by what each waits
 * for. Every reason is MDK's own per-chat answer; Android only groups and counts them.
 */
internal data class ClosedChatsBreakdown(
    val chats: List<ClosedChat> = emptyList(),
) {
    /** Chats where every member updated and this account is an admin, so it can allow linked devices now. */
    val ready: List<ClosedChat> get() = chats.filter { it.activation == AccountDevicesActivationFfi.ELIGIBLE }

    /** Chats waiting for a member to update, or for a member's device to be replaced or removed. */
    val waitingForMembers: Int
        get() =
            chats.count {
                it.activation == AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE ||
                    it.activation == AccountDevicesActivationFfi.DEVICES_NEED_REPLACEMENT ||
                    it.activation == AccountDevicesActivationFfi.DEVICE_LIMIT_EXCEEDED
            }

    /** Chats only another admin can open to linked devices. */
    val waitingForAdmin: Int get() = chats.count { it.activation == AccountDevicesActivationFfi.NOT_ADMIN }

    /** Chats too old ever to take linked devices. */
    val tooOld: Int get() = chats.count { it.activation == AccountDevicesActivationFfi.LEGACY_GROUP }

    /**
     * Of MDK's [closedCount], the chats that already allow linked devices yet cannot add another device of this
     * account now, because their relays cannot reach one or the account holds the most devices a chat allows. MDK
     * counts them but does not say which chats they are, so they are the count beyond the chats listed here.
     */
    fun cannotAddDevice(closedCount: Int): Int = (closedCount - chats.size).coerceAtLeast(0)
}

/** Whether [row] is a chat this account is actively in, the only kind that can take linked devices. */
internal fun ChatListRowFfi.activeForLinkedDevices(): Boolean =
    !pendingConfirmation &&
        selfMembership == SelfMembershipFfi.MEMBER &&
        lifecycleState != GroupLifecycleStateFfi.DISBANDED &&
        lifecycleState != GroupLifecycleStateFfi.UNRECOVERABLE

/**
 * Reads [account]'s active chats, archived ones included as in MDK's closed-chat count, and asks MDK, chat by chat,
 * whether each can take linked devices, keeping those that cannot yet. A chat whose answer could not be read is
 * left out rather than given a reason. Null when the chat list itself could not be read.
 */
internal suspend fun WhiteNoiseAppState.readClosedChats(account: String): ClosedChatsBreakdown? {
    val rows =
        runCatchingCancellable { marmotIo { chatList(account, includeArchived = true) } }.getOrNull() ?: return null
    val closed =
        rows.filter { it.activeForLinkedDevices() }.mapNotNull { row ->
            val activation =
                runCatchingCancellable { marmotIo { accountDevicesActivation(account, row.groupIdHex) } }.getOrNull()
            activation?.takeIf { it != AccountDevicesActivationFfi.ALREADY_ENABLED }?.let {
                ClosedChat(row.groupIdHex, row.title.ifBlank { row.groupName }.ifBlank { null }, it)
            }
        }
    return ClosedChatsBreakdown(closed.sortedBy { it.title?.lowercase() ?: "￿" })
}

/**
 * Allows linked devices in each of [groupIds] in turn, through the same group-change admission as a chat's own
 * details, which holds the chat's commit lock, so a chat still catching up asks the user first. MDK checks
 * eligibility again as it commits. The first failure is shown and ends the run, as does choosing to wait for a
 * chat, and the count of chats changed before it is returned.
 */
internal suspend fun WhiteNoiseAppState.allowLinkedDevicesIn(
    account: String,
    groupIds: List<String>,
): Int {
    var allowed = 0
    for (groupId in groupIds) {
        val outcome =
            try {
                runCatchingCancellable {
                    runGroupChange(account, groupId, actionLabel = R.string.group_account_devices_enable) {
                        marmotIo { enableAccountDevices(account, groupId) }
                    }
                }.exceptionOrNull()
            } catch (declined: GroupChangeDeclinedException) {
                // The user chose to wait for a chat still catching up: stop here, keeping what was allowed.
                declined
            }
        if (outcome != null) {
            if (outcome !is GroupChangeDeclinedException && activeAccountRef == account) {
                presentFailure(
                    R.string.toast_couldnt_enable_account_devices,
                    "GROUP_ACCOUNT_DEVICES_ENABLE",
                    outcome,
                    accountDevicesRefusalDetail(outcome),
                )
            }
            break
        }
        allowed++
    }
    if (allowed > 0) LinkedDeviceNotices.shared(appContext).chatsOpened()
    return allowed
}
