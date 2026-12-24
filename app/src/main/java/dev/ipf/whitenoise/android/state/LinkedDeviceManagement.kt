package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.withLock

/** MDK's device-management reads and edits for one runtime, so tests can stand in for the native library. */
internal interface LinkedDeviceManagementNative {
    /** Renames the device in [slotIdHex]; an empty label clears the name. */
    suspend fun renameLinkedDevice(
        accountRef: String,
        slotIdHex: String,
        label: String,
    )

    /** Patches the device's settings; a null field keeps the roster's current value. */
    suspend fun updateLinkedDeviceSettings(
        accountRef: String,
        slotIdHex: String,
        patch: LinkedDeviceSettingsPatch,
    )

    /** Removes another of the account's devices from the device group and every chat. */
    suspend fun removeLinkedDevice(
        accountRef: String,
        slotIdHex: String,
    )

    /** How many of this device's chats still hold a device the account no longer has. */
    suspend fun removedDeviceLeftoverChats(accountRef: String): UInt

    /** Which of this device's chats cannot take another device, with the reason MDK reports. */
    suspend fun chatsClosedToLinkedDevices(accountRef: String): List<ChatClosedToLinkedDevicesFfi>

    /** Whether this device's KeyPackage refresh is overdue. */
    suspend fun keyPackageRefreshOverdue(accountRef: String): Boolean

    /** Whether a previously confirmed repair lost its native discard response. */
    suspend fun repairNeedsConfirmation(accountRef: String): Boolean

    /** Discards the local copy on confirmation and completes KeyPackage publication. */
    suspend fun resetDeviceGroupForRepair(accountRef: String)
}

/**
 * One edit of a device's settings. Only the field the user changed is set; MDK fills the others from the current
 * roster, so a toggle never restores another setting from a stale screen.
 */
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

    /** The device group has an earlier change in flight. */
    data class Busy(
        override val action: LinkedDeviceAction,
    ) : LinkedDeviceActionFailure

    /** The target's own link may still fail, so it cannot be removed yet. */
    data class LinkPending(
        override val action: LinkedDeviceAction,
        val slotIdHex: String?,
    ) : LinkedDeviceActionFailure

    /** Any other refusal or failure. */
    data class Other(
        override val action: LinkedDeviceAction,
        val cause: Throwable,
    ) : LinkedDeviceActionFailure
}

private const val DEVICE_GROUP_REFUSED_PREFIX = "device group refused: "

/**
 * MDK's reason for refusing a device-group change, or null when [error] is some other failure. MDK reports the
 * refusal as its runtime error with details `device group refused: <reason>`; this is the one place that reads it.
 */
internal fun deviceGroupRefusal(error: Throwable): String? =
    (error as? MarmotKitException.Runtime)
        ?.details
        ?.takeIf { it.startsWith(DEVICE_GROUP_REFUSED_PREFIX) }
        ?.removePrefix(DEVICE_GROUP_REFUSED_PREFIX)

/** Sorts a failed [action] into the advice the screen gives for it. */
internal fun linkedDeviceActionFailure(
    action: LinkedDeviceAction,
    error: Throwable,
    slotIdHex: String? = null,
): LinkedDeviceActionFailure =
    when (deviceGroupRefusal(error)) {
        "device_group_busy" -> LinkedDeviceActionFailure.Busy(action)
        "device_link_pending" -> LinkedDeviceActionFailure.LinkPending(action, slotIdHex)
        else -> LinkedDeviceActionFailure.Other(action, error)
    }

/**
 * Edits one account's linked devices through MDK and mirrors the facts shown beside the roster. MDK owns every
 * rule: this controller sends what the user chose and reports what MDK answered. The roster itself is re-read by
 * [DeviceLinkController] when MDK announces the change, so nothing here predicts the result of an edit.
 *
 * One action runs at a time; a second tap while one runs is dropped. An action started before [retire] still
 * finishes, and its failure is handed on; results that arrive after the account or runtime changed are dropped.
 */
@Stable
internal class LinkedDeviceManagementController(
    accountRef: String,
    private val native: LinkedDeviceManagementNative,
    owns: () -> Boolean = { true },
    actionScope: CoroutineScope? = null,
    onUnseenFailure: (LinkedDeviceActionFailure) -> Unit = {},
) : RetirableAccountOwner<LinkedDeviceAction, LinkedDeviceActionFailure>(
        accountRef,
        owns,
        actionScope,
        onUnseenFailure,
    ) {
    var closedChats by mutableStateOf<List<ChatClosedToLinkedDevicesFfi>?>(null)
        private set

    private var holdingRemovedDevice by mutableStateOf<Int?>(null)

    /** Both chat counts come from the same reads that supply the roster and reasons sheet. */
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

    /**
     * Re-reads both chat counts and the overdue-refresh flag. A failed read keeps the value already shown: a count
     * that could not be read is never reported as zero.
     */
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

    /** Re-reads for this account's roster, overdue flag or group epoch changes that can change the closed chats. */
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

    /** Renames a device. The name shown afterwards is the one MDK's roster returns, not the one typed. */
    suspend fun rename(
        slotIdHex: String,
        label: String,
    ) = act(LinkedDeviceAction.Rename) { native.renameLinkedDevice(accountRef, slotIdHex, label) }

    /** Changes one or more settings of a device, leaving the fields not named in [patch] to MDK. */
    suspend fun updateSettings(
        slotIdHex: String,
        patch: LinkedDeviceSettingsPatch,
    ) = act(LinkedDeviceAction.Settings) { native.updateLinkedDeviceSettings(accountRef, slotIdHex, patch) }

    /** Removes another device. MDK records the decision at once and lists the device as pending until it is done. */
    suspend fun remove(slotIdHex: String) {
        val action = LinkedDeviceAction.Remove
        act(action, failureFor = { linkedDeviceActionFailure(action, it, slotIdHex) }) {
            native.removeLinkedDevice(accountRef, slotIdHex)
        }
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
