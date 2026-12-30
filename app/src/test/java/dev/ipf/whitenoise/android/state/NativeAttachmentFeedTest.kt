package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** MDK delivers transfer state changes without coalescing, so the engine's feed alone decides each transfer. */
class NativeAttachmentFeedTest {
    /** A feed that hands out exactly the snapshots a test chooses to deliver. */
    private class ScriptedFeed : NativeTransferFeed {
        private val deliveries = Channel<Result<AttachmentTransferSnapshotFfi?>>(Channel.UNLIMITED)
        val closed = AtomicBoolean()
        val reads = AtomicInteger()

        /** Blocks like the engine until the test delivers a snapshot or the owner closes the feed. */
        override suspend fun next(): AttachmentTransferSnapshotFfi? {
            reads.incrementAndGet()
            return deliveries.receive().getOrThrow()
        }

        /** Closing wakes a blocked read with end of stream, as the real handle does. */
        override fun close() {
            closed.set(true)
            deliveries.trySend(Result.success(null))
        }

        /** Delivers one complete one-target replacement. */
        fun deliver(
            state: AttachmentTransferStateFfi,
            policyBlockReason: PolicyBlockReasonFfi? = null,
        ) {
            deliveries.trySend(
                Result.success(AttachmentTransferSnapshotFfi(listOf(status(state, policyBlockReason)))),
            )
        }

        /** Makes the next read fail with the engine's own typed error. */
        fun fail(error: Throwable) {
            deliveries.trySend(Result.failure(error))
        }
    }

    /** Every state the feed delivers is reported in order, and READY ends observation without another read. */
    @Test
    fun `feed states are reported in order and ready ends the wait`() =
        runBlocking {
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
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

    /** A terminal state the feed delivers is thrown as the terminal exception. */
    @Test
    fun `a terminal snapshot from the feed is thrown as the terminal exception`() =
        runBlocking {
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            feed.deliver(AttachmentTransferStateFfi.FAILED)
            val failure =
                assertThrows(NativeAttachmentTerminalException::class.java) {
                    runBlocking {
                        withTimeout(WAIT_MILLIS) {
                            awaitNativeAttachment(feed = feed) { AttachmentTransferStateFfi.QUEUED }
                        }
                    }
                }
            assertEquals(AttachmentTransferStateFfi.FAILED, failure.state)
            assertTrue(feed.closed.get())
        }

    /** The engine's own typed failure reaches the caller unchanged. */
    @Test
    fun `the feed's typed failure is not replaced`() =
        runBlocking {
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            val typed = MarmotKitException.InvalidMediaReference("synthetic integrity failure")
            feed.fail(typed)
            val failure =
                assertThrows(MarmotKitException.InvalidMediaReference::class.java) {
                    runBlocking {
                        withTimeout(WAIT_MILLIS) {
                            awaitNativeAttachment(feed = feed) { AttachmentTransferStateFfi.QUEUED }
                        }
                    }
                }
            assertSame(typed, failure)
            assertTrue(feed.closed.get())
        }

    /** A pause that ends inside the grace lets observation follow the transfer to READY. */
    @Test
    fun `a pause that ends within the grace continues to ready`() =
        runBlocking {
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            val states = mutableListOf<AttachmentTransferStateFfi>()
            withTimeout(WAIT_MILLIS) {
                awaitNativeAttachment(
                    open = { feed },
                    onState = { state ->
                        states += state
                        // Resume only once the pause is observed, without racing a timer against Dispatchers.IO.
                        if (state == AttachmentTransferStateFfi.PAUSED) {
                            feed.deliver(AttachmentTransferStateFfi.DOWNLOADING)
                            feed.deliver(AttachmentTransferStateFfi.READY)
                        }
                    },
                    pausedGraceMillis = NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS,
                ) { AttachmentTransferStateFfi.PAUSED }
            }
            assertEquals(
                listOf(
                    AttachmentTransferStateFfi.NOT_REQUESTED,
                    AttachmentTransferStateFfi.PAUSED,
                    AttachmentTransferStateFfi.DOWNLOADING,
                    AttachmentTransferStateFfi.READY,
                ),
                states,
            )
            assertTrue(feed.closed.get())
        }

    /** #3819: a resumed transfer reaching READY while slots are taken ends observation and withdraws its request. */
    @Test
    fun `a resumed transfer reaching ready while its slot request queues finishes at once`() =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            val otherDone = CompletableDeferred<Unit>()
            val observer = async { observeWithSlot(gate, feed) }
            // The observer must own the only slot first, so "other" can only get it through the pause.
            withTimeout(WAIT_MILLIS) { while (!gate.isAdmitted("paused")) delay(1) }
            val other = async { holdSlot(gate, otherDone) }
            withTimeout(WAIT_MILLIS) { while (!gate.isAdmitted("other")) delay(1) }
            feed.deliver(AttachmentTransferStateFfi.DOWNLOADING)
            withTimeout(WAIT_MILLIS) { while (!gate.isQueuedForTest("paused")) delay(1) }
            feed.deliver(AttachmentTransferStateFfi.READY)
            withTimeout(WAIT_MILLIS) { observer.await() }
            assertFalse("the queued slot request was withdrawn", gate.isQueuedForTest("paused"))
            assertTrue("the other download still holds the only slot", other.isActive)
            assertTrue(feed.closed.get())
            otherDone.complete(Unit)
            other.await()
        }

    /** A pause that ends with the transfer READY finishes at once instead of queuing behind other downloads. */
    @Test
    fun `a pause that ends ready finishes without waiting for a slot`() =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            val otherDone = CompletableDeferred<Unit>()
            val observer = async { observeWithSlot(gate, feed) }
            val other = async { holdSlot(gate, otherDone) }
            withTimeout(WAIT_MILLIS) { while (!gate.isAdmitted("other")) delay(1) }
            feed.deliver(AttachmentTransferStateFfi.READY)
            withTimeout(WAIT_MILLIS) { observer.await() }
            assertTrue("the other download still holds the only slot", other.isActive)
            otherDone.complete(Unit)
            other.await()
        }

    /** Holds a slot as another download would, until [done] completes. */
    private suspend fun holdSlot(
        gate: AttachmentDownloadGate,
        done: CompletableDeferred<Unit>,
    ) = gate.withPermit("other", ACCOUNT, AttachmentDownloadPriority.Automatic) { done.await() }

    /** Observes [feed] inside a held gate slot, as a bubble's acquisition does, starting from a paused transfer. */
    private suspend fun observeWithSlot(
        gate: AttachmentDownloadGate,
        feed: ScriptedFeed,
    ) = gate.withPermit("paused", ACCOUNT, AttachmentDownloadPriority.Automatic) {
        awaitNativeAttachment(open = { feed }) { AttachmentTransferStateFfi.PAUSED }
    }

    /** Measure each worker pause in virtual time, excluding permission settlement and scheduler backoff. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `each paused demand waits the full grace before releasing its feed`() =
        runTest {
            repeat(2) {
                val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
                val grace = NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS
                val start = testScheduler.currentTime
                val failure =
                    runCatching {
                        awaitNativeAttachment(open = { feed }, pausedGraceMillis = grace) {
                            AttachmentTransferStateFfi.PAUSED
                        }
                    }.exceptionOrNull()
                assertTrue("$failure", failure is NativeAttachmentPausedException)
                assertEquals(60_000L, testScheduler.currentTime - start)
                assertTrue(feed.closed.get())
            }
        }

    /**
     * A demand MDK leaves NOT_REQUESTED was never admitted, so no update will follow: observation fails at once and
     * gives its slot to the next download instead of waiting forever (#4901).
     */
    @Test
    fun `a demand mdk does not admit fails at once and frees its slot`() =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }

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

    /**
     * Once a tap escalates the download during a pause, the grace that ends a lasting pause for durable work no longer
     * applies: observation keeps waiting past it and follows the transfer to READY (#4901).
     */
    @Test
    fun `a download escalated during its pause keeps waiting past the grace`() =
        runBlocking {
            val feed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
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

    /** Policy-block reasons from immediate demand refusal, active feeds, and paused exits survive on the exception. */
    @Test
    fun `policy block reason is preserved across immediate demand, queued feed, and paused exit`() =
        runBlocking {
            val demandFeed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            val demandFailure =
                assertThrows(NativeAttachmentTerminalException::class.java) {
                    runBlocking {
                        awaitNativeAttachment(
                            open = { demandFeed },
                            demandPolicyBlockReason = { PolicyBlockReasonFfi.UNTRUSTED_HOST },
                        ) { AttachmentTransferStateFfi.POLICY_BLOCKED }
                    }
                }
            assertEquals(AttachmentTransferStateFfi.POLICY_BLOCKED, demandFailure.state)
            assertEquals(PolicyBlockReasonFfi.UNTRUSTED_HOST, demandFailure.policyBlockReason)
            assertTrue(demandFeed.closed.get())

            val queuedFeed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            queuedFeed.deliver(AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.SIZE_LIMIT)
            val queuedFailure =
                assertThrows(NativeAttachmentTerminalException::class.java) {
                    runBlocking {
                        awaitNativeAttachment(feed = queuedFeed) { AttachmentTransferStateFfi.QUEUED }
                    }
                }
            assertEquals(PolicyBlockReasonFfi.SIZE_LIMIT, queuedFailure.policyBlockReason)
            assertTrue(queuedFeed.closed.get())

            val pausedFeed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            pausedFeed.deliver(AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.UNTRUSTED_SENDER)
            val pausedFailure =
                assertThrows(NativeAttachmentTerminalException::class.java) {
                    runBlocking {
                        awaitNativeAttachment(open = { pausedFeed }) { AttachmentTransferStateFfi.PAUSED }
                    }
                }
            assertEquals(PolicyBlockReasonFfi.UNTRUSTED_SENDER, pausedFailure.policyBlockReason)
            assertTrue(pausedFeed.closed.get())
        }

    /** A typed PAUSED grace timeout preserves its policy reason, while PAUSED -> FAILED drops the old reason. */
    @Test
    fun `paused timeout preserves typed policy block reason and later failed clears it`() =
        runBlocking {
            val timeoutFeed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            val pausedTimeout =
                assertThrows(NativeAttachmentPausedException::class.java) {
                    runBlocking {
                        awaitNativeAttachment(
                            open = { timeoutFeed },
                            pausedGraceMillis = PAUSE_GRACE_MILLIS,
                            demandPolicyBlockReason = { PolicyBlockReasonFfi.UNTRUSTED_SENDER },
                        ) { AttachmentTransferStateFfi.PAUSED }
                    }
                }
            assertEquals(PolicyBlockReasonFfi.UNTRUSTED_SENDER, pausedTimeout.policyBlockReason)
            assertEquals(PolicyBlockReasonFfi.UNTRUSTED_SENDER, pausedTimeout.nativePolicyBlockReason())
            assertTrue(timeoutFeed.closed.get())

            val failedFeed = ScriptedFeed().apply { deliver(AttachmentTransferStateFfi.NOT_REQUESTED) }
            failedFeed.deliver(AttachmentTransferStateFfi.PAUSED, PolicyBlockReasonFfi.UNTRUSTED_SENDER)
            failedFeed.deliver(AttachmentTransferStateFfi.FAILED, policyBlockReason = null)
            val failedAfterPause =
                assertThrows(NativeAttachmentTerminalException::class.java) {
                    runBlocking {
                        awaitNativeAttachment(
                            open = { failedFeed },
                            demandPolicyBlockReason = { PolicyBlockReasonFfi.UNTRUSTED_SENDER },
                        ) { AttachmentTransferStateFfi.PAUSED }
                    }
                }
            assertEquals(AttachmentTransferStateFfi.FAILED, failedAfterPause.state)
            assertEquals(null, failedAfterPause.policyBlockReason)
            assertEquals(null, failedAfterPause.nativePolicyBlockReason())
            assertTrue(failedFeed.closed.get())
        }

    private companion object {
        /** Builds one native status with an optional typed policy-block reason. */
        fun status(
            state: AttachmentTransferStateFfi,
            policyBlockReason: PolicyBlockReasonFfi? = null,
        ) = AttachmentTransferStatusFfi(
            reference = null,
            state = state,
            policyBlockReason = policyBlockReason,
            attempt = 0u,
            received = 0u,
            total = null,
            retryAt = null,
        )

        const val WAIT_MILLIS = 5_000L
        const val PAUSE_GRACE_MILLIS = 200L
        const val ACCOUNT = "account-a"
    }
}
