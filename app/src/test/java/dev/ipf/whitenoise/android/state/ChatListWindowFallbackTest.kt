package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PresentationVersionFfi
import dev.ipf.marmotkit.PresentedChatListSnapshotFfi
import dev.ipf.marmotkit.PresentedChatListUpdateFfi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ChatListWindowFallbackTest {
    @Test
    fun sortedFolderOpensEveryRowAndClosesItsOnlyNativeHandle() =
        runBlocking {
            val whole = ScriptedPresentedList(rows = (0..250).map { "row-$it" })
            val sources =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, _ -> error("Sorted folders must not use bounded windows") },
                    openChats = { _, _ -> error("This test owns only the list source") },
                    openPresentedChatList = { whole.handle },
                )
            val windows = sources.openFolderSource("acct", complete = true)
            assertEquals(251, windows.rows.size)
            var replaced = false
            val receiver = launch { windows.receive { _, _ -> replaced = true } }
            whole.emit(2uL, (0..251).map { "row-$it" })
            awaitConditionPolling(5_000, 5L) { replaced }
            assertEquals(252, windows.rows.size)
            receiver.cancel()
            receiver.join()
            windows.close()
            assertTrue(windows.closed)
            withTimeout(5_000) { windows.awaitReleased() }
            assertEquals(1, whole.releaseCount)
            windows.close()
            assertEquals(1, whole.releaseCount)
        }

    @Test
    fun fallsBackToTheWholeListWhenWindowsAreRefused() =
        runBlocking {
            val whole = ScriptedPresentedList(rows = listOf("a", "b"))
            var refusals = 0
            val windows =
                ChatListWindowSet.open(
                    "acct",
                    openWindow = { _, _ ->
                        refusals += 1
                        throw MarmotKitException.ChatPresentationNotReady()
                    },
                    openFallback = { whole.handle },
                )
            assertEquals(1, refusals)
            assertEquals(listOf("a", "b"), windows.rows.map { it.row.groupIdHex })
            assertNull(windows.installed(ChatListViewFfi.ARCHIVED))
            assertNull(windows.pageForward(ChatListViewFfi.CHATS))
            var replacements = 0
            val receiver = launch { windows.receive { _, _ -> replacements += 1 } }
            whole.emit(sequence = 2uL, rows = listOf("a", "b", "c"))
            awaitConditionPolling(5_000, 5L) { replacements == 1 }
            assertEquals(3, windows.rows.size)
            whole.close()
            receiver.join()
        }

    @Test
    fun refusedWindowsWithoutFallbackPropagate() =
        runBlocking {
            val failure =
                runCatching {
                    ChatListWindowSet.open("acct", openWindow = { _, _ ->
                        throw MarmotKitException.ChatWindowQuery("x")
                    })
                }.exceptionOrNull()
            assertTrue(failure is MarmotKitException.ChatWindowQuery)
        }

    @Test
    fun presentedFramesBecomeWholeListWindows() =
        runBlocking {
            val whole = ScriptedPresentedList(rows = listOf("a"))
            val snapshot = whole.handle.snapshot()
            assertEquals(ChatListViewFfi.CHATS, snapshot?.view)
            assertEquals(false, snapshot?.hasMoreAfter)
            assertEquals(ChatListAnchorOutcomeFfi.Top, snapshot?.anchor)
            assertEquals(snapshot, whole.handle.page(1uL, ChatListPageDirectionFfi.FORWARD, 50u))
        }
}

private class ScriptedPresentedList(
    rows: List<String>,
) {
    var releaseCount = 0
        private set
    private val updates = Channel<PresentedChatListUpdateFfi>(Channel.UNLIMITED)
    private val initial = update(1uL, rows)
    val handle =
        PresentedChatListWindowHandle(
            snapshotOnce = { initial },
            nextUpdate = { updates.receiveCatching().getOrNull() },
            release = {
                releaseCount += 1
                updates.close()
            },
        )

    fun emit(
        sequence: ULong,
        rows: List<String>,
    ) = check(updates.trySend(update(sequence, rows)).isSuccess)

    fun close() = updates.close()

    private fun update(
        sequence: ULong,
        rows: List<String>,
    ) = PresentedChatListUpdateFfi(
        subscriptionGeneration = "gen",
        sequence = sequence,
        snapshot = PresentedChatListSnapshotFfi(rows.map(::presentedRow), PresentationVersionFfi(byteArrayOf(), 0uL)),
    )
}
