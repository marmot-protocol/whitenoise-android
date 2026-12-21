package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.HostPerformanceOutcomeFfi
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers admission and settlement of inbound visibility samples across transcript routes. */
class ConversationInboundVisibilityCoverageTest {
    /** The live subscription stamps receipts on IO and preserves both endpoints through the commit. */
    @Test
    fun coalescerPassesBothReceiptBoundsToTheIncrementalCommit() {
        val controller = mainSource("state/ConversationController.kt")
        val commit = controller.functionBody("applyTimelinePage")
        val pump = controller.functionBody("runTimelineSubscriptionPipeline")
        val receive = mainSource("state/ConversationTimelineHandoff.kt").functionBody("receiveWindow")
        assertTrue("The native read and its timestamp share the IO boundary", "feed.nextWindow()" in receive)
        assertTrue("The receipt carries the clock reading", "SystemClock.elapsedRealtime()" in receive)
        assertTrue(
            "Receipt stamping precedes main resume",
            "withContext(Dispatchers.IO) { handoff.receiveWindow(feed) }" in pump,
        )
        assertTrue("The coalescer uses the captured receipt", "receivedAtElapsedMs = receivedAtElapsedMs" in pump)
        assertTrue(
            "The coalescer must keep both receipt bounds",
            "batch.first().receivedAtElapsedMs..newest.receivedAtElapsedMs" in pump,
        )
        assertTrue(
            "The commit must forward the receipt range",
            "recordInboundVisibleAttemptIfNeeded(inboundVisibilityReceipts, prepared)" in commit,
        )
    }

    /** A controller can receive rows before any transcript has entered composition. */
    @Test
    fun receiptBeforeFirstCompositionCannotStartAnAttempt() {
        val fixture = Fixture(attach = false)
        fixture.timing.begin(10L..10L, fixture::beginAttempt)
        fixture.now = 20L
        fixture.timing.setTranscriptCovered(false)
        fixture.timing.begin(10L..10L, fixture::beginAttempt)
        fixture.timing.visible(fixture.timing.generation)

        assertEquals(0L, fixture.timing.generation)
        assertTrue(fixture.samples.isEmpty())
    }

    /** An eligible batch retains the original metric start and emits once. */
    @Test
    fun visibleReceiptFinishesOnceUsingTheNewestReceiptTime() {
        val fixture = Fixture()
        fixture.timing.begin(10L..20L, fixture::beginAttempt)
        fixture.timing.setTranscriptCovered(false)
        fixture.now = 45L

        fixture.timing.visible(fixture.timing.generation)
        fixture.timing.visible(fixture.timing.generation)

        assertEquals(listOf(25L to HostPerformanceOutcomeFfi.SUCCESS), fixture.samples)
    }

    /** Opening settings prevents an in-flight frame from reporting success. */
    @Test
    fun coveringTheTranscriptCancelsThePendingFrameBeforeReturning() {
        val fixture = Fixture()
        fixture.timing.begin(10L..10L, fixture::beginAttempt)
        val generation = fixture.timing.generation
        fixture.now = 20L
        fixture.timing.setTranscriptCovered(true)
        fixture.timing.visible(generation)

        fixture.now = 30_000L
        fixture.timing.setTranscriptCovered(false)
        fixture.timing.visible(generation)

        assertEquals(listOf(10L to HostPerformanceOutcomeFfi.CANCELLED), fixture.samples)
    }

    /** A mixed batch is ineligible even if its last receipt is recent. */
    @Test
    fun coveredAndCoalescedReceiptsCannotStartAfterReturning() {
        val fixture = Fixture()
        fixture.timing.setTranscriptCovered(true)
        fixture.now = 20L
        fixture.timing.begin(20L..20L, fixture::beginAttempt)
        fixture.now = 30L
        fixture.timing.setTranscriptCovered(false)
        fixture.timing.begin(20L..25L, fixture::beginAttempt)
        fixture.timing.begin(20L..40L, fixture::beginAttempt)
        fixture.timing.begin(30L..40L, fixture::beginAttempt)
        fixture.timing.visible(fixture.timing.generation)

        assertEquals(0L, fixture.timing.generation)
        assertTrue(fixture.samples.isEmpty())

        fixture.now = 45L
        fixture.timing.setTranscriptCovered(false)
        fixture.timing.begin(31L..40L, fixture::beginAttempt)
        fixture.timing.visible(fixture.timing.generation)

        assertEquals(listOf(5L to HostPerformanceOutcomeFfi.SUCCESS), fixture.samples)
    }

    /** Only the current attempt can settle, and disposal retires it. */
    @Test
    fun supersededFrameCannotCompleteNewerAttemptAndDisposalCancelsIt() {
        val fixture = Fixture()
        fixture.timing.begin(10L..10L, fixture::beginAttempt)
        val oldGeneration = fixture.timing.generation
        fixture.now = 30L
        fixture.timing.begin(20L..20L, fixture::beginAttempt)
        fixture.timing.visible(oldGeneration)
        fixture.now = 50L
        fixture.timing.cancel()
        fixture.timing.visible(fixture.timing.generation)

        assertEquals(
            listOf(
                20L to HostPerformanceOutcomeFfi.CANCELLED,
                30L to HostPerformanceOutcomeFfi.CANCELLED,
            ),
            fixture.samples,
        )
    }

    /** Supplies a shared monotonic clock and captures the resulting metrics. */
    private class Fixture(
        attach: Boolean = true,
    ) {
        var now = 0L
        val samples = mutableListOf<Pair<Long, HostPerformanceOutcomeFfi>>()
        val timing = InboundMessageVisibilityTiming { now }.also { it.setTranscriptCovered(!attach) }

        /** Builds an attempt using the same clock as its admission gate. */
        fun beginAttempt(startedAtMs: Long): HostPerformanceAttempt =
            HostPerformanceAttempt(
                operation = HostPerformanceOperationFfi.INBOUND_MESSAGE_VISIBLE,
                startedAtMs = startedAtMs,
                generation = 1,
                currentGeneration = { 1 },
                emitter = { _, duration, outcome -> samples += duration to outcome },
                nowMs = { now },
            )
    }
}
