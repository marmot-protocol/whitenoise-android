package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** MDK delivers transfer state changes without coalescing, so the engine's feed alone decides each transfer. */
class NativeAttachmentFeedTest {
    @Test
    fun `feed states are reported in order and ready ends the wait`() =
        runBlocking {
            val feed = newFeed()
            launch {
                delay(30)
                feed.deliver(AttachmentTransferStateFfi.DOWNLOADING)
                delay(30)
                feed.deliver(AttachmentTransferStateFfi.READY)
            }
            val states = mutableListOf<AttachmentTransferStateFfi>()
            withTimeout(WAIT_MILLIS) {
                awaitNativeAttachment(feed = feed, onState = { states += it }) { AttachmentTransferStateFfi.QUEUED }
            }
            assertEquals(
                listOf(
                    AttachmentTransferStateFfi.NOT_REQUESTED,
                    AttachmentTransferStateFfi.QUEUED,
                    AttachmentTransferStateFfi.DOWNLOADING,
                    AttachmentTransferStateFfi.READY,
                ),
                states,
            )
            assertEquals("one pre-demand read and one per delivered state", 3, feed.reads.get())
            assertTrue(feed.closed.get())
        }

    @Test
    fun `a terminal snapshot from the feed is thrown as the terminal exception`() =
        runBlocking {
            val feed = newFeed().apply { deliver(AttachmentTransferStateFfi.FAILED) }
            val failure =
                assertAwaitThrows(NativeAttachmentTerminalException::class.java, feed) {
                    AttachmentTransferStateFfi.QUEUED
                }
            assertEquals(AttachmentTransferStateFfi.FAILED, failure.state)
            assertTrue(feed.closed.get())
        }

    @Test
    fun `the feed's typed failure is not replaced`() =
        runBlocking {
            val typed = MarmotKitException.InvalidMediaReference("synthetic integrity failure")
            val feed = newFeed().apply { fail(typed) }
            val failure =
                assertAwaitThrows(MarmotKitException.InvalidMediaReference::class.java, feed) {
                    AttachmentTransferStateFfi.QUEUED
                }
            assertSame(typed, failure)
            assertTrue(feed.closed.get())
        }

    @Test
    fun `a pause that ends within the grace continues to ready`() =
        runBlocking {
            val feed = newFeed()
            launch {
                delay(30)
                feed.deliver(AttachmentTransferStateFfi.DOWNLOADING)
                feed.deliver(AttachmentTransferStateFfi.READY)
            }
            val states = mutableListOf<AttachmentTransferStateFfi>()
            withTimeout(WAIT_MILLIS) {
                awaitNativeAttachment(
                    open = { feed },
                    onState = { states += it },
                    pausedGraceMillis = PAUSE_GRACE_MILLIS,
                ) { AttachmentTransferStateFfi.PAUSED }
            }
            assertEquals(AttachmentTransferStateFfi.READY, states.last())
            assertTrue(feed.closed.get())
        }

    /** #3819: a resumed transfer reaching READY while slots are taken ends observation and withdraws its request. */
    @Test
    fun `a resumed transfer reaching ready while its slot request queues finishes at once`() =
        runPausedSlotRace(waitForPausedFirst = true) { gate, feed ->
            feed.deliver(AttachmentTransferStateFfi.DOWNLOADING)
            awaitUntil { gate.isQueuedForTest("paused") }
            feed.deliver(AttachmentTransferStateFfi.READY)
        }.let { (gate, feed) ->
            assertFalse("the queued slot request was withdrawn", gate.isQueuedForTest("paused"))
            assertTrue(feed.closed.get())
        }

    @Test
    fun `a pause that ends ready finishes without waiting for a slot`() {
        runPausedSlotRace(waitForPausedFirst = false) { _, feed ->
            feed.deliver(AttachmentTransferStateFfi.READY)
        }
    }

    @Test
    fun `a pause that outlasts the grace ends observation`() =
        runBlocking {
            val feed = newFeed()
            assertAwaitThrows(NativeAttachmentPausedException::class.java, feed, PAUSE_GRACE_MILLIS) {
                AttachmentTransferStateFfi.PAUSED
            }
            assertTrue(feed.closed.get())
        }

    /** #4901: a demand MDK leaves NOT_REQUESTED fails at once and frees its slot. */
    @Test
    fun `a demand mdk does not admit fails at once and frees its slot`() =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val feed = newFeed()
            val failure =
                withTimeout(WAIT_MILLIS) {
                    runCatching {
                        gate.withPermit("refused", ACCOUNT, AttachmentDownloadPriority.Automatic) {
                            awaitNativeAttachment(open = { feed }) { AttachmentTransferStateFfi.NOT_REQUESTED }
                        }
                    }.exceptionOrNull()
                }
            assertTrue("$failure", failure is NativeAttachmentNotAdmittedException)
            assertTrue(feed.closed.get())
            withTimeout(WAIT_MILLIS) { gate.withPermit("next", ACCOUNT, AttachmentDownloadPriority.Automatic) {} }
        }

    /** #4901: once a tap escalates the download during a pause, observation keeps waiting past the grace. */
    @Test
    fun `a download escalated during its pause keeps waiting past the grace`() =
        runBlocking {
            val feed = newFeed()
            val escalated = AtomicBoolean(false)
            launch {
                delay(PAUSE_GRACE_MILLIS / 2)
                escalated.set(true)
                delay(PAUSE_GRACE_MILLIS * 3)
                feed.deliver(AttachmentTransferStateFfi.DOWNLOADING)
                feed.deliver(AttachmentTransferStateFfi.READY)
            }
            val states = mutableListOf<AttachmentTransferStateFfi>()
            withTimeout(WAIT_MILLIS) {
                awaitNativeAttachment(
                    open = { feed },
                    onState = { states += it },
                    pausedGraceMillis = PAUSE_GRACE_MILLIS,
                    escalated = escalated::get,
                ) { AttachmentTransferStateFfi.PAUSED }
            }
            assertEquals(AttachmentTransferStateFfi.READY, states.last())
        }

    private fun runPausedSlotRace(
        waitForPausedFirst: Boolean,
        deliver: suspend (AttachmentDownloadGate, ScriptedMediaSendTransferFeed) -> Unit,
    ): Pair<AttachmentDownloadGate, ScriptedMediaSendTransferFeed> =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val feed = newFeed()
            val otherDone = CompletableDeferred<Unit>()
            val observer =
                async {
                    gate.withPermit("paused", ACCOUNT, AttachmentDownloadPriority.Automatic) {
                        awaitNativeAttachment(open = { feed }) { AttachmentTransferStateFfi.PAUSED }
                    }
                }
            if (waitForPausedFirst) awaitUntil { gate.isAdmitted("paused") }
            val other =
                async {
                    gate.withPermit("other", ACCOUNT, AttachmentDownloadPriority.Automatic) { otherDone.await() }
                }
            awaitUntil { gate.isAdmitted("other") }
            deliver(gate, feed)
            withTimeout(WAIT_MILLIS) { observer.await() }
            assertTrue("the other download still holds the only slot", other.isActive)
            otherDone.complete(Unit)
            other.await()
            gate to feed
        }

    private fun newFeed() = ScriptedMediaSendTransferFeed(AttachmentTransferStateFfi.NOT_REQUESTED)

    private fun <T : Throwable> assertAwaitThrows(
        type: Class<T>,
        feed: ScriptedMediaSendTransferFeed,
        pausedGraceMillis: Long = 0L,
        requestDemand: suspend () -> AttachmentTransferStateFfi?,
    ): T =
        assertThrows(type) {
            runBlocking {
                withTimeout(WAIT_MILLIS) {
                    awaitNativeAttachment(
                        open = { feed },
                        pausedGraceMillis = pausedGraceMillis,
                        demand = requestDemand,
                    )
                }
            }
        }

    private suspend fun awaitUntil(condition: () -> Boolean) {
        withTimeout(WAIT_MILLIS) { while (!condition()) delay(1) }
    }

    private companion object {
        const val WAIT_MILLIS = 5_000L
        const val PAUSE_GRACE_MILLIS = 200L
        const val ACCOUNT = "account-a"
    }
}
