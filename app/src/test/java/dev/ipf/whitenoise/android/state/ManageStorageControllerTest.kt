package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ManageStorageControllerTest {
    @Test fun refreshLoadsUsageKeepMediaAndChats() =
        withController(
            FakeStorageAccess().apply { chatPages = listOf(listOf(chat("a", 30), chat("b", 10))) },
        ) { access, c ->
            val state = c.state.value
            assertEquals(access.usage, state.usage)
            assertEquals(KeepMediaPeriod.Forever, state.keepMedia)
            assertEquals(listOf("a", "b"), state.chats.map { it.groupIdHex })
            assertTrue(state.chatsComplete)
        }

    @Test fun loadMoreChatsAppendsTheNextPageWithoutDuplicates() =
        withController(
            FakeStorageAccess().apply {
                chatPages = listOf(listOf(chat("a", 30)), listOf(chat("a", 30), chat("b", 5)))
            },
        ) { access, c ->
            assertFalse(c.state.value.chatsComplete)
            c.loadMoreChats()
            runCurrent()
            assertEquals(
                listOf("a", "b"),
                c.state.value.chats
                    .map { it.groupIdHex },
            )
            assertTrue(c.state.value.chatsComplete)
            assertTrue(access.cursorsClosed >= 1)
        }

    @Test fun failedChatPageResumesFromItsCursor() =
        withController(
            FakeStorageAccess().apply { chatPages = listOf(listOf(chat("a", 30)), listOf(chat("b", 5))) },
        ) { access, c ->
            access.failNextChatPage = true
            c.loadMoreChats()
            runCurrent()
            assertTrue(c.state.value.chatsFailed)
            c.loadMoreChats()
            runCurrent()
            assertEquals(
                listOf("a", "b"),
                c.state.value.chats
                    .map { it.groupIdHex },
            )
            assertFalse(c.state.value.chatsFailed)
        }

    @Test fun removalReportsCountAndFreedBytes() =
        withController(FakeStorageAccess().apply { removed = 3 }) { access, c ->
            access.usage = access.usage.copy(attachmentBytes = 400)
            performAndRun(c, StorageAction.RemoveChat("a"))
            val state = c.state.value
            assertEquals(StorageOutcome.Removed(count = 3, freedBytes = 600), state.outcome)
            assertEquals(400L, state.usage?.attachmentBytes)
            assertEquals(listOf("removeChat:a"), access.calls)
            assertFalse(state.busy)
            assertEquals(1, state.revision)
        }

    @Test fun removalWithFailedUsageReadOmitsFreedBytes() =
        withController(FakeStorageAccess().apply { removed = 2 }) { access, c ->
            access.failUsage = true
            performAndRun(c, StorageAction.RemoveChat("a"))
            assertEquals(StorageOutcome.Removed(count = 2, freedBytes = null), c.state.value.outcome)
        }

    @Test fun staleUsageNeverAnchorsTheNextRemoval() =
        withController(FakeStorageAccess().apply { removed = 1 }) { access, c ->
            access.failUsage = true
            performAndRun(c, StorageAction.RemoveChat("a"))
            c.outcomeShown()
            access.failUsage = false
            access.usage = access.usage.copy(attachmentBytes = 850)
            performAndRun(c, StorageAction.RemoveChat("b"))
            assertEquals(StorageOutcome.Removed(count = 1, freedBytes = null), c.state.value.outcome)
        }

    @Test fun emptyRemovalsAreDistinguishedFromSavedKeepMedia() =
        withController { _, c ->
            performAndRun(c, StorageAction.RemoveOlder(cutoffSeconds = 100, groupIdHex = null))
            assertEquals(StorageOutcome.NothingRemoved, c.state.value.outcome)
            c.outcomeShown()
            performAndRun(c, StorageAction.SetKeepMedia(KeepMediaPeriod.OneYear))
            assertEquals(StorageOutcome.KeepMediaSaved, c.state.value.outcome)
            assertEquals(KeepMediaPeriod.OneYear, c.state.value.keepMedia)
        }

    @Test fun failedActionReportsFailure() =
        withController(FakeStorageAccess().apply { failActions = true }) { access, c ->
            performAndRun(c, StorageAction.ClearCaches)
            assertEquals(StorageOutcome.Failed, c.state.value.outcome)
            assertEquals(access.usage, c.state.value.usage)
        }

    @Test fun secondActionWhileBusyIsIgnored() =
        withController { access, c ->
            c.perform(StorageAction.RemoveChat("a"))
            c.perform(StorageAction.RemoveChat("b"))
            runCurrent()
            assertEquals(listOf("removeChat:a"), access.calls)
        }

    @Test fun lateResultsAfterOwnerChangeAreDropped() =
        withController { access, c ->
            access.current = false
            c.perform(StorageAction.RemoveChat("a"))
            c.refresh()
            runCurrent()
            assertTrue(access.calls.isEmpty())
            assertFalse(c.state.value.available)
            assertNull(c.state.value.usage)
        }

    @Test fun usageFailureIsReportedSeparately() =
        withController(FakeStorageAccess().apply { failUsage = true }) { _, c ->
            assertTrue(c.state.value.usageFailed)
            assertNull(c.state.value.usage)
            assertEquals(KeepMediaPeriod.Forever, c.state.value.keepMedia)
        }

    @Test fun runningMigrationPollsUsage() =
        withController(
            FakeStorageAccess().apply {
                usage = usage.copy(migration = StorageMigration.Moving, migrationBytes = 50)
            },
        ) { access, _ ->
            val reads = access.usageReads
            advanceTimeBy(15_001)
            runCurrent()
            assertEquals(reads + 1, access.usageReads)
        }

    @Test fun missingAccessIsUnavailable() =
        runTest {
            val controller = ManageStorageController(null, this)
            controller.refresh()
            runCurrent()
            assertFalse(controller.state.value.available)
            controller.close()
        }

    private fun withController(
        access: FakeStorageAccess = FakeStorageAccess(),
        block: TestScope.(FakeStorageAccess, ManageStorageController) -> Unit,
    ) = runTest {
        val controller =
            ManageStorageController(access, this).also {
                it.refresh()
                runCurrent()
            }
        try {
            block(access, controller)
        } finally {
            controller.close()
        }
    }

    private fun TestScope.performAndRun(
        controller: ManageStorageController,
        action: StorageAction,
    ) {
        controller.perform(action)
        runCurrent()
    }
}

internal fun chat(
    id: String,
    bytes: Long,
) = ChatStorageEntry(id, bytes, bytes)

internal fun attachment(
    message: String,
    bytes: Long,
    group: String = "g",
) = StoredAttachment(group, message, message, 0, bytes, "image/jpeg", 1_700_000_000)

internal class FakeStorageAccess : ManageStorageAccess {
    var current = true
    var usage = StorageUsage(1_000, 4, 200, 0, 50, 10)
    var keep = KeepMediaPeriod.Forever
    var chatPages: List<List<ChatStorageEntry>> = listOf(emptyList())
    var attachmentPages: List<List<StoredAttachment>> = listOf(emptyList())
    var removed = 0L
    var failActions = false
    var failUsage = false
    var failNextChatPage = false
    var usageReads = 0
    var cursorsClosed = 0
    val calls = mutableListOf<String>()

    override fun isCurrent(): Boolean = current

    override suspend fun usage(): StorageUsage {
        usageReads++
        check(!failUsage) { "usage" }
        return usage
    }

    override suspend fun keepMedia(): KeepMediaPeriod = keep

    override suspend fun chats(cursor: StorageCursor?): StoragePage<ChatStorageEntry> {
        if (failNextChatPage) {
            failNextChatPage = false
            error("chats")
        }
        return page(chatPages, cursor)
    }

    override suspend fun attachments(
        groupIdHex: String?,
        cursor: StorageCursor?,
    ): StoragePage<StoredAttachment> = page(attachmentPages, cursor)

    override suspend fun setKeepMedia(period: KeepMediaPeriod): Long = act("keep:$period") { keep = period }

    override suspend fun removeOlderThan(
        receivedBeforeSeconds: Long,
        groupIdHex: String?,
    ): Long = act("older:$receivedBeforeSeconds:$groupIdHex")

    override suspend fun removeChat(groupIdHex: String): Long = act("removeChat:$groupIdHex")

    override suspend fun removeAttachments(items: List<StoredAttachment>): Long = act("remove:${items.map { it.key }}")

    override suspend fun clearCaches() {
        act("clear")
    }

    private fun act(
        call: String,
        effect: () -> Unit = {},
    ): Long {
        check(!failActions) { call }
        calls += call
        effect()
        return removed
    }

    private fun <T> page(
        pages: List<List<T>>,
        cursor: StorageCursor?,
    ): StoragePage<T> {
        val index = (cursor?.handle as PageIndex?)?.index ?: 0
        val next = if (index + 1 < pages.size) StorageCursor(PageIndex(index + 1) { cursorsClosed++ }) else null
        return StoragePage(pages[index], next)
    }

    private class PageIndex(
        val index: Int,
        val onClose: () -> Unit,
    ) : AutoCloseable {
        override fun close() = onClose()
    }
}
