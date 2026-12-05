package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Manage Storage's three opening reads overlap, and a replaced refresh never lands after its replacement. */
@OptIn(ExperimentalCoroutinesApi::class)
class ManageStorageConcurrentLoadTest {
    /** Every read starts before any of them finishes, and each result still lands in its own slice of state. */
    @Test fun refreshStartsUsageKeepMediaAndChatsTogether() =
        runTest {
            val access = GatedStorageAccess()
            val controller = ManageStorageController(access, this)
            controller.refresh()
            runCurrent()
            assertEquals(1, access.usageStarts)
            assertEquals(1, access.keepStarts)
            assertEquals(1, access.chatStarts)
            assertTrue(controller.state.value.usageLoading)
            assertTrue(controller.state.value.chatsLoading)

            // Finishing out of order does not matter, each read applies only its own state.
            access.chatGates[0].complete(listOf(chat("a", 5)))
            runCurrent()
            access.keepGates[0].complete(KeepMediaPeriod.OneYear)
            runCurrent()
            assertTrue(controller.state.value.usageLoading)
            access.usageGates[0].complete(access.base.usage)
            runCurrent()
            val state = controller.state.value
            assertEquals(access.base.usage, state.usage)
            assertEquals(KeepMediaPeriod.OneYear, state.keepMedia)
            assertEquals(listOf("a"), state.chats.map { it.groupIdHex })
            assertFalse(state.usageLoading)
            assertFalse(state.chatsLoading)
            controller.close()
        }

    /** One read failing leaves the others and its own error flag intact. */
    @Test fun failedReadDoesNotDropTheOthers() =
        runTest {
            val access = GatedStorageAccess()
            val controller = ManageStorageController(access, this)
            controller.refresh()
            runCurrent()
            access.usageGates[0].completeExceptionally(IllegalStateException("usage"))
            access.keepGates[0].complete(KeepMediaPeriod.OneYear)
            access.chatGates[0].complete(listOf(chat("a", 5)))
            runCurrent()
            val state = controller.state.value
            assertTrue(state.usageFailed)
            assertEquals(KeepMediaPeriod.OneYear, state.keepMedia)
            assertEquals(listOf("a"), state.chats.map { it.groupIdHex })
            controller.close()
        }

    /** A slower earlier refresh is cancelled with its replacement, so it can never overwrite the newer results. */
    @Test fun staleRefreshNeverOverwritesTheNewerOne() =
        runTest {
            val access = GatedStorageAccess()
            val controller = ManageStorageController(access, this)
            controller.refresh()
            runCurrent()
            controller.refresh()
            runCurrent()
            assertEquals(2, access.chatStarts)

            access.chatGates[1].complete(listOf(chat("new", 5)))
            access.keepGates[1].complete(KeepMediaPeriod.OneYear)
            access.usageGates[1].complete(access.base.usage.copy(attachmentBytes = 7))
            runCurrent()
            access.chatGates[0].complete(listOf(chat("old", 9)))
            access.keepGates[0].complete(KeepMediaPeriod.Forever)
            access.usageGates[0].complete(access.base.usage.copy(attachmentBytes = 99))
            runCurrent()

            val state = controller.state.value
            assertEquals(listOf("new"), state.chats.map { it.groupIdHex })
            assertEquals(KeepMediaPeriod.OneYear, state.keepMedia)
            assertEquals(7L, state.usage?.attachmentBytes)
            controller.close()
        }

    /** Loading the next page never detaches a running refresh, so a later refresh still cancels its usage read. */
    @Test fun nextPageLoadDoesNotOrphanTheRefreshReads() =
        runTest {
            val access = GatedStorageAccess(firstPageHasMore = true)
            val controller = ManageStorageController(access, this)
            controller.refresh()
            runCurrent()
            access.chatGates[0].complete(listOf(chat("a", 5)))
            runCurrent()
            controller.loadMoreChats()
            runCurrent()
            assertEquals(2, access.chatStarts)

            controller.refresh()
            runCurrent()
            assertEquals(2, access.usageStarts)
            access.usageGates[1].complete(access.base.usage.copy(attachmentBytes = 7))
            runCurrent()
            access.usageGates[0].complete(access.base.usage.copy(attachmentBytes = 99))
            runCurrent()

            val state = controller.state.value
            assertEquals(7L, state.usage?.attachmentBytes)
            controller.close()
        }

    /** Each call to a gated read waits for its own gate, so the test decides which read finishes when. */
    private class GatedStorageAccess(
        val base: FakeStorageAccess = FakeStorageAccess(),
        private val firstPageHasMore: Boolean = false,
    ) : ManageStorageAccess by base {
        val usageGates = mutableListOf<CompletableDeferred<StorageUsage>>()
        val keepGates = mutableListOf<CompletableDeferred<KeepMediaPeriod>>()
        val chatGates = mutableListOf<CompletableDeferred<List<ChatStorageEntry>>>()
        val usageStarts get() = usageGates.size
        val keepStarts get() = keepGates.size
        val chatStarts get() = chatGates.size

        override suspend fun usage(): StorageUsage {
            val gate = CompletableDeferred<StorageUsage>().also { usageGates += it }
            return gate.await()
        }

        override suspend fun keepMedia(): KeepMediaPeriod {
            val gate = CompletableDeferred<KeepMediaPeriod>().also { keepGates += it }
            return gate.await()
        }

        override suspend fun chats(cursor: StorageCursor?): StoragePage<ChatStorageEntry> {
            val items = CompletableDeferred<List<ChatStorageEntry>>().also { chatGates += it }.await()
            val next = if (firstPageHasMore && cursor == null) StorageCursor(AutoCloseable {}) else null
            return StoragePage(items, next)
        }
    }
}
