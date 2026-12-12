package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationDictationCallerAudioCompletionBarrierTest {
    /** Paste or Send must not deliver while the microphone still owns an unsealed final read. */
    @Test
    fun requestedStopWaitsForFeedAndCaptureClosure() =
        with(BarrierFixture()) {
            barrier.requireCaptureClosure()
            deliver()
            closeFeed()
            assertFalse(delivered)
            closeCapture()
            assertTrue(delivered)
        }

    /** Capture may close first; terminal delivery still waits for the provider feed boundary. */
    @Test
    fun requestedStopWaitsForFeedWhenCaptureClosesFirst() =
        with(BarrierFixture()) {
            barrier.requireCaptureClosure()
            deliver()
            closeCapture()
            assertFalse(delivered)
            closeFeed()
            assertTrue(delivered)
        }

    /** A stop racing a provider result is observed when the provider feed eventually closes. */
    @Test
    fun stopBetweenProviderResultAndFeedClosureStillWaitsForCapture() =
        with(BarrierFixture()) {
            deliver()
            barrier.requireCaptureClosure()
            closeFeed()
            assertFalse(delivered)
            closeCapture()
            assertTrue(delivered)
        }

    /** Ordinary segment completion continues as soon as its provider feed closes. */
    @Test
    fun segmentResultWithoutRequestedStopDoesNotWaitForCapture() =
        with(BarrierFixture()) {
            deliver()
            closeFeed()
            assertTrue(delivered)
        }

    /** A provider error/result pair cannot complete one recognition generation twice. */
    @Test
    fun duplicateTerminalCallbacksDeliverExactlyOnce() =
        with(BarrierFixture()) {
            barrier.requireCaptureClosure()
            deliver()
            deliver()
            closeFeed()
            closeCapture()
            assertTrue(delivered)
            assertEquals(1, deliveryCount)
        }

    /** Provider-owned microphone callbacks share the same duplicate fence. */
    @Test
    fun immediateTerminalCallbacksDeliverExactlyOnce() =
        with(BarrierFixture()) {
            barrier.deliverImmediately(::recordDelivery)
            barrier.deliverImmediately(::recordDelivery)
            assertEquals(1, deliveryCount)
        }

    /** Exactly-once state belongs to one generation and cannot suppress the next generation. */
    @Test
    fun aNewRecognitionGenerationOwnsANewFence() {
        val first = BarrierFixture()
        val second = BarrierFixture()
        first.barrier.deliverImmediately(first::recordDelivery)
        first.barrier.deliverImmediately(first::recordDelivery)
        second.barrier.deliverImmediately(second::recordDelivery)
        assertEquals(1, first.deliveryCount)
        assertEquals(1, second.deliveryCount)
    }

    private class BarrierFixture {
        private val feed = ClosureSignal()
        private val capture = ClosureSignal()
        var deliveryCount = 0
            private set
        val delivered: Boolean get() = deliveryCount > 0
        val barrier = ConversationDictationCallerAudioCompletionBarrier { it() }

        fun deliver() = barrier.deliver(feed::observe, capture::observe, ::recordDelivery)

        fun recordDelivery() {
            deliveryCount += 1
        }

        fun closeFeed() = feed.close()

        fun closeCapture() = capture.close()
    }

    /** Minimal exactly-once closure signal matching the production capture/feed observer contract. */
    private class ClosureSignal {
        private var closed = false
        private val callbacks = mutableListOf<() -> Unit>()

        fun observe(callback: () -> Unit) {
            if (closed) callback() else callbacks += callback
        }

        fun close() {
            if (closed) return
            closed = true
            callbacks.toList().also { callbacks.clear() }.forEach { it() }
        }
    }
}
