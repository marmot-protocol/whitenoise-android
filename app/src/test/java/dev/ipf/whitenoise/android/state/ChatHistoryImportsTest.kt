package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.BackupHistorySourceFfi
import dev.ipf.marmotkit.ChatHistoryImportFfi
import dev.ipf.marmotkit.ChatHistoryImportStateFfi
import dev.ipf.marmotkit.HistoryImportProvenanceFfi
import dev.ipf.marmotkit.HistoryImportSourceFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.ImportedHistorySource.AnotherDevice
import dev.ipf.whitenoise.android.state.ImportedHistorySource.Backup
import dev.ipf.whitenoise.android.state.ImportedHistorySource.Device
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryImportsTest {
    @Test
    fun aReadPublishesEachChatsState() =
        runTest {
            val imports = ChatHistoryImports(ACCOUNT, readImports = { listOf(ChatHistoryImportFfi("ABCD", RECEIVING)) })
            imports.refresh()
            assertEquals(RECEIVING, imports.state("abcd"))
            assertNull(imports.state("other"))
        }

    @Test
    fun aFailedReadKeepsTheShownState() =
        runTest {
            var fail = false
            val imports =
                ChatHistoryImports(ACCOUNT, readImports = {
                    if (fail) throw MarmotKitException.TransportClosed()
                    listOf(ChatHistoryImportFfi("group", RECEIVING))
                })
            imports.refresh()
            fail = true
            imports.refresh()
            assertEquals(RECEIVING, imports.state("group"))
        }

    @Test
    fun aChatMdkStoppedListingHasNoState() =
        runTest {
            var listed = listOf(ChatHistoryImportFfi("group", RECEIVING))
            val imports = ChatHistoryImports(ACCOUNT, readImports = { listed })
            imports.refresh()
            listed = emptyList()
            imports.refresh()
            assertNull(imports.state("group"))
        }

    @Test
    fun aReadAfterTheOwnerChangedIsDropped() =
        runTest {
            var owned = true
            val imports =
                ChatHistoryImports(ACCOUNT, readImports = {
                    owned = false
                    listOf(ChatHistoryImportFfi("group", RECEIVING))
                }) {
                    owned
                }
            imports.refresh()
            assertTrue(imports.byGroup.isEmpty())
        }

    @Test
    fun onlyThisAccountsEventRereads() =
        runTest {
            var reads = 0
            val imports =
                ChatHistoryImports(ACCOUNT, readImports = {
                    reads++
                    emptyList()
                })
            val events =
                mutableListOf<MarmotEventFfi?>(
                    MarmotEventFfi.ChatHistoryImportsChanged("id", ACCOUNT),
                    MarmotEventFfi.ChatHistoryImportsChanged("id", "other"),
                    MarmotEventFfi.LinkedDevicesChanged("id", ACCOUNT),
                    null,
                )
            imports.observe { events.removeFirst() }
            assertEquals(2, reads)
        }

    @Test
    fun onlyAnUnsettledImportIsATransfer() {
        assertEquals(ChatHistoryTransfer.Receiving, chatHistoryTransfer(RECEIVING))
        assertEquals(ChatHistoryTransfer.Retrying, chatHistoryTransfer(ChatHistoryImportStateFfi.Receiving(true)))
        assertNull(chatHistoryTransfer(imported("slot", "Tablet")))
        assertNull(chatHistoryTransfer(null))
    }

    @Test
    fun aLiveRowHasNoSource() {
        assertNull(importedHistorySource(row("live"), null))
        assertNull(importedHistorySource(null, null))
    }

    @Test
    fun aDeviceRowUsesItsOwnLabel() {
        assertEquals(Device("Tablet"), importedHistorySource(deviceRow("slot", "Tablet"), null))
    }

    @Test
    fun aRenamedSourceDeviceUsesItsCurrentName() {
        val source = importedHistorySource(deviceRow("slot", "Tablet"), imported("slot", "Desk tablet"))
        assertEquals(Device("Desk tablet"), source)
    }

    @Test
    fun anotherDevicesImportStateDoesNotRenameTheRow() {
        val source = importedHistorySource(deviceRow("slot", "Tablet"), imported("other-slot", "Laptop"))
        assertEquals(Device("Tablet"), source)
    }

    @Test
    fun anUnnamedSourceIsAnotherDevice() {
        assertEquals(AnotherDevice, importedHistorySource(deviceRow("slot", ""), null))
        assertEquals(AnotherDevice, importedHistorySource(deviceRow("slot", "Tablet"), imported("slot", "")))
    }

    @Test
    fun aBackupRowIsLabelledAsABackup() {
        val backup = BackupHistorySourceFfi("key", "backup", "head", 1u)
        val record = row("restored").copy(historyImportProvenance = HistoryImportProvenanceFfi.Backup(backup))
        assertEquals(Backup, importedHistorySource(record, null))
    }

    @Test
    fun theBoundaryIsWhereImportedRowsEnd() {
        val imported = deviceRow("slot", "Tablet")
        val live = row("live")
        assertEquals(Device("Tablet"), importedHistoryBoundary(imported, live, null))
        assertNull(importedHistoryBoundary(imported, deviceRow("slot", "Tablet"), null))
        assertNull(importedHistoryBoundary(live, row("live-2"), null))
        assertNull(importedHistoryBoundary(live, imported, null))
        assertNull(importedHistoryBoundary(null, imported, null))
    }

    @Test
    fun aChangeOfSourceIsAlsoABoundary() {
        val boundary = importedHistoryBoundary(deviceRow("slot-a", "Tablet"), deviceRow("slot-b", "Laptop"), null)
        assertEquals(Device("Tablet"), boundary)
    }

    private companion object {
        const val ACCOUNT = "account"
        val RECEIVING = ChatHistoryImportStateFfi.Receiving(false)

        fun imported(
            slot: String,
            label: String,
        ) = ChatHistoryImportStateFfi.Imported(HistoryImportSourceFfi(slot, label), 1u)

        fun row(id: String): TimelineMessageRecordFfi = timelineRecord(messageId = id, timelineAt = 1uL)

        fun deviceRow(
            slot: String,
            label: String,
        ) = row("imported-$slot").copy(
            importedFrom = HistoryImportSourceFfi(slot, label),
            historyImportProvenance = HistoryImportProvenanceFfi.Device(slot),
        )
    }
}
