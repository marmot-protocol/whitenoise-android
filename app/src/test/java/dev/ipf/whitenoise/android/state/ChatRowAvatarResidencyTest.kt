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
            val windows = windowFlow(rows)
            val reads = CompletableDeferred<Unit>()
            val started = mutableListOf<Int>()
            residency(windows, started) { reads.await() }
            runCurrent()
            assertEquals("fills overlap, nearest rows first", (0 until CHAT_ROW_PARALLEL_FILLS).toList(), started)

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
            val filled = mutableListOf<Int>()
            residency(windowFlow(rows), filled)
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
            val windows = windowFlow(rows)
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
            val windows = windowFlow(rows)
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
            val attempts = mutableListOf<Int>()
            val firstRead = CompletableDeferred<Unit>()
            residency(windowFlow(rows), attempts, publish = { it != 2 || attempts.count { row -> row == 2 } > 1 }) {
                if (it == 2 && attempts.count { row -> row == 2 } == 1) firstRead.await()
            }
            runCurrent()
            AvatarLoadRecovery.onNetworkRestored()
            runCurrent()
            firstRead.complete(Unit)
            runCurrent()
            assertEquals(2, attempts.count { it == 2 })
            assertTrue(ChatRowAvatarPixels.contains(key(2), EDGE))
        }

    @Test
    fun aFarRowWithNoStoredCopyDecodesOnlyOnceItNearsTheViewport() =
        runTest {
            val rows = (0 until ROWS).toList()
            val windows = windowFlow(rows)
            val attempts = mutableListOf<Int>()
            residency(windows, attempts, edge = SMALL_EDGE, stored = { it < 20 })
            runCurrent()
            runCurrent()
            assertTrue("rows with a stored copy fill past the decode range", (0 until 20).all { held(it) })
            val far = 20 until ROWS
            assertEquals("far rows without one wait instead of decoding", emptyList<Int>(), far.filter(::held))
            assertEquals("a waiting row is tried once", far.toList(), attempts.filter { it >= 20 })

            windows.value = ChatRowAvatarWindow(rows, 24, 27, forward = true)
            runCurrent()
            assertTrue("rows near the new viewport decode", (20..35).all(::held))
            assertEquals("rows still far keep waiting", emptyList<Int>(), (36 until ROWS).filter(::held))
            assertEquals((36 until ROWS).toList(), attempts.filter { it >= 36 })
        }

    @Test
    fun aFarPictureInASparseListDoesNotDecodeOnOpen() =
        runTest {
            val rows = (0 until ROWS).toList()
            val pictured = setOf(0, 1, ROWS - 1)
            val attempts = mutableListOf<Int>()
            val decoded = mutableListOf<Int>()
            residency(
                windowFlow(rows),
                attempts,
                edge = SMALL_EDGE,
                stored = { false },
                decoded = decoded,
                keyOf = { row -> key(row).takeIf { row in pictured } },
            )
            runCurrent()
            assertEquals("pictured rows in the viewport decode", listOf(0, 1), decoded.sorted())
            assertEquals("the far picture is tried once", 1, attempts.count { it == ROWS - 1 })
            assertTrue("the far picture waits for the viewport", !held(ROWS - 1))
        }

    @Test
    fun aDeferredRowThatDecodedReadsItsStoredCopyAfterEviction() =
        runTest {
            val rows = (0 until ROWS).toList()
            val windows = windowFlow(rows)
            val decoded = mutableListOf<Int>()
            residency(
                windows,
                mutableListOf(),
                edge = SMALL_EDGE,
                stored = { it < 20 || it in decoded },
                decoded = decoded,
            )
            runCurrent()
            windows.value = ChatRowAvatarWindow(rows, 24, 27, forward = true)
            runCurrent()
            assertTrue("row 30 decodes near the viewport", 30 in decoded)

            windows.value = ChatRowAvatarWindow(rows, 0, 3, forward = true)
            runCurrent()
            ChatRowAvatarPixels.evictStoredAvatars { it == key(30) }
            windows.value = ChatRowAvatarWindow(rows, 0, 3, forward = false)
            runCurrent()
            assertTrue("the far row reads its stored copy again", held(30))
            assertEquals("it decoded only once", 1, decoded.count { it == 30 })
        }

    @Test
    fun theWorkerStopsOnceItsOwnerHasGone() =
        runTest {
            val rows = (0 until ROWS).toList()
            val owned = AtomicBoolean(true)
            val started = mutableListOf<Int>()
            val worker =
                residency(windowFlow(rows), started, owns = owned::get) {
                    if (started.size == 2) owned.set(false)
                }
            runCurrent()
            assertTrue(worker.isCompleted)
            assertEquals("no fill starts after the owner leaves", CHAT_ROW_PARALLEL_FILLS, started.size)
            assertTrue(ChatRowAvatarPixels.contains(key(0), EDGE))
            val published = (1 until ROWS).filter { ChatRowAvatarPixels.contains(key(it), EDGE) }
            assertEquals("no pixels are published for a gone owner", emptyList<Int>(), published)
        }

    private fun windowFlow(rows: List<Int>) =
        MutableStateFlow<ChatRowAvatarWindow<Int>?>(
            ChatRowAvatarWindow(rows, 0, 3, forward = true),
        )

    @Suppress("LongParameterList")
    private fun TestScope.residency(
        windows: MutableStateFlow<ChatRowAvatarWindow<Int>?>,
        attempts: MutableList<Int>,
        owns: () -> Boolean = { true },
        publish: (Int) -> Boolean = { true },
        edge: Int = EDGE,
        stored: (Int) -> Boolean = { true },
        decoded: MutableList<Int> = mutableListOf(),
        keyOf: (Int) -> String? = ::key,
        read: suspend (Int) -> Unit = {},
    ) = backgroundScope.launch {
        keepRowAvatarsResident(windows, edge, owns, keyOf) { window, index, key, start ->
            val row = window.rows[index]
            attempts += row
            read(row)
            val decodes = !stored(row)
            when {
                decodes && !start.mayDecode -> RowFill.DEFERRED
                publish(row) &&
                    owns() &&
                    ChatRowAvatarPixels.put(key, ChatRowAvatarPixels.Entry(image(edge), edge), start.epoch) -> {
                    if (decodes) decoded += row
                    RowFill.FILLED
                }
                else -> RowFill.MISSING
            }
        }
    }

    private fun key(row: Int) = "${STORED_AVATAR_KEY_PREFIX}acct:row$row@1"

    private fun held(row: Int) = ChatRowAvatarPixels.contains(key(row), SMALL_EDGE)

    private fun image(edge: Int = EDGE) = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888).asImageBitmap()

    private companion object {
        const val EDGE = 512
        const val SMALL_EDGE = 64
        const val ROWS = 40
    }
}
