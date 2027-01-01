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
import java.util.concurrent.atomic.AtomicBoolean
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

    private fun verifyRecorderFailure(fault: ReadFault) {
        val fixture = RecorderFaultFixture(fault)
        with(fixture) {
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
                continueRead.countDown()
                continueRelease.countDown()
                stream.cancel()
                stream.closeProviderEnd()
                capture.discard {}
            }
        }
    }

    /** Explicit Retry consumes a terminal receipt without claiming that blocked native release finished. */
    @Test
    fun retainedRetryConsumesOnlyTheExistingCaptureFailure() {
        val f = RecorderFaultFixture(ReadFault(-6))
        with(f) {
            try {
                assertTrue(capture.start())
                readEntered.awaitSignal()
                continueRead.countDown()
                releaseEntered.awaitSignal()
                capture.acknowledgeRetainedFailure()
                stream.cancel()
                stream.closeProviderEnd()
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
                    next.cancel()
                    next.closeProviderEnd()
                }
            } finally {
                continueRead.countDown()
                continueRelease.countDown()
                stream.cancel()
                stream.closeProviderEnd()
                capture.discard {}
            }
        }
    }

    /** A recorder failure occurring after Retry's receipt check still reaches recovery. */
    @Test
    fun retainedRetryDoesNotSuppressAFutureTailReadFailure() {
        val f = RecorderFaultFixture(ReadFault(-6, finishRequested = true))
        with(f) {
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
                continueRead.countDown()
                continueRelease.countDown()
                stream.cancel()
                stream.closeProviderEnd()
                capture.discard {}
            }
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
            object : ConversationDictationAudioCaptureDevice {
                override val initialized = true
                override val recording = true

                override fun start() {
                    starts.incrementAndGet()
                }

                override fun stop() = Unit

                override fun release() {
                    releaseEntered.countDown()
                    continueRelease.awaitSignal()
                }

                override fun read(
                    target: ShortArray,
                    waitForSamples: Boolean,
                ): Int {
                    if (reads.incrementAndGet() == 1) {
                        readEntered.countDown()
                        continueRead.awaitSignal()
                        target[0] = 1
                        target[1] = 2
                        return 2
                    }
                    assertEquals(!fault.finishRequested, waitForSamples)
                    if (fault.throws) throw IllegalStateException("recorder died")
                    return fault.result
                }
            }
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 8, maxBufferedBytes = 16)
        val written = CopyOnWriteArrayList<Byte>()
        val capture =
            ConversationDictationCallerAudio(
                device,
                buffer,
                pipeWriter =
                    ConversationDictationAudioPipeWriter { _, source, offset, length ->
                        written.addAll(source.slice(offset until offset + length))
                        length
                    },
            )
        val listener = failureListener(failures)
        val stream =
            checkNotNull(
                capture.openProviderStream(
                    mainThreadDictationCallerAudioFailure(listener, capture::acknowledgeFailure),
                ),
            )

        init {
            capture.onCaptureClosed(closed::countDown)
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
                object : ConversationDictationAudioCaptureDevice {
                    override val initialized = true
                    override val recording = true

                    override fun start() = Unit

                    override fun stop() = stopped.countDown()

                    override fun release() = Unit

                    override fun read(
                        target: ShortArray,
                        waitForSamples: Boolean,
                    ): Int {
                        readEntered.countDown()
                        stopped.awaitSignal()
                        throw IllegalStateException("read interrupted by native stop")
                    }
                }
            val buffer = ConversationDictationAudioChunkBuffer(sessionId = 2L, chunkBytes = 8, maxBufferedBytes = 16)
            val capture = ConversationDictationCallerAudio(device, buffer)
            val stream = checkNotNull(capture.openProviderStream(failures::add))
            try {
                assertTrue(capture.start())
                readEntered.awaitSignal()
                if (discard) capture.discard(closed::countDown) else capture.forceFinish(closed::countDown)
                closed.awaitSignal()
                assertTrue(failures.isEmpty())
            } finally {
                stopped.countDown()
                stream.cancel()
                stream.closeProviderEnd()
                capture.discard {}
            }
        }
    }

    /** Posting to an expired generation never consumes the sticky capture failure. */
    @Test
    fun unacceptedQueuedFailureIsDeliveredToTheNextStreamUntilConsumed() {
        val finished = CountDownLatch(1)
        val device =
            object : ConversationDictationAudioCaptureDevice {
                override val initialized = true
                override val recording = true

                override fun start() = Unit

                override fun stop() = Unit

                override fun release() = finished.countDown()

                override fun read(
                    target: ShortArray,
                    waitForSamples: Boolean,
                ): Int = -6
            }
        val capture =
            ConversationDictationCallerAudio(
                device,
                ConversationDictationAudioChunkBuffer(sessionId = 3L, chunkBytes = 8, maxBufferedBytes = 16),
            )
        val oldFailures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val old = checkNotNull(capture.openProviderStream(oldFailures::add))
        try {
            assertTrue(capture.start())
            finished.awaitSignal()
            assertEquals(listOf(ConversationDictationCallerAudioFailure.CaptureFailed), oldFailures)
            old.cancel()
            old.closeProviderEnd()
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
            next.cancel()
            next.closeProviderEnd()
            val last = checkNotNull(capture.openProviderStream { throw AssertionError("failure already consumed") })
            last.cancel()
            last.closeProviderEnd()
        } finally {
            old.closeProviderEnd()
            capture.discard {}
        }
    }

    /** Android silences the recorder when another app takes the microphone; the dictation must not go on unheard. */
    @Test
    fun aSilencedMicrophoneStopsTheRecordingAndKeepsItsAudio() {
        silencedMicrophoneStops(ConversationDictationAudioChunkBuffer(sessionId = 1L))
    }

    /** Zeros without room in a full buffer still show that another app has the microphone. */
    @Test
    fun aSilencedMicrophoneStopsTheRecordingWhenTheBufferIsFull() =
        silencedMicrophoneStops(
            ConversationDictationAudioChunkBuffer(
                sessionId = 1L,
                chunkBytes = CALLER_AUDIO_SAMPLE_RATE_HZ * 2,
                maxBufferedBytes = CALLER_AUDIO_SAMPLE_RATE_HZ * 2,
            ),
        )

    @Test
    fun aMicrophoneSilencedJustBeforeFinishingReportsTheInterruption() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L)
        val silenced = AtomicBoolean(false)
        val queriedWhileLocked = AtomicBoolean(false)
        lateinit var capture: ConversationDictationCallerAudio
        val reads = AtomicInteger(0)
        val secondRead = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val device =
            object : ConversationDictationAudioCaptureDevice {
                override val initialized = true
                override val recording = true
                override val silenced: Boolean
                    get() {
                        if (Thread.holdsLock(capture)) queriedWhileLocked.set(true)
                        return silenced.get()
                    }

                override fun start() = Unit

                override fun stop() = Unit

                override fun release() = Unit

                override fun read(
                    target: ShortArray,
                    waitForSamples: Boolean,
                ): Int =
                    when (reads.incrementAndGet()) {
                        1 -> target.size.also { target.fill(3_000) }
                        2 -> {
                            secondRead.countDown()
                            finishRead.awaitSignal()
                            target.size.also { target.fill(0) }
                        }
                        else -> 0
                    }
            }
        capture = ConversationDictationCallerAudio(device, buffer)
        try {
            assertTrue(capture.start())
            secondRead.awaitSignal()
            silenced.set(true)
            capture.finish(closed::countDown)
            finishRead.countDown()
            closed.awaitSignal()

            assertEquals(ConversationDictationCallerAudioFailure.Silenced, capture.acknowledgeRetainedFailure())
            assertTrue(buffer.hasPending)
            assertFalse(queriedWhileLocked.get())
        } finally {
            finishRead.countDown()
            capture.discard {}
        }
    }

    /** Records a second of speech and then the zeros of a silenced microphone into [buffer]. */
    private fun silencedMicrophoneStops(buffer: ConversationDictationAudioChunkBuffer) {
        val silenced = AtomicBoolean(false)
        val queriedWhileLocked = AtomicBoolean(false)
        lateinit var capture: ConversationDictationCallerAudio
        val reads = AtomicInteger(0)
        val released = CountDownLatch(1)
        val device =
            object : ConversationDictationAudioCaptureDevice {
                override val initialized = true
                override val recording = true
                override val silenced: Boolean
                    get() {
                        if (Thread.holdsLock(capture)) queriedWhileLocked.set(true)
                        return silenced.get()
                    }

                override fun start() = Unit

                override fun stop() = Unit

                override fun release() = released.countDown()

                /** One second of speech, then zeros; Android reports the cause only after three seconds of them. */
                override fun read(
                    target: ShortArray,
                    waitForSamples: Boolean,
                ): Int {
                    val read = reads.incrementAndGet()
                    silenced.set(read > 40)
                    target.fill(if (read <= 10) 3_000 else 0)
                    return target.size
                }
            }
        capture = ConversationDictationCallerAudio(device, buffer)
        val failures = CopyOnWriteArrayList<ConversationDictationFailure>()
        val stream =
            checkNotNull(
                capture.openProviderStream(
                    mainThreadDictationCallerAudioFailure(failureListener(failures), capture::acknowledgeFailure),
                    contextEdges = null,
                ),
            )
        try {
            assertTrue(capture.start())
            released.awaitSignal()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(ConversationDictationFailure.MicrophoneInUse), failures)
            assertEquals(41, reads.get())
            assertTrue(buffer.hasPending)
            assertFalse(queriedWhileLocked.get())
        } finally {
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
        }
    }

    private fun failureListener(failures: MutableList<ConversationDictationFailure>) =
        object : ConversationDictationRecognitionListener {
            override fun onReady() = Unit

            override fun onEndOfSpeech() = Unit

            override fun onResult(transcript: String?) = Unit

            override fun onError(error: ConversationDictationFailure) {
                assertEquals(Looper.getMainLooper(), Looper.myLooper())
                failures.add(error)
            }
        }

    private data class ReadFault(
        val result: Int = -6,
        val throws: Boolean = false,
        val finishRequested: Boolean = false,
    )
}
