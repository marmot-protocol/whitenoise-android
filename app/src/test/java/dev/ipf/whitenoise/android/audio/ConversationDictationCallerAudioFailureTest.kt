package dev.ipf.whitenoise.android.audio

import android.os.Looper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCallerAudioFailureTest {
    /** A failed read preserves completed samples and reports before blocked native release. */
    @Test
    fun recorderFailuresRetainCompletedPcmWithoutRestartingTheMicrophone() {
        listOf(
            ReadFault(-6),
            ReadFault(0),
            ReadFault(-6, finishRequested = true),
            ReadFault(throws = true),
            ReadFault(throws = true, finishRequested = true),
            ReadFault(0, finishRequested = true),
        ).forEach(::verifyRecorderFailure)
    }

    private fun verifyRecorderFailure(fault: ReadFault) =
        with(RecorderFaultFixture(fault)) {
            try {
                assertTrue(capture.start())
                readEntered.awaitSignal()
                if (fault.finishRequested) capture.finish {}
                continueRead.countDown()
                releaseEntered.awaitSignal()
                assertEquals(1L, closed.count)
                assertTrue(failures.isEmpty())
                shadowOf(Looper.getMainLooper()).idle()
                val expected =
                    if (fault.result == 0 && fault.finishRequested && !fault.throws) {
                        emptyList()
                    } else {
                        listOf(ConversationDictationFailure.Unknown)
                    }
                assertEquals(expected, failures)
                val retained = checkNotNull(buffer.poll())
                assertArrayEquals(byteArrayOf(1, 0, 2, 0), retained.pcm)
                assertTrue(buffer.retry(retained.chunkId))
                assertTrue(capture.start())
                assertEquals(1, starts.get())
                assertEquals(1L, closed.count)
                assertFalse(capture.acknowledgeFailure(ConversationDictationCallerAudioFailure.CaptureFailed))
                continueRelease.countDown()
                closed.awaitSignal()
            } finally {
                cleanup()
            }
        }

    /** Explicit Retry consumes a terminal receipt without claiming that blocked native release finished. */
    @Test
    fun retainedRetryConsumesOnlyTheExistingCaptureFailure() =
        with(RecorderFaultFixture(ReadFault(-6))) {
            try {
                assertTrue(capture.start())
                readEntered.awaitSignal()
                continueRead.countDown()
                releaseEntered.awaitSignal()
                capture.acknowledgeRetainedFailure()
                stream.closeQuietly()
                val next = checkNotNull(capture.openProviderStream { throw AssertionError("old failure replayed") })
                try {
                    shadowOf(Looper.getMainLooper()).idle()
                    assertTrue(failures.isEmpty())
                    assertEquals(1L, closed.count)
                    assertFalse(capture.acknowledgeFailure(ConversationDictationCallerAudioFailure.CaptureFailed))
                    val fed = CountDownLatch(1)
                    next.onFeedClosed(fed::countDown)
                    assertTrue(next.start())
                    fed.awaitSignal()
                    assertTrue(next.fullyFed())
                    assertArrayEquals(byteArrayOf(1, 0, 2, 0), written.toByteArray())
                    assertTrue(next.acknowledge())
                    assertFalse(buffer.hasPending)
                    assertEquals(1, starts.get())
                    assertEquals(1L, closed.count)
                } finally {
                    next.closeQuietly()
                }
            } finally {
                cleanup()
            }
        }

    /** A recorder failure occurring after Retry's receipt check still reaches recovery. */
    @Test
    fun retainedRetryDoesNotSuppressAFutureTailReadFailure() =
        with(RecorderFaultFixture(ReadFault(-6, finishRequested = true))) {
            try {
                assertTrue(capture.start())
                readEntered.awaitSignal()
                capture.finish {}
                capture.acknowledgeRetainedFailure()
                continueRead.countDown()
                releaseEntered.awaitSignal()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(listOf(ConversationDictationFailure.Unknown), failures)
                assertArrayEquals(byteArrayOf(1, 0, 2, 0), checkNotNull(buffer.poll()).pcm)
                assertEquals(1L, closed.count)
            } finally {
                cleanup()
            }
        }

    private inner class RecorderFaultFixture(
        private val fault: ReadFault,
    ) {
        val readEntered = CountDownLatch(1)
        val continueRead = CountDownLatch(1)
        val releaseEntered = CountDownLatch(1)
        val continueRelease = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val starts = AtomicInteger(0)
        val reads = AtomicInteger(0)
        val failures = CopyOnWriteArrayList<ConversationDictationFailure>()
        val device =
            scriptedCaptureDevice(
                onStart = { starts.incrementAndGet() },
                onRelease = {
                    releaseEntered.countDown()
                    continueRelease.awaitSignal()
                },
                onRead = { target, waitForSamples ->
                    if (reads.incrementAndGet() == 1) {
                        readEntered.countDown()
                        continueRead.awaitSignal()
                        target[0] = 1
                        target[1] = 2
                        2
                    } else {
                        assertEquals(!fault.finishRequested, waitForSamples)
                        if (fault.throws) throw IllegalStateException("recorder died")
                        fault.result
                    }
                },
            )
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 8, maxBufferedBytes = 16)
        val written = CopyOnWriteArrayList<Byte>()
        val capture =
            ConversationDictationCallerAudio(device, buffer, pipeWriter = { _, source, offset, length ->
                written.addAll(source.slice(offset until offset + length))
                length
            })
        val stream =
            checkNotNull(
                capture.openProviderStream(
                    mainThreadDictationCallerAudioFailure(failureListener(failures), capture::acknowledgeFailure),
                ),
            )

        init {
            capture.onCaptureClosed(closed::countDown)
        }

        fun cleanup() {
            continueRead.countDown()
            continueRelease.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** Native stop caused by force-close or discard explains its subsequent read exception. */
    @Test
    fun forcedClosureAndDiscardKeepInducedReadExceptionsQuiet() {
        listOf(false, true).forEach { discard ->
            val readEntered = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
            val device =
                scriptedCaptureDevice(
                    onStop = stopped::countDown,
                    onRead = { _, _ ->
                        readEntered.countDown()
                        stopped.awaitSignal()
                        throw IllegalStateException("read interrupted by native stop")
                    },
                )
            val capture =
                ConversationDictationCallerAudio(
                    device,
                    ConversationDictationAudioChunkBuffer(sessionId = 2L, chunkBytes = 8, maxBufferedBytes = 16),
                )
            val stream = checkNotNull(capture.openProviderStream(failures::add))
            try {
                assertTrue(capture.start())
                readEntered.awaitSignal()
                if (discard) capture.discard(closed::countDown) else capture.forceFinish(closed::countDown)
                closed.awaitSignal()
                assertTrue(failures.isEmpty())
            } finally {
                stopped.countDown()
                stream.closeAndDiscard(capture)
            }
        }
    }

    /** Posting to an expired generation never consumes the sticky capture failure. */
    @Test
    fun unacceptedQueuedFailureIsDeliveredToTheNextStreamUntilConsumed() {
        val finished = CountDownLatch(1)
        val capture =
            ConversationDictationCallerAudio(
                scriptedCaptureDevice(onRelease = finished::countDown, onRead = { _, _ -> -6 }),
                ConversationDictationAudioChunkBuffer(sessionId = 3L, chunkBytes = 8, maxBufferedBytes = 16),
            )
        val oldFailures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val old = checkNotNull(capture.openProviderStream(oldFailures::add))
        try {
            assertTrue(capture.start())
            finished.awaitSignal()
            assertEquals(listOf(ConversationDictationCallerAudioFailure.CaptureFailed), oldFailures)
            old.closeQuietly()
            val nextFailures = CopyOnWriteArrayList<ConversationDictationFailure>()
            val next =
                checkNotNull(
                    capture.openProviderStream(
                        mainThreadDictationCallerAudioFailure(
                            failureListener(nextFailures),
                            capture::acknowledgeFailure,
                        ),
                    ),
                )
            assertTrue(nextFailures.isEmpty())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(ConversationDictationFailure.Unknown), nextFailures)
            next.closeQuietly()
            checkNotNull(capture.openProviderStream { throw AssertionError("failure already consumed") }).closeQuietly()
        } finally {
            old.closeProviderEnd()
            capture.discard {}
        }
    }

    private fun failureListener(failures: MutableList<ConversationDictationFailure>) =
        testRecognitionListener(onError = {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            failures.add(it)
        })

    private data class ReadFault(
        val result: Int = -6,
        val throws: Boolean = false,
        val finishRequested: Boolean = false,
    )
}
