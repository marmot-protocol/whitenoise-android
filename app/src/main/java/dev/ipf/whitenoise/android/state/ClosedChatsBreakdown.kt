package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R

/** One active chat that cannot take this account's linked devices yet, with MDK's reason and whether it is archived. */
internal data class ClosedChat(
    val groupIdHex: String,
    val title: String?,
    val activation: AccountDevicesActivationFfi,
    val archived: Boolean = false,
)

/**
 * This device's active chats that cannot take linked devices yet, sorted by title and grouped by what each waits
 * for. Every reason is MDK's own per-chat answer; Android only groups and counts them.
 */
internal data class ClosedChatsBreakdown(
    val chats: List<ClosedChat> = emptyList(),
    val unreadable: Int = 0,
) {
    /**
     * Unarchived chats where every member updated and this account is an admin, so it can allow linked devices now.
     * Archived chats are left to their own details, so the irreversible bulk action never reaches a hidden chat.
     */
    val ready: List<ClosedChat>
        get() = chats.filter { it.activation == AccountDevicesActivationFfi.ELIGIBLE && !it.archived }

    /** Archived chats that are ready too, counted but never offered to the bulk action. */
    val readyArchived: Int
        get() = chats.count { it.activation == AccountDevicesActivationFfi.ELIGIBLE && it.archived }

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

    /** Of MDK's [closedCount], the chats beyond those listed here, which MDK counts but does not name. */
    private fun unlisted(closedCount: Int): Int = (closedCount - chats.size).coerceAtLeast(0)

    /**
     * Of MDK's [closedCount], the chats that already allow linked devices yet cannot add another device of this
     * account now, because their relays cannot reach one or the account holds the most devices a chat allows: the
     * unlisted ones, once every chat's answer was read. With an unread answer they may be that chat instead.
     */
    fun cannotAddDevice(closedCount: Int): Int = if (unreadable == 0) unlisted(closedCount) else 0

    /** Of MDK's [closedCount], the unlisted chats whose reason is unknown because a chat's answer could not be read. */
    fun unknown(closedCount: Int): Int = if (unreadable > 0) unlisted(closedCount) else 0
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
    var unreadable = 0
    val closed =
        rows.filter { it.activeForLinkedDevices() }.mapNotNull { row ->
            val activation =
                runCatchingCancellable { marmotIo { accountDevicesActivation(account, row.groupIdHex) } }.getOrNull()
            if (activation == null) unreadable++
            activation?.takeIf { it != AccountDevicesActivationFfi.ALREADY_ENABLED }?.let {
                ClosedChat(row.groupIdHex, row.title.ifBlank { row.groupName }.ifBlank { null }, it, row.archived)
            }
        }
    return ClosedChatsBreakdown(closed.sortedBy { it.title?.lowercase() ?: "\uFFFF" }, unreadable)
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
    try {
        allowEach(account, groupIds) { allowed++ }
    } finally {
        // Signalled for every confirmed change, even when the rest of the run is cancelled.
        if (allowed > 0) LinkedDeviceNotices.shared(appContext).chatsOpened()
    }
    return allowed
}

/** Allows linked devices in [groupIds] in turn, calling [onAllowed] after each change; see [allowLinkedDevicesIn]. */
private suspend fun WhiteNoiseAppState.allowEach(
    account: String,
    groupIds: List<String>,
    onAllowed: () -> Unit,
) {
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
        onAllowed()
    }
}
