package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.core.AvatarLoadRecovery
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.core.STORED_AVATAR_KEY_PREFIX
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatRowAvatarResidencyTest {
    @After
    fun clear() {
        ChatRowAvatarPixels.evictStoredAvatars { true }
    }

    @Test
    fun scrollingReordersWorkWithoutCancellingAFillInProgress() =
        runTest {
            val rows = (0 until ROWS).toList()
            val windows = MutableStateFlow<ChatRowAvatarWindow<Int>?>(ChatRowAvatarWindow(rows, 0, 3, forward = true))
            val reads = CompletableDeferred<Unit>()
            val started = mutableListOf<Int>()
            residency(windows, started) { reads.await() }
            runCurrent()
            assertEquals("fills overlap, nearest rows first", (0 until CHAT_ROW_PARALLEL_FILLS).toList(), started)

            // The viewport jumps several times while those reads are still in progress.
            listOf(10, 20, 30).forEach { first ->
                windows.value = ChatRowAvatarWindow(rows, first, first + 3, forward = true)
                runCurrent()
            }
            reads.complete(Unit)
            runCurrent()

            val first = (0 until CHAT_ROW_PARALLEL_FILLS).toList()
            assertEquals("the latest viewport leads once a fill finishes", 30, started[CHAT_ROW_PARALLEL_FILLS])
            assertTrue("fills in progress are not cancelled", first.all { ChatRowAvatarPixels.contains(key(it), EDGE) })
            assertEquals("no row is read twice", started.size, started.toSet().size)
        }

    @Test
    fun aListLargerThanTheTierFillsWhatFitsAndParks() =
        runTest {
            val rows = (0 until ChatRowAvatarPixels.capacity(EDGE) * 3).toList()
            val windows = MutableStateFlow<ChatRowAvatarWindow<Int>?>(ChatRowAvatarWindow(rows, 0, 3, forward = true))
            val filled = mutableListOf<Int>()
            residency(windows, filled)
            runCurrent()
            val afterFirstPass = filled.size

            runCurrent()

            assertTrue("fills stop below capacity", afterFirstPass < ChatRowAvatarPixels.capacity(EDGE))
            assertEquals("the worker parks instead of refilling evicted rows", afterFirstPass, filled.size)
            assertTrue(filled.all { ChatRowAvatarPixels.contains(key(it), EDGE) })
        }

    @Test
    fun aRowWithNothingToShowRetriesOnlyAfterRecovery() =
        runTest {
            val rows = (0 until 4).toList()
            val windows = MutableStateFlow<ChatRowAvatarWindow<Int>?>(ChatRowAvatarWindow(rows, 0, 3, forward = true))
            val attempts = mutableListOf<Int>()
            val available = AtomicBoolean(false)
            residency(windows, attempts, publish = { it != 2 || available.get() })
            runCurrent()
            windows.value = ChatRowAvatarWindow(rows, 1, 3, forward = false)
            runCurrent()
            assertEquals(1, attempts.count { it == 2 })

            available.set(true)
            AvatarLoadRecovery.onNetworkRestored()
            runCurrent()

            assertEquals(2, attempts.count { it == 2 })
            assertTrue(ChatRowAvatarPixels.contains(key(2), EDGE))
        }

    @Test
    fun aSlowFillLeavesTheOtherSlotsFollowingTheViewport() =
        runTest {
            val rows = (0 until ChatRowAvatarPixels.capacity(EDGE) * 3).toList()
            val windows = MutableStateFlow<ChatRowAvatarWindow<Int>?>(ChatRowAvatarWindow(rows, 0, 3, forward = true))
            val slowRead = CompletableDeferred<Unit>()
            val started = mutableListOf<Int>()
            residency(windows, started) { if (it == 0) slowRead.await() }
            runCurrent()
            val far = rows.size - 4

            windows.value = ChatRowAvatarWindow(rows, far, far + 3, forward = true)
            runCurrent()

            assertTrue("rows in the new viewport fill while row 0 still reads", started.contains(far))
            assertTrue(ChatRowAvatarPixels.contains(key(far), EDGE))
            slowRead.complete(Unit)
        }

    @Test
    fun aFailureThatStartedBeforeRecoveryIsRetried() =
        runTest {
            val rows = (0 until 4).toList()
            val windows = MutableStateFlow<ChatRowAvatarWindow<Int>?>(ChatRowAvatarWindow(rows, 0, 3, forward = true))
            val attempts = mutableListOf<Int>()
            val firstRead = CompletableDeferred<Unit>()
            residency(windows, attempts, publish = { it != 2 || attempts.count { row -> row == 2 } > 1 }) {
                if (it == 2 && attempts.count { row -> row == 2 } == 1) firstRead.await()
            }
            runCurrent()

            // Avatar loading recovers while row 2's first fill is still reading; that fill then finds nothing.
            AvatarLoadRecovery.onNetworkRestored()
            runCurrent()
            firstRead.complete(Unit)
            runCurrent()

            assertEquals(2, attempts.count { it == 2 })
            assertTrue(ChatRowAvatarPixels.contains(key(2), EDGE))
        }

    @Test
    fun theWorkerStopsOnceItsOwnerHasGone() =
        runTest {
            val rows = (0 until ROWS).toList()
            val windows = MutableStateFlow<ChatRowAvatarWindow<Int>?>(ChatRowAvatarWindow(rows, 0, 3, forward = true))
            val owned = AtomicBoolean(true)
            val started = mutableListOf<Int>()
            // The owner leaves while the second fill reads.
            val worker = residency(windows, started, owns = owned::get) { if (started.size == 2) owned.set(false) }

            runCurrent()

            assertTrue(worker.isCompleted)
            assertEquals("no fill starts after the owner leaves", CHAT_ROW_PARALLEL_FILLS, started.size)
            assertTrue(ChatRowAvatarPixels.contains(key(0), EDGE))
            val published = (1 until ROWS).filter { ChatRowAvatarPixels.contains(key(it), EDGE) }
            assertEquals("no pixels are published for a gone owner", emptyList<Int>(), published)
        }

    private fun TestScope.residency(
        windows: MutableStateFlow<ChatRowAvatarWindow<Int>?>,
        attempts: MutableList<Int>,
        owns: () -> Boolean = { true },
        publish: (Int) -> Boolean = { true },
        read: suspend (Int) -> Unit = {},
    ) = backgroundScope.launch {
        keepRowAvatarsResident(windows, EDGE, owns, ::key) { window, index, key, epoch ->
            val row = window.rows[index]
            attempts += row
            read(row)
            publish(row) && owns() && ChatRowAvatarPixels.put(key, image(), EDGE, epoch)
        }
    }

    private fun key(row: Int) = "${STORED_AVATAR_KEY_PREFIX}acct:row$row@1"

    private fun image() = Bitmap.createBitmap(EDGE, EDGE, Bitmap.Config.ARGB_8888).asImageBitmap()

    private companion object {
        const val EDGE = 512
        const val ROWS = 40
    }
}
