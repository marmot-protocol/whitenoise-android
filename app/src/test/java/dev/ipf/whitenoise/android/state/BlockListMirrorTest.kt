package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class BlockListMirrorTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun installMain() = Dispatchers.setMain(mainDispatcher)

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun Job?.drain() {
        val job = this ?: return
        runBlocking { awaitUntil { job.isCompleted } }
    }

    private suspend fun awaitUntil(condition: () -> Boolean) {
        withTimeout(5_000) {
            while (!condition()) {
                mainDispatcher.scheduler.advanceUntilIdle()
                delay(5)
            }
        }
    }

    @Test
    fun installsSnapshotThenReplacements() =
        runBlocking {
            val subscription = FakeBlockList(initial = snapshot(1uL, "AA", "bb"))
            val mirror = BlockListMirror()
            mirror.bind("acct") { subscription }
            awaitUntil { mirror.revision == 1uL }
            assertTrue(mirror.isBlocked("aa"))
            assertTrue(mirror.isBlocked("BB"))
            assertFalse(mirror.isBlocked("cc"))
            subscription.emit(snapshot(2uL, "cc"))
            awaitUntil { mirror.revision == 2uL }
            assertFalse(mirror.isBlocked("aa"))
            assertTrue(mirror.isBlocked("cc"))
            mirror.stop().drain()
        }

    @Test
    fun ignoresOlderRevisions() {
        val mirror = BlockListMirror()
        mirror.install(snapshot(5uL, "aa"))
        mirror.install(snapshot(4uL, "zz"))
        assertEquals(listOf("aa"), mirror.users.map { it.publicKey })
    }

    @Test
    fun stopClearsAndRebindRestarts() =
        runBlocking {
            val mirror = BlockListMirror()
            mirror.bind("acct") { FakeBlockList(initial = snapshot(1uL, "aa")) }
            awaitUntil { mirror.revision == 1uL }
            mirror.stop().drain()
            assertEquals(null, mirror.accountRef)
            assertTrue(mirror.users.isEmpty())
            mirror.bind("acct") { FakeBlockList(initial = snapshot(7uL, "dd")) }
            awaitUntil { mirror.revision == 7uL }
            assertTrue(mirror.isBlocked("dd"))
            mirror.stop().drain()
        }

    @Test
    fun boundMirrorAnswersWithoutReading() =
        runBlocking {
            val mirror = BlockListMirror()
            mirror.bind("acct") { FakeBlockList(initial = snapshot(1uL, "aa"), endAfterSnapshot = true) }
            awaitUntil { mirror.revision == 1uL }
            var reads = 0
            val read: suspend () -> Boolean = { true.also { reads += 1 } }
            assertEquals(true, resolveBlockedState(mirror, "acct", "AA", read))
            assertEquals(false, resolveBlockedState(mirror, "acct", "bb", read))
            assertEquals(0, reads)
            assertNull(mirror.blockedOrNull("other", "aa"))
            assertNull(mirror.blockedOrNull(null, "aa"))
            mirror.stop().drain()
        }

    @Test
    fun unboundMirrorUsesTheAuthoritativeRead() =
        runBlocking {
            assertEquals(true, resolveBlockedState(BlockListMirror(), "acct", "aa") { true })
            assertEquals(false, resolveBlockedState(BlockListMirror(), "acct", "aa") { false })
        }

    @Test
    fun failedReadStaysUnknown() =
        runBlocking {
            val unavailable =
                resolveBlockedState(BlockListMirror(), "acct", "aa") {
                    throw MarmotKitException.BlockListUnavailable()
                }
            assertNull(unavailable)
        }

    @Test
    fun unavailableMirrorWithLoadedRevisionFallsBackToAuthoritativeRead() =
        runBlocking {
            val mirror = BlockListMirror()
            mirror.bind("acct") { FakeBlockList(initial = snapshot(1uL), endAfterSnapshot = true) }
            awaitUntil { mirror.revision == 1uL }
            assertEquals(false, mirror.blockedOrNull("acct", "aa"))

            mirror.markUnavailable()
            assertNull(mirror.blockedOrNull("acct", "aa"))

            var reads = 0
            assertEquals(true, resolveBlockedState(mirror, "acct", "aa") { true.also { reads += 1 } })
            assertEquals(1, reads)
            assertNull(
                resolveBlockedState(mirror, "acct", "aa") {
                    reads += 1
                    throw MarmotKitException.BlockListUnavailable()
                },
            )
            assertEquals(2, reads)
            mirror.stop().drain()
        }

    @Test
    fun recoveryAfterUnavailableNeverExposesAvailableWithStaleBlockedIds() =
        runBlocking {
            val done = AtomicBoolean(false)
            val activeMirror = AtomicReference<BlockListMirror?>(null)
            val observedFailOpen = AtomicReference<String?>(null)
            val reader =
                thread(name = "blocklist-atomic-reader") {
                    while (!done.get() && observedFailOpen.get() == null) {
                        val mirror = activeMirror.get() ?: continue
                        if (mirror.blockedOrNull("acct", "aa") == false) {
                            observedFailOpen.compareAndSet(null, "blockedOrNull observed false during recovery")
                        }
                        if (mirror.automaticHoldFor("acct", "aa") == null) {
                            observedFailOpen.compareAndSet(null, "automaticHoldFor observed null during recovery")
                        }
                    }
                }
            val mirrors = mutableListOf<BlockListMirror>()
            try {
                repeat(50) {
                    val mirror = BlockListMirror().also(mirrors::add)
                    mirror.bind("acct") { FakeBlockList(initial = snapshot(1uL), endAfterSnapshot = true) }
                    awaitUntil { mirror.revision == 1uL }
                    mirror.markUnavailable()
                    activeMirror.set(mirror)
                    mirror.install(snapshot(2uL, "aa"))
                    assertEquals(true, mirror.blockedOrNull("acct", "aa"))
                    assertEquals(AutomaticAttachmentHold.BlockedSender, mirror.automaticHoldFor("acct", "aa"))
                    activeMirror.set(null)
                }
            } finally {
                done.set(true)
                reader.join(5_000L)
                mirrors.forEach { it.stop().drain() }
            }
            assertNull(observedFailOpen.get())
        }

    @Test
    fun unboundMirrorFailsClosedForAutomaticHoldAndIsBlockedOrUnresolved() =
        runBlocking {
            val mirror = BlockListMirror()
            assertEquals(AutomaticAttachmentHold.BlockStateUnavailable, mirror.automaticHoldFor("acct-a", "aa"))
            assertEquals(AutomaticAttachmentHold.BlockStateUnavailable, mirror.automaticHoldFor(null, "aa"))
            assertTrue(mirror.isBlockedOrUnresolved("acct-a", "aa"))
            assertTrue(mirror.isBlockedOrUnresolved(null, "aa"))

            val gate = Channel<BlockListSubscriptionInterface>(1)
            mirror.bind("acct-a") { runBlocking { gate.receive() } }
            assertEquals(AutomaticAttachmentHold.BlockStateUnavailable, mirror.automaticHoldFor("acct-a", "aa"))
            assertTrue(mirror.isBlockedOrUnresolved("acct-a", "aa"))

            gate.trySend(FakeBlockList(initial = snapshot(1uL, "bb"), endAfterSnapshot = true))
            awaitUntil { mirror.revision == 1uL }
            assertNull(mirror.automaticHoldFor("acct-a", "aa"))
            assertFalse(mirror.isBlockedOrUnresolved("acct-a", "aa"))
            assertEquals(AutomaticAttachmentHold.BlockedSender, mirror.automaticHoldFor("acct-a", "BB"))
            assertTrue(mirror.isBlockedOrUnresolved("acct-a", "BB"))
            assertEquals(AutomaticAttachmentHold.BlockStateUnavailable, mirror.automaticHoldFor("acct-b", "aa"))
            assertTrue(mirror.isBlockedOrUnresolved("acct-b", "aa"))

            mirror.stop().drain()
            assertEquals(AutomaticAttachmentHold.BlockStateUnavailable, mirror.automaticHoldFor("acct-a", "aa"))
            assertTrue(mirror.isBlockedOrUnresolved("acct-a", "aa"))
        }
}

private fun snapshot(
    revision: ULong,
    vararg publicKeys: String,
) = BlockListSnapshotFfi(revision, publicKeys.map { BlockedUserFfi(it, isPrivate = false, createdAtMs = 1L) })

private class FakeBlockList(
    private val initial: BlockListSnapshotFfi,
    private val endAfterSnapshot: Boolean = false,
) : BlockListSubscriptionInterface {
    private val updates = Channel<BlockListSnapshotFfi>(Channel.UNLIMITED)

    override fun snapshot(): BlockListSnapshotFfi = initial

    override suspend fun next(): BlockListSnapshotFfi? {
        if (endAfterSnapshot) return null
        return updates.receiveCatching().getOrNull()
    }

    fun emit(snapshot: BlockListSnapshotFfi) = check(updates.trySend(snapshot).isSuccess)
}
