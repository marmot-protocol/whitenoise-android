package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesReasonFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Device edits go to MDK as the user chose them, and MDK's refusals are reported as what they are. */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkedDeviceManagementControllerTest {
    private class Native : LinkedDeviceManagementNative {
        val calls = mutableListOf<String>()
        var closed: suspend () -> List<ChatClosedToLinkedDevicesFfi> = { CLOSED_CHATS }
        var leftover: suspend () -> UInt = { 1u }
        var overdue: suspend () -> Boolean = { true }
        var edit: suspend () -> Unit = {}

        private suspend fun recordEdit(call: String) {
            calls += call
            edit()
        }

        override suspend fun renameLinkedDevice(
            accountRef: String,
            slotIdHex: String,
            label: String,
        ) = recordEdit("rename:$accountRef:$slotIdHex:$label")

        override suspend fun updateLinkedDeviceSettings(
            accountRef: String,
            slotIdHex: String,
            patch: LinkedDeviceSettingsPatch,
        ) = recordEdit("settings:$accountRef:$slotIdHex:$patch")

        override suspend fun removeLinkedDevice(
            accountRef: String,
            slotIdHex: String,
        ) = recordEdit("remove:$accountRef:$slotIdHex")

        override suspend fun removedDeviceLeftoverChats(accountRef: String): UInt = leftover()

        override suspend fun chatsClosedToLinkedDevices(accountRef: String) = closed()

        override suspend fun keyPackageRefreshOverdue(accountRef: String): Boolean = overdue()

        override suspend fun repairNeedsConfirmation(accountRef: String) = false

        override suspend fun resetDeviceGroupForRepair(accountRef: String) = recordEdit("repair:$accountRef")
    }

    private fun setup(
        owns: () -> Boolean = { true },
        configure: Native.() -> Unit = {},
    ): Pair<Native, LinkedDeviceManagementController> {
        val native = Native().apply(configure)
        return native to LinkedDeviceManagementController(ACCOUNT, native, owns = owns)
    }

    @Test
    fun aRefreshPublishesCountsAndTheOverdueFlag() =
        runTest {
            val (_, controller) = setup()
            controller.refresh()
            assertEquals(LinkedDeviceChatCounts(closedToLinkedDevices = 2, holdingRemovedDevice = 1), controller.counts)
            assertTrue(controller.keyPackageRefreshOverdue)
        }

    @Test
    fun aFailedCountReadKeepsTheLastValue() =
        runTest {
            val (native, controller) = setup()
            controller.refresh()
            native.closed = { throw MarmotKitException.TransportClosed() }
            native.leftover = { 4u }
            native.overdue = { throw MarmotKitException.TransportClosed() }
            controller.refresh()
            assertEquals(LinkedDeviceChatCounts(closedToLinkedDevices = 2, holdingRemovedDevice = 4), controller.counts)
            assertEquals(CLOSED_CHATS, controller.closedChats)
            assertTrue(controller.keyPackageRefreshOverdue)
        }

    @Test
    fun countsAreUnknownUntilRead() =
        runTest {
            val (_, controller) =
                setup {
                    closed = { throw MarmotKitException.TransportClosed() }
                    leftover = { throw MarmotKitException.TransportClosed() }
                }
            controller.refresh()
            assertEquals(LinkedDeviceChatCounts(), controller.counts)
        }

    @Test
    fun eachEditReachesItsNativeCall() =
        runTest {
            val (native, controller) = setup()
            val patch = LinkedDeviceSettingsPatch(keepWhileInactive = true)
            controller.rename("slot", "Desk")
            controller.updateSettings("slot", patch)
            controller.remove("slot")
            val repaired = controller.resetForRepair()
            val expected =
                listOf(
                    "rename:$ACCOUNT:slot:Desk",
                    "settings:$ACCOUNT:slot:$patch",
                    "remove:$ACCOUNT:slot",
                    "repair:$ACCOUNT",
                )
            assertEquals(expected, native.calls)
            assertTrue(repaired)
            assertNull(controller.failure)
        }

    @Test
    fun aPatchNamesOnlyTheChangedSetting() {
        val patch = LinkedDeviceSettingsPatch(bringHistory = false)
        assertNull(patch.addToAllChats)
        assertEquals(false, patch.bringHistory)
        assertNull(patch.keepWhileInactive)
    }

    @Test
    fun aBusyDeviceGroupIsReportedAsBusy() =
        runTest {
            val (_, controller) = setup { edit = { throw refused("device_group_busy") } }
            controller.updateSettings("slot", LinkedDeviceSettingsPatch(addToAllChats = false))
            assertEquals(LinkedDeviceActionFailure.Busy(LinkedDeviceAction.Settings), controller.failure)
            controller.failureShown()
            assertNull(controller.failure)
        }

    @Test
    fun aPendingLinkBlocksRemovalWithItsOwnReason() =
        runTest {
            val (_, controller) = setup { edit = { throw refused("device_link_pending") } }
            controller.remove("slot")
            assertEquals(LinkedDeviceActionFailure.LinkPending(LinkedDeviceAction.Remove), controller.failure)
        }

    @Test
    fun otherFailuresKeepTheirCause() =
        runTest {
            val error = MarmotKitException.Runtime("device group refused: unknown_device")
            val (_, controller) = setup { edit = { throw error } }
            controller.rename("slot", "x")
            assertEquals(LinkedDeviceActionFailure.Other(LinkedDeviceAction.Rename, error), controller.failure)
        }

    @Test
    fun onlyDeviceGroupRefusalsCarryAReason() {
        assertEquals("label_too_long", deviceGroupRefusal(refused("label_too_long")))
        assertNull(deviceGroupRefusal(MarmotKitException.Runtime("device_group_busy")))
        assertNull(deviceGroupRefusal(IllegalStateException("device group refused: device_group_busy")))
    }

    @Test
    fun aFailedRepairKeepsTheUserOnTheRoster() =
        runTest {
            val (_, controller) = setup { edit = { throw MarmotKitException.TransportClosed() } }
            assertFalse(controller.resetForRepair())
            assertTrue(controller.failure is LinkedDeviceActionFailure.Other)
        }

    @Test
    fun anEditStartedWhileAnotherRunsIsDropped() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val (native, controller) = setup { edit = { gate.await() } }
            val first = launch { controller.remove("slot") }
            runCurrent()
            assertEquals(LinkedDeviceAction.Remove, controller.running)
            controller.remove("slot")
            controller.rename("slot", "x")
            gate.complete(Unit)
            first.join()
            assertEquals(listOf("remove:$ACCOUNT:slot"), native.calls)
            assertNull(controller.running)
        }

    @Test
    fun aRetiredControllerSendsAndPublishesNothing() =
        runTest {
            val (native, controller) = setup()
            controller.retire()
            controller.rename("slot", "x")
            controller.refresh()
            assertTrue(native.calls.isEmpty())
            assertEquals(LinkedDeviceChatCounts(), controller.counts)
            assertFalse(controller.keyPackageRefreshOverdue)
        }

    @Test
    fun aFailureAfterTheOwnerChangedIsDropped() =
        runTest {
            var owned = true
            val (_, controller) =
                setup(owns = { owned }) {
                    edit = {
                        owned = false
                        throw MarmotKitException.TransportClosed()
                    }
                }
            controller.remove("slot")
            assertNull(controller.failure)
        }

    @Test
    fun onlyThisAccountsEventsReread() =
        runTest {
            var reads = 0
            val (_, controller) = setup { closed = { emptyList<ChatClosedToLinkedDevicesFfi>().also { reads++ } } }
            controller.onEvent(MarmotEventFfi.LinkedDevicesChanged("id", ACCOUNT))
            controller.onEvent(MarmotEventFfi.KeyPackageRefreshOverdueChanged("id", ACCOUNT))
            controller.onEvent(MarmotEventFfi.LinkedDevicesChanged("id", "other"))
            controller.onEvent(MarmotEventFfi.DeviceLinkChanged("id", ACCOUNT))
            assertEquals(2, reads)
        }

    @Test
    fun sameAccountGroupEpochRefreshesClosedChats() =
        runTest {
            val (native, controller) = setup()
            controller.refresh()
            val changedGroup = CLOSED_CHATS.first().groupIdHex
            val remaining = CLOSED_CHATS.drop(1)
            val epochChange = GroupEventKindFfi.EpochChanged(1uL, 2uL)
            native.closed = { remaining }
            controller.onEvent(MarmotEventFfi.GroupEvent("id", "other", changedGroup, epochChange))
            assertEquals(CLOSED_CHATS, controller.closedChats)
            controller.onEvent(MarmotEventFfi.GroupEvent("id", ACCOUNT, changedGroup, epochChange))
            assertEquals(remaining, controller.closedChats)
            assertEquals(1, controller.counts.closedToLinkedDevices)
        }

    private companion object {
        const val ACCOUNT = "account"

        fun refused(code: String) = MarmotKitException.Runtime("device group refused: $code")

        val CLOSED_CHATS =
            listOf(
                ChatClosedToLinkedDevicesFfi(
                    "group-a",
                    ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF,
                    AccountDevicesActivationFfi.MEMBERS_NEED_UPDATE,
                ),
                ChatClosedToLinkedDevicesFfi(
                    "group-b",
                    ChatClosedToLinkedDevicesReasonFfi.CHAT_RELAYS,
                    AccountDevicesActivationFfi.ALREADY_ENABLED,
                ),
            )
    }
}
