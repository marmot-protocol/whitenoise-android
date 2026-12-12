package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.sync.withLock

/** MDK's device-management reads and edits for one runtime, so tests can stand in for the native library. */
internal interface LinkedDeviceManagementNative {
    suspend fun renameLinkedDevice(
        accountRef: String,
        slotIdHex: String,
        label: String,
    )

    suspend fun updateLinkedDeviceSettings(
        accountRef: String,
        slotIdHex: String,
        patch: LinkedDeviceSettingsPatch,
    )

    suspend fun removeLinkedDevice(
        accountRef: String,
        slotIdHex: String,
    )

    suspend fun removedDeviceLeftoverChats(accountRef: String): UInt

    suspend fun chatsClosedToLinkedDevices(accountRef: String): List<ChatClosedToLinkedDevicesFfi>

    suspend fun keyPackageRefreshOverdue(accountRef: String): Boolean

    suspend fun repairNeedsConfirmation(accountRef: String): Boolean

    suspend fun resetDeviceGroupForRepair(accountRef: String)
}

/** One edit of a device's settings; null fields keep the roster's current value in MDK. */
internal data class LinkedDeviceSettingsPatch(
    val addToAllChats: Boolean? = null,
    val bringHistory: Boolean? = null,
    val keepWhileInactive: Boolean? = null,
)

/** The two chat counts MDK reports beside the roster; null until read. Neither count has a change event. */
internal data class LinkedDeviceChatCounts(
    val closedToLinkedDevices: Int? = null,
    val holdingRemovedDevice: Int? = null,
)

/** A management action the user started, so the screen can show which is running. */
internal enum class LinkedDeviceAction {
    Rename,
    Settings,
    Remove,
    Repair,
}

/** Why MDK did not make a device change; [Busy] and [LinkPending] map to specific retry advice. */
internal sealed interface LinkedDeviceActionFailure {
    val action: LinkedDeviceAction

    data class Busy(
        override val action: LinkedDeviceAction,
    ) : LinkedDeviceActionFailure

    data class LinkPending(
        override val action: LinkedDeviceAction,
    ) : LinkedDeviceActionFailure

    data class Other(
        override val action: LinkedDeviceAction,
        val cause: Throwable,
    ) : LinkedDeviceActionFailure
}

private const val DEVICE_GROUP_REFUSED_PREFIX = "device group refused: "

/** MDK's reason for refusing a device-group change, or null when [error] is some other failure. */
internal fun deviceGroupRefusal(error: Throwable): String? =
    (error as? MarmotKitException.Runtime)
        ?.details
        ?.takeIf { it.startsWith(DEVICE_GROUP_REFUSED_PREFIX) }
        ?.removePrefix(DEVICE_GROUP_REFUSED_PREFIX)

/** Sorts a failed [action] into the advice the screen gives for it. */
internal fun linkedDeviceActionFailure(
    action: LinkedDeviceAction,
    error: Throwable,
): LinkedDeviceActionFailure =
    when (deviceGroupRefusal(error)) {
        "device_group_busy" -> LinkedDeviceActionFailure.Busy(action)
        "device_link_pending" -> LinkedDeviceActionFailure.LinkPending(action)
        else -> LinkedDeviceActionFailure.Other(action, error)
    }

/**
 * Edits one account's linked devices through MDK and mirrors the facts shown beside the roster.
 * One action runs at a time; late results after [retire] or an ownership change are dropped.
 */
@Stable
internal class LinkedDeviceManagementController(
    accountRef: String,
    private val native: LinkedDeviceManagementNative,
    owns: () -> Boolean = { true },
) : RetirableAccountOwner<LinkedDeviceAction, LinkedDeviceActionFailure>(accountRef, owns) {
    var closedChats by mutableStateOf<List<ChatClosedToLinkedDevicesFfi>?>(null)
        private set

    private var holdingRemovedDevice by mutableStateOf<Int?>(null)

    val counts: LinkedDeviceChatCounts
        get() = LinkedDeviceChatCounts(closedChats?.size, holdingRemovedDevice)

    var keyPackageRefreshOverdue by mutableStateOf(false)
        private set

    var repairNeedsConfirmation by mutableStateOf(false)
        private set

    override fun mapFailure(
        action: LinkedDeviceAction,
        error: Throwable,
    ): LinkedDeviceActionFailure = linkedDeviceActionFailure(action, error)

    /** Re-reads chat counts and flags; a failed read keeps the value already shown. */
    override suspend fun refresh() {
        reads.withLock {
            val closed = read { native.chatsClosedToLinkedDevices(accountRef) }
            val leftover = read { native.removedDeviceLeftoverChats(accountRef).toInt() }
            val overdue = read { native.keyPackageRefreshOverdue(accountRef) }
            val unconfirmed = read { native.repairNeedsConfirmation(accountRef) }
            if (!current) return
            if (closed != null) closedChats = closed
            if (leftover != null) holdingRemovedDevice = leftover
            if (overdue != null) keyPackageRefreshOverdue = overdue
            if (unconfirmed != null) repairNeedsConfirmation = unconfirmed
        }
    }

    /** Re-reads for this account's roster, overdue flag or group epoch changes. */
    suspend fun onEvent(event: MarmotEventFfi) {
        val mine =
            when (event) {
                is MarmotEventFfi.LinkedDevicesChanged -> event.accountLabel == accountRef
                is MarmotEventFfi.KeyPackageRefreshOverdueChanged -> event.accountLabel == accountRef
                is MarmotEventFfi.GroupEvent ->
                    event.accountLabel == accountRef && event.event is GroupEventKindFfi.EpochChanged
                else -> false
            }
        if (mine) refresh()
    }

    suspend fun rename(
        slotIdHex: String,
        label: String,
    ) = act(LinkedDeviceAction.Rename) { native.renameLinkedDevice(accountRef, slotIdHex, label) }

    suspend fun updateSettings(
        slotIdHex: String,
        patch: LinkedDeviceSettingsPatch,
    ) = act(LinkedDeviceAction.Settings) { native.updateLinkedDeviceSettings(accountRef, slotIdHex, patch) }

    suspend fun remove(slotIdHex: String) {
        act(LinkedDeviceAction.Remove) { native.removeLinkedDevice(accountRef, slotIdHex) }
    }

    /** Returns true only once the original group has been discarded and a fresh KeyPackage published. */
    suspend fun resetForRepair(): Boolean {
        var completed = false
        act(LinkedDeviceAction.Repair) {
            native.resetDeviceGroupForRepair(accountRef)
            completed = true
        }
        return current && completed
    }
}
