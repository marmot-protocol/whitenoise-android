package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LinkedDeviceFfi
import dev.ipf.marmotkit.LinkedDeviceStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The controller mirrors MDK's linked-device state for one account and never publishes a retired result. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLinkControllerTest {
    private class Native(
        var devices: suspend () -> List<LinkedDeviceFfi> = { emptyList() },
        var snapshot: suspend () -> DeviceLinkSnapshotFfi = { testDeviceLinkSnapshot() },
    ) : DeviceLinkNative {
        var rosterReads = 0
        var linkReads = 0
        val accounts = mutableListOf<String>()
        val commands = mutableListOf<String>()
        var commandResult: suspend () -> DeviceLinkSnapshotFfi = { testDeviceLinkSnapshot() }

        private suspend fun record(command: String): DeviceLinkSnapshotFfi {
            commands += command
            return commandResult()
        }

        override suspend fun startDeviceLink(accountRef: String) = record("start:$accountRef")

        override suspend fun confirmDeviceLinkMatch(accountRef: String) = record("confirm:$accountRef")

        override suspend fun cancelDeviceLink(accountRef: String) = record("cancel:$accountRef")

        override suspend fun linkDevice(
            accountRef: String,
            promptId: String,
            choices: DeviceLinkChoices,
        ) = record("link:$accountRef:$promptId:$choices")

        override suspend fun declineDeviceLink(
            accountRef: String,
            promptId: String,
        ) = record("decline:$accountRef:$promptId")

        override suspend fun dismissDeviceGroupMoveSibling(
            accountRef: String,
            moveId: String,
            slotIdHex: String,
        ) = record("dismiss:$accountRef:$moveId:$slotIdHex")

        override suspend fun deviceLinkSnapshot(accountRef: String): DeviceLinkSnapshotFfi {
            linkReads++
            accounts += accountRef
            return snapshot()
        }

        override suspend fun linkedDevices(accountRef: String): List<LinkedDeviceFfi> {
            rosterReads++
            accounts += accountRef
            return devices()
        }
    }

    private suspend fun TestScope.observeEvents(
        controller: DeviceLinkController,
        body: suspend (Channel<MarmotEventFfi?>) -> Unit,
    ) {
        val events = Channel<MarmotEventFfi?>(Channel.UNLIMITED)
        val observing = launch { controller.observe { events.receive() } }
        runCurrent()
        body(events)
        events.send(null)
        observing.join()
    }

    private suspend fun TestScope.runGated(
        gate: CompletableDeferred<Unit>,
        action: suspend () -> Unit,
        whileRunning: suspend () -> Unit,
    ) {
        val job = launch { action() }
        runCurrent()
        whileRunning()
        gate.complete(Unit)
        job.join()
    }

    @Test
    fun aSuccessfulReadPublishesTheRoster() =
        runTest {
            val native = Native(devices = { listOf(device("a", isThisDevice = true), device("b")) })
            val controller = DeviceLinkController(ACCOUNT, native)
            controller.refreshRoster()
            assertEquals("a", controller.thisSlot)
            assertEquals(listOf("b"), controller.otherSlots)
            assertFalse(controller.roster.readFailed)
            assertFalse(controller.roster.refreshing)
            assertEquals(listOf(ACCOUNT), native.accounts)
        }

    @Test
    fun aFailedReadKeepsTheRowsAndMarksTheFailure() =
        runTest {
            val native = Native(devices = { listOf(device("a", isThisDevice = true), device("b")) })
            val controller = DeviceLinkController(ACCOUNT, native)
            controller.refreshRoster()
            native.devices = { throw MarmotKitException.TransportClosed() }
            controller.refreshRoster()
            assertTrue(controller.roster.readFailed)
            assertEquals(listOf("b"), controller.otherSlots)
        }

    @Test
    fun aFirstFailedReadLeavesNoRoster() =
        runTest {
            val native = Native(devices = { throw MarmotKitException.TransportClosed() })
            val controller = DeviceLinkController(ACCOUNT, native)
            controller.refreshRoster()
            assertNull(controller.roster.roster)
            assertTrue(controller.roster.readFailed)
        }

    @Test
    fun aSuccessfulRetryClearsTheFailure() =
        runTest {
            val native = Native(devices = { throw MarmotKitException.TransportClosed() })
            val controller = DeviceLinkController(ACCOUNT, native)
            controller.refreshRoster()
            native.devices = { listOf(device("a", isThisDevice = true)) }
            controller.refreshRoster()
            assertFalse(controller.roster.readFailed)
            assertEquals("a", controller.thisSlot)
        }

    @Test
    fun aReadFinishingAfterRetirementIsDropped() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val native = Native(devices = { gate.await().let { listOf(device("late", isThisDevice = true)) } })
            val controller = DeviceLinkController(ACCOUNT, native)
            runGated(gate, { controller.refreshRoster() }) { controller.retire() }
            assertNull(controller.roster.roster)
            assertFalse(controller.current)
        }

    @Test
    fun aReadFinishingAfterTheOwnerChangedIsDropped() =
        runTest {
            var owned = true
            val gate = CompletableDeferred<Unit>()
            val native = Native(snapshot = { gate.await().let { testDeviceLinkSnapshot(stalled = true) } })
            val controller = DeviceLinkController(ACCOUNT, native, owns = { owned })
            runGated(gate, { controller.refreshLink() }) { owned = false }
            controller.refreshLink()
            controller.refreshRoster()
            assertNull(controller.link)
            assertEquals(1, native.linkReads)
            assertEquals(0, native.rosterReads)
        }

    @Test
    fun aFailedSnapshotReadKeepsTheShownSnapshot() =
        runTest {
            val shown = testDeviceLinkSnapshot(stalled = true)
            val native = Native(snapshot = { shown })
            val controller = DeviceLinkController(ACCOUNT, native)
            controller.refreshLink()
            native.snapshot = { throw MarmotKitException.TransportClosed() }
            controller.refreshLink()
            assertEquals(shown, controller.link)
            assertTrue(controller.linkReadFailed)
        }

    @Test
    fun readOnlyDevicesRefreshesRosterWithoutDrivingPairing() =
        runTest {
            val native = Native()
            val controller = DeviceLinkController(ACCOUNT, native, canLink = false)
            observeEvents(controller) { events ->
                events.send(MarmotEventFfi.DeviceLinkChanged("id", ACCOUNT))
                runCurrent()
            }
            controller.refreshLink()
            controller.start()
            assertTrue(native.commands.isEmpty())
            assertEquals(1, native.rosterReads)
            assertEquals(0, native.linkReads)
            assertNull(controller.link)
            assertFalse(controller.linkReadFailed)
        }

    @Test
    fun observingRereadsOnlyWhatThisAccountsEventsMakeStale() =
        runTest {
            val native = Native()
            val controller = DeviceLinkController(ACCOUNT, native)
            observeEvents(controller) { events ->
                assertEquals(1 to 1, native.rosterReads to native.linkReads)
                events.send(MarmotEventFfi.LinkedDevicesChanged("id", ACCOUNT))
                runCurrent()
                assertEquals(2 to 1, native.rosterReads to native.linkReads)
                events.send(MarmotEventFfi.DeviceLinkChanged("id", ACCOUNT))
                runCurrent()
                assertEquals(2 to 2, native.rosterReads to native.linkReads)
                events.send(MarmotEventFfi.LinkedDevicesChanged("other", "other-account"))
                events.send(MarmotEventFfi.DeviceLinkChanged("other", "other-account"))
                events.send(MarmotEventFfi.KeyPackageRefreshOverdueChanged("id", ACCOUNT))
                runCurrent()
                assertEquals(2 to 2, native.rosterReads to native.linkReads)
            }
        }

    @Test
    fun aBurstOfEventsDuringAReadCostsOneMoreRead() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val native = Native()
            native.devices = {
                if (native.rosterReads == 1) gate.await()
                emptyList()
            }
            val controller = DeviceLinkController(ACCOUNT, native)
            observeEvents(controller) { events ->
                repeat(5) { events.send(MarmotEventFfi.LinkedDevicesChanged("id", ACCOUNT)) }
                runCurrent()
                gate.complete(Unit)
                runCurrent()
                assertEquals(2, native.rosterReads)
            }
        }

    @Test
    fun aFailingStreamEndsObservationAfterTheFirstReads() =
        runTest {
            val native = Native(devices = { listOf(device("a", isThisDevice = true)) })
            val controller = DeviceLinkController(ACCOUNT, native)
            async { controller.observe { throw MarmotKitException.TransportClosed() } }.await()
            assertEquals("a", controller.thisSlot)
            assertEquals(1, native.linkReads)
        }

    @Test
    fun theRosterGroupsThisDeviceOthersAndPendingRemovals() {
        val roster =
            linkedDeviceRoster(
                listOf(
                    device("old", linkedAt = 10u),
                    device("removing", linkedAt = 30u, removalPending = true),
                    device("self", isThisDevice = true, linkedAt = 5u),
                    device("new", linkedAt = 20u),
                ),
            )
        assertEquals("self", roster.thisDevice?.slotIdHex)
        assertEquals(listOf("new", "old"), roster.others.map { it.slotIdHex })
        assertEquals(listOf("removing"), roster.removing.map { it.slotIdHex })
        assertTrue(roster.hasOtherDevices)
        assertFalse(roster.isEmpty)
    }

    @Test
    fun aRowNamesTheDeviceThatLinkedIt() {
        val roster =
            linkedDeviceRoster(
                listOf(
                    device("self", isThisDevice = true, label = "Phone"),
                    device("named", linkedBy = "self"),
                    device("unnamed", linkedBy = "named"),
                    device("gone", linkedBy = "missing"),
                ),
            )
        assertNull(roster.thisDevice?.linkedByLabel)
        assertEquals("Phone", roster.device("named")?.linkedByLabel)
        assertEquals("", roster.device("unnamed")?.linkedByLabel)
        assertNull(roster.device("gone")?.linkedByLabel)
    }

    @Test
    fun aRowCarriesMdksFieldsUnchanged() {
        val status = LinkedDeviceStatusFfi.INACTIVE
        val item = device("slot", false, "Desk", "White Noise", "Android", 7u, status, inactive = true)
        val expected = LinkedDeviceRow("slot", false, "Desk", "White Noise", "Android", 7, status, null, true, false)
        assertEquals(expected, linkedDeviceRoster(listOf(item)).others.single())
    }

    @Test
    fun anEmptyNativeRosterIsEmpty() {
        val roster = linkedDeviceRoster(emptyList())
        assertTrue(roster.isEmpty)
        assertFalse(roster.hasOtherDevices)
    }

    @Test
    fun aCommandPublishesTheReturnedSnapshot() =
        runTest {
            val returned = testDeviceLinkSnapshot(stalled = true)
            val native = Native().apply { commandResult = { returned } }
            val controller = DeviceLinkController(ACCOUNT, native)
            controller.start()
            assertEquals(returned, controller.link)
            assertNull(controller.running)
            assertEquals(listOf("start:$ACCOUNT"), native.commands)
        }

    @Test
    fun eachCommandReachesItsNativeCall() =
        runTest {
            val native = Native()
            val controller = DeviceLinkController(ACCOUNT, native)
            val choices = DeviceLinkChoices(label = "Desk", addToAllChats = false, bringHistory = false)
            controller.start()
            controller.confirmMatch()
            controller.cancel()
            controller.link("p1", choices)
            controller.decline("p2")
            controller.dismissMoveSibling("m1", "slot")
            assertEquals(
                listOf(
                    "start:$ACCOUNT",
                    "confirm:$ACCOUNT",
                    "cancel:$ACCOUNT",
                    "link:$ACCOUNT:p1:$choices",
                    "decline:$ACCOUNT:p2",
                    "dismiss:$ACCOUNT:m1:slot",
                ),
                native.commands,
            )
        }

    @Test
    fun aLinkReadWaitsForARunningCommand() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            val native =
                Native(snapshot = { testDeviceLinkSnapshot(stalled = true).also { order += "read" } }).apply {
                    commandResult = { gate.await().let { testDeviceLinkSnapshot().also { order += "command" } } }
                }
            val controller = DeviceLinkController(ACCOUNT, native)
            var read: Job? = null
            runGated(gate, { controller.confirmMatch() }) {
                read = launch { controller.refreshLink() }
                runCurrent()
            }
            read!!.join()
            assertEquals(listOf("command", "read"), order)
            assertEquals(true, controller.link?.deviceGroupStalled)
        }

    @Test
    fun aCommandStartedWhileAnotherRunsIsDropped() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val native = Native().apply { commandResult = { gate.await().let { testDeviceLinkSnapshot() } } }
            val controller = DeviceLinkController(ACCOUNT, native)
            runGated(gate, { controller.confirmMatch() }) {
                assertEquals(DeviceLinkCommand.ConfirmMatch, controller.running)
                controller.confirmMatch()
                controller.cancel()
            }
            assertEquals(listOf("confirm:$ACCOUNT"), native.commands)
            assertNull(controller.running)
        }

    @Test
    fun aFailedCommandIsReportedOnceAndKeepsTheSnapshot() =
        runTest {
            val native = Native()
            val controller = DeviceLinkController(ACCOUNT, native)
            controller.refreshLink()
            val shown = controller.link
            val error = MarmotKitException.TransportClosed()
            native.commandResult = { throw error }
            controller.link("p1", DeviceLinkChoices())
            assertEquals(DeviceLinkCommandFailure(DeviceLinkCommand.Link, error), controller.failure)
            assertEquals(shown, controller.link)
            assertNull(controller.running)
            controller.failureShown()
            assertNull(controller.failure)
        }

    @Test
    fun aCommandFinishingAfterRetirementIsDropped() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val native =
                Native().apply { commandResult = { gate.await().let { testDeviceLinkSnapshot(stalled = true) } } }
            val controller = DeviceLinkController(ACCOUNT, native)
            runGated(gate, { controller.start() }) { controller.retire() }
            controller.cancel()
            assertNull(controller.link)
            assertNull(controller.failure)
            assertEquals(listOf("start:$ACCOUNT"), native.commands)
        }

    @Test
    fun aDeviceNameIsLimitedInUtf8Bytes() {
        assertTrue(deviceLabelFits(""))
        assertTrue(deviceLabelFits("a".repeat(64)))
        assertFalse(deviceLabelFits("a".repeat(65)))
        assertTrue(deviceLabelFits("é".repeat(32)))
        assertFalse(deviceLabelFits("é".repeat(33)))
    }

    private companion object {
        const val ACCOUNT = "account"

        @Suppress("LongParameterList")
        fun device(
            slot: String,
            isThisDevice: Boolean = false,
            label: String = "",
            client: String = "",
            platform: String = "",
            linkedAt: ULong = 0u,
            status: LinkedDeviceStatusFfi = LinkedDeviceStatusFfi.ACTIVE,
            lastActiveAt: ULong? = null,
            inactive: Boolean = false,
            removalPending: Boolean = false,
            linkedBy: String? = null,
        ): LinkedDeviceFfi =
            LinkedDeviceFfi(
                slot,
                isThisDevice,
                label,
                client,
                platform,
                linkedAt,
                linkedBy,
                status,
                addToAllChats = true,
                bringHistory = false,
                keepWhileInactive = false,
                lastActiveAt = lastActiveAt,
                inactive = inactive,
                removalPending = removalPending,
            )
    }
}

private val DeviceLinkController.thisSlot get() = roster.roster?.thisDevice?.slotIdHex

private val DeviceLinkController.otherSlots get() = roster.roster?.others?.map { it.slotIdHex }
