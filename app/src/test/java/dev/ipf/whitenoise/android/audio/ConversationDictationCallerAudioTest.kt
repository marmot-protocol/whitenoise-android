package dev.ipf.whitenoise.android.audio

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCallerAudioTest {
    /** Production discard/finish/forced closure adapters queue recorder-thread callbacks to main. */
    @Test
    fun nativeCaptureClosureIsDeliveredOnlyOnMain() {
        val nativeReturned = CountDownLatch(1)
        val delivered = AtomicBoolean(false)
        val onClosed =
            mainThreadDictationCaptureClosure {
                assertEquals(Looper.getMainLooper(), Looper.myLooper())
                delivered.set(true)
            }
        Thread {
            onClosed()
            nativeReturned.countDown()
        }.start()
        nativeReturned.awaitSignal()
        assertFalse(delivered.get())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(delivered.get())
    }

    /** The production owner keeps a discarded recorder addressable until its real release returns. */
    @Test
    fun discardedRecorderRemainsOwnedWhileNativeReleaseIsBlocked() {
        val readStarted = CountDownLatch(1)
        val returnRead = CountDownLatch(1)
        val releaseStarted = CountDownLatch(1)
        val returnRelease = CountDownLatch(1)
        val releases = AtomicInteger(0)
        val capture =
            callerAudio(
                scriptedCaptureDevice(
                    onRead = { _, _ ->
                        readStarted.countDown()
                        returnRead.awaitSignal()
                        0
                    },
                    onRelease = {
                        releases.incrementAndGet()
                        releaseStarted.countDown()
                        returnRelease.awaitSignal()
                    },
                ),
            )
        val owner = ConversationDictationCaptureOwner { capture }
        val discarded = AtomicBoolean(false)
        val forced = AtomicBoolean(false)
        try {
            assertTrue(owner.acquire() === capture)
            assertTrue(capture.start())
            readStarted.awaitSignal()
            assertTrue(owner.discard { discarded.set(true) })
            releaseStarted.awaitSignal()
            assertTrue(owner.forceClose { forced.set(true) })
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(discarded.get())
            assertFalse(forced.get())
            assertFalse(owner.hasPending())
            owner.beginSession()
            val replacementClosed = AtomicBoolean(false)
            assertFalse(owner.finish { replacementClosed.set(true) })
            assertFalse(owner.forceClose { replacementClosed.set(true) })
            assertFalse(owner.discard { replacementClosed.set(true) })
            returnRelease.countDown()
            awaitCondition {
                shadowOf(Looper.getMainLooper()).idle()
                discarded.get() && forced.get()
            }
            assertEquals(1, releases.get())
            assertFalse(replacementClosed.get())
            assertFalse(owner.forceClose {})
        } finally {
            returnRelease.countDown()
            returnRead.countDown()
        }
    }

    /** Cancelling a stream before it claims PCM must still free the lease for a replacement. */
    @Test
    fun cancelBeforePollReleasesTheStreamLease() {
        val capture = callerAudio(FakeCaptureDevice())
        checkNotNull(capture.openProviderStream()).cancel()
        assertNotNull(capture.openProviderStream())
        capture.discard {}
    }

    /** A disconnected pipe must retain its unacknowledged chunk and release the generation lease. */
    @Test
    fun pipeWriteFailureRequeuesAudioAndReleasesTheStreamLease() {
        val buffer = testPcmBuffer(sessionId = 2L)
        val capture = callerAudio(buffer = buffer) { _, _, _, _ -> throw IOException("closed provider pipe") }
        val (first, feedClosed) = capture.openStartedStream()
        feedClosed.awaitSignal()

        assertFalse(first.fullyFed())
        assertTrue(buffer.hasPending)
        assertNotNull(capture.openProviderStream())
        capture.discard {}
    }

    /** Forced closure interrupts a blocked native read, preserves completed PCM and releases once. */
    @Test
    fun forceFinishClosesBlockedRecorderWithoutDiscardingCompletedAudio() {
        val blockedRead = CountDownLatch(1)
        val stopRead = CountDownLatch(1)
        val released = AtomicInteger(0)
        val reads = AtomicInteger(0)
        val device =
            scriptedCaptureDevice(
                onRead = { target, _ ->
                    if (reads.incrementAndGet() == 1) {
                        target[0] = 1
                        target[1] = 2
                    } else {
                        blockedRead.countDown()
                        stopRead.awaitSignal()
                        target[0] = 3
                        target[1] = 4
                    }
                    2
                },
                onStop = stopRead::countDown,
                onRelease = { released.incrementAndGet() },
            )
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 4, maxBufferedBytes = 8)
        val capture = callerAudio(device = device, buffer = buffer)
        val closed = CountDownLatch(1)
        try {
            assertTrue(capture.start())
            blockedRead.awaitSignal()
            capture.forceFinish(closed::countDown)
            closed.awaitSignal()
            assertEquals(1, released.get())
            assertTrue(buffer.hasPending)
            assertEquals(8, buffer.bufferedBytes)
            capture.forceFinish {}
            awaitCondition { released.get() == 1 }
        } finally {
            stopRead.countDown()
            capture.discard {}
        }
    }

    /** A released recorder whose driver withholds its read cannot retain microphone ownership forever. */
    @Test
    fun forcedClosureSealsReleasedRecorderWhenReadDoesNotReturn() {
        val blockedRead = CountDownLatch(1)
        val returnRead = CountDownLatch(1)
        val captureFinally = CountDownLatch(1)
        val reads = AtomicInteger(0)
        val releases = AtomicInteger(0)
        val stops = AtomicInteger(0)
        val device =
            scriptedCaptureDevice(
                onRead = { target, _ ->
                    if (reads.incrementAndGet() > 1) {
                        blockedRead.countDown()
                        returnRead.awaitSignal()
                    }
                    target[0] = 1
                    target[1] = 2
                    2
                },
                onStop = { if (stops.incrementAndGet() > 1) captureFinally.countDown() },
                onRelease = { releases.incrementAndGet() },
            )
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 4, maxBufferedBytes = 8)
        val capture = callerAudio(device = device, buffer = buffer)
        val closed = CountDownLatch(1)
        try {
            assertTrue(capture.start())
            blockedRead.awaitSignal()
            capture.forceFinish(closed::countDown)
            closed.awaitSignal()
            assertEquals(1, releases.get())
            assertEquals(4, buffer.bufferedBytes)
            assertTrue(buffer.hasPending)
            returnRead.countDown()
            captureFinally.awaitSignal()
            assertEquals(4, buffer.bufferedBytes)
            assertEquals(1, releases.get())
        } finally {
            returnRead.countDown()
            capture.discard {}
        }
    }

    /** Finishing preserves the outstanding read and drains available samples without waiting for fresh audio. */
    @Test
    fun finishDrainsAvailableTailWithoutAdditionalBlockingReads() {
        val device = FinishingReadCaptureDevice()
        val writes = CopyOnWriteArrayList<Int>()
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 7L, chunkBytes = 24, maxBufferedBytes = 24)
        val capture = callerAudio(device, buffer) { _, _, _, length -> length.also(writes::add) }
        val (stream, feedClosed) = capture.openStartedStream()
        val captureClosed = CountDownLatch(1)
        val duplicateFinishClosed = CountDownLatch(1)
        try {
            device.readStarted.awaitSignal()
            assertFalse(stream.isFinalChunk())

            stream.finishCapture(captureClosed::countDown)
            stream.finishCapture(duplicateFinishClosed::countDown)
            device.completeRead.countDown()

            captureClosed.awaitSignal()
            duplicateFinishClosed.awaitSignal()
            feedClosed.awaitSignal()
            assertEquals(6, device.readCount.get())
            assertEquals(listOf(true, false, false, false, false, false), device.readModes)
            assertEquals(24, writes.sum())
            assertTrue(stream.fullyFed())
            assertTrue(stream.isFinalChunk())
            assertEquals(true, stream.containsSpeech())
            assertTrue(buffer.hasPending)
            assertTrue(stream.retry())
            assertFalse(stream.isFinalChunk())
            assertEquals(24, buffer.bufferedBytes)
        } finally {
            device.completeRead.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** Completion before any outstanding read drains available audio without entering a blocking read. */
    @Test
    fun finishBeforeFirstReadNeverWaitsForFreshSamples() {
        val readModes = CopyOnWriteArrayList<Boolean>()
        val reads = AtomicInteger(0)
        val closed = CountDownLatch(1)
        val finishArmed = AtomicBoolean(false)
        lateinit var capture: ConversationDictationCallerAudio
        val device =
            scriptedCaptureDevice(
                onRead = { target, waitForSamples ->
                    readModes += waitForSamples
                    check(!waitForSamples) { "No read was outstanding when completion was requested" }
                    if (reads.getAndIncrement() > 0) {
                        0
                    } else {
                        target[0] = 1_000
                        target[1] = 1_000
                        2
                    }
                },
            )
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 8L, chunkBytes = 24, maxBufferedBytes = 24)
        capture =
            callerAudio(
                device = device,
                buffer = buffer,
                elapsedRealtime = {
                    if (
                        Thread.currentThread().name == "dictation-caller-audio-capture" &&
                        finishArmed.compareAndSet(false, true)
                    ) {
                        capture.finish(closed::countDown)
                    }
                    0L
                },
            )
        try {
            assertTrue(capture.start())
            closed.awaitSignal()
            assertEquals(listOf(false, false), readModes)
            assertEquals(4, buffer.bufferedBytes)
            assertTrue(buffer.hasPending)
        } finally {
            capture.discard {}
        }
    }

    /** An empty native buffer closes immediately after the outstanding read, even with a stalled provider. */
    @Test
    fun finishWithEmptyNativeBufferClosesBeforeProviderFeedFinishes() {
        val device = FinishingReadCaptureDevice(availableReads = 0)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 8L, chunkBytes = 24, maxBufferedBytes = 24)
        val allowFeed = CountDownLatch(1)
        val feedStarted = CountDownLatch(1)
        val captureClosed = CountDownLatch(1)
        val capture =
            callerAudio(device, buffer) { _, _, _, length ->
                feedStarted.countDown()
                allowFeed.awaitSignal()
                length
            }
        val (stream, feedClosed) = capture.openStartedStream()
        try {
            device.readStarted.awaitSignal()
            stream.finishCapture(captureClosed::countDown)
            assertEquals(1L, captureClosed.count)
            device.completeRead.countDown()

            captureClosed.awaitSignal()
            feedStarted.awaitSignal()
            assertEquals(listOf(true, false), device.readModes)
            assertEquals(4, buffer.bufferedBytes)
            assertEquals(1L, feedClosed.count)
            allowFeed.countDown()
            feedClosed.awaitSignal()
            assertTrue(stream.fullyFed())
            assertTrue(buffer.hasPending)
        } finally {
            device.completeRead.countDown()
            allowFeed.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** Cancellation during an armed tail drain cannot repopulate the discarded PCM buffer. */
    @Test
    fun discardDuringTailDrainWinsWithoutRetainingLaterReads() {
        val device = FinishingReadCaptureDevice()
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 8L, chunkBytes = 24, maxBufferedBytes = 24)
        val capture = callerAudio(device = device, buffer = buffer)
        val stream = checkNotNull(capture.openProviderStream())
        val finishClosed = CountDownLatch(1)
        val discardClosed = CountDownLatch(1)
        try {
            assertTrue(stream.start())
            device.readStarted.awaitSignal()
            stream.finishCapture(finishClosed::countDown)
            capture.discard(discardClosed::countDown)
            device.completeRead.countDown()

            finishClosed.awaitSignal()
            discardClosed.awaitSignal()
            assertFalse(buffer.hasPending)
        } finally {
            device.completeRead.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** Slow successful recorder reads cannot extend the post-action drain beyond its deadline. */
    @Test
    fun finishBoundsTailDrainByElapsedTimeAsWellAsReadCount() {
        val clock = FakeElapsedRealtime()
        val device = FinishingReadCaptureDevice(availableReads = Int.MAX_VALUE, clock = clock)
        val capture = callerAudio(device = device, elapsedRealtime = clock::now)
        val stream = checkNotNull(capture.openProviderStream())
        val captureClosed = CountDownLatch(1)
        try {
            assertTrue(stream.start())
            device.readStarted.awaitSignal()
            stream.finishCapture(captureClosed::countDown)
            device.completeRead.countDown()

            captureClosed.awaitSignal()
            assertEquals(2, device.readCount.get())
        } finally {
            device.completeRead.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** An attached provider must receive the typed overflow error when continuous capture exhausts its bound. */
    @Test
    fun bufferOverflowReportsTypedFailureInsteadOfLeavingCaptureApparentlyActive() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 3L, chunkBytes = 4, maxBufferedBytes = 4)
        buffer.appendSpeech(TEST_CALLER_AUDIO_PCM)
        val allowWrite = CountDownLatch(1)
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val capture =
            callerAudio(FakeCaptureDevice(listOf(shortArrayOf(5, 6))), buffer) { _, _, _, length ->
                allowWrite.awaitSignal()
                length
            }
        val stream = checkNotNull(capture.openProviderStream(failures::add))
        assertTrue(stream.start())
        awaitCondition { failures.isNotEmpty() }

        assertTrue(failures.single() == ConversationDictationCallerAudioFailure.BufferFull)
        allowWrite.countDown()
        capture.discard {}
    }

    /** An overflow between generations must reach the next stream once, never the settled stream. */
    @Test
    fun overflowBetweenStreamsIsReportedOnceToTheNextGeneration() {
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 4L, chunkBytes = 4, maxBufferedBytes = 4)
        buffer.appendSpeech(TEST_CALLER_AUDIO_PCM)
        val allowRead = CountDownLatch(1)
        val captureClosed = CountDownLatch(1)
        val device =
            scriptedCaptureDevice(
                onRead = { target, _ ->
                    allowRead.awaitSignal()
                    target[0] = 5
                    1
                },
                onRelease = captureClosed::countDown,
            )
        val failures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val settledFailures = CopyOnWriteArrayList<ConversationDictationCallerAudioFailure>()
        val capture = callerAudio(device, buffer)
        val first = checkNotNull(capture.openProviderStream(settledFailures::add))
        try {
            assertTrue(capture.start())
            first.closeQuietly()
            allowRead.countDown()
            captureClosed.awaitSignal()
            assertTrue(settledFailures.isEmpty())

            val next = checkNotNull(capture.openProviderStream(failures::add))
            assertEquals(listOf(ConversationDictationCallerAudioFailure.BufferFull), failures)
            assertTrue(capture.acknowledgeFailure(ConversationDictationCallerAudioFailure.BufferFull))
            next.closeQuietly()
            val last = checkNotNull(capture.openProviderStream(failures::add))
            assertEquals(1, failures.size)
            last.closeQuietly()
        } finally {
            allowRead.countDown()
            capture.discard {}
            first.closeProviderEnd()
        }
    }

    /** Nonzero PCM below the sentence-boundary peak remains retryable after a blank provider final. */
    @Test
    fun subThresholdNonzeroPcmRemainsSpeechBearing() {
        val samples = shortArrayOf(1, -1, 2, -2)
        assertTrue(conversationDictationPeak(samples, samples.size) < 0.02f)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 5L, chunkBytes = 8, maxBufferedBytes = 16)
        val capture = callerAudio(device = FakeCaptureDevice(listOf(samples)), buffer = buffer)
        val (stream, feedClosed) = capture.openStartedStream()
        try {
            feedClosed.awaitSignal()
            assertEquals(true, stream.containsSpeech())
            assertTrue(stream.retry())
            assertTrue(buffer.hasPending)
        } finally {
            stream.closeAndDiscard(capture)
        }
    }

    /** A short utterance remains one provider-safe tail chunk until explicit completion. */
    @Test
    fun shortUtteranceWaitsForFinishBelowProviderSafeMinimum() {
        val clock = FakeElapsedRealtime()
        val device = QuietGapCaptureDevice(clock, speechLimit = 20, pauseBeforeQuiet = false)
        val writes = CopyOnWriteArrayList<Int>()
        val buffer =
            ConversationDictationAudioChunkBuffer(sessionId = 6L, chunkBytes = 960_000, maxBufferedBytes = 2_880_000)
        val capture = callerAudio(device, buffer, clock::now) { _, _, _, length -> length.also(writes::add) }
        val (stream, feedClosed) = capture.openStartedStream()
        val captureClosed = CountDownLatch(1)
        try {
            device.waitingForEnd.awaitSignal()
            assertTrue(writes.isEmpty())

            stream.finishCapture(captureClosed::countDown)
            device.allowEnd.countDown()
            captureClosed.awaitSignal()
            feedClosed.awaitSignal()

            assertEquals(listOf(80_000), writes)
            assertEquals(true, stream.containsSpeech())
        } finally {
            device.allowEnd.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** Continuous speech stays in one chunk until 500 ms of actual quiet, with every read in progress. */
    @Test
    fun continuousSpeechSealsOnlyAfterQuietGapAndReportsEveryRead() {
        ShadowLog.clear()
        val clock = FakeElapsedRealtime()
        val device = QuietGapCaptureDevice(clock)
        val writes = CopyOnWriteArrayList<Int>()
        val buffer =
            ConversationDictationAudioChunkBuffer(sessionId = 6L, chunkBytes = 960_000, maxBufferedBytes = 2_880_000)
        val capture = callerAudio(device, buffer, clock::now) { _, _, _, length -> length.also(writes::add) }
        val stream = checkNotNull(capture.openProviderStream())
        try {
            assertTrue(stream.start())
            device.waitingForQuiet.awaitSignal()
            assertTrue(writes.isEmpty())
            val speechProgress =
                ShadowLog
                    .getLogsForTag("WNDictation")
                    .map { it.msg }
                    .filter { it.startsWith("event=caller_audio_progress") }
            assertEquals(10, speechProgress.size)
            assertTrue(speechProgress.last().contains("bytes=320000"))

            device.allowQuiet.countDown()
            device.waitingForEnd.awaitSignal()
            awaitCondition { writes.isNotEmpty() }
            assertEquals(listOf(336_000), writes)
            assertEquals(true, stream.containsSpeech())
        } finally {
            device.allowQuiet.countDown()
            device.allowEnd.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** A completion already in progress also keeps available recorder audio together. */
    @Test
    fun finishDoesNotSplitAtASentenceBoundaryDuringRecorderDrain() {
        val clock = FakeElapsedRealtime()
        val device = QuietGapCaptureDevice(clock, finalRead = true)
        val writes = CopyOnWriteArrayList<Int>()
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 9L)
        val capture = callerAudio(device, buffer, clock::now) { _, _, _, length -> length.also(writes::add) }
        val stream = checkNotNull(capture.openProviderStream())
        val closed = CountDownLatch(1)
        try {
            assertTrue(stream.start())
            device.waitingForQuiet.awaitSignal()
            stream.finishCapture(closed::countDown)
            device.allowQuiet.countDown()
            device.waitingForEnd.awaitSignal()
            device.allowEnd.countDown()
            closed.awaitSignal()
            awaitCondition { writes.isNotEmpty() }
            assertEquals(listOf(339_200), writes)
        } finally {
            device.allowQuiet.countDown()
            device.allowEnd.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** Startup quiet is unknown until PCM speech is observed, then silence follows the capture clock. */
    @Test
    fun silenceMillisStartsOnlyAfterActualCallerAudioSpeech() {
        val clock = FakeElapsedRealtime()
        val device = SpeechTrackingCaptureDevice()
        val capture =
            callerAudio(
                device = device,
                buffer = ConversationDictationAudioChunkBuffer(9L, chunkBytes = 6_400, maxBufferedBytes = 12_800),
                elapsedRealtime = clock::now,
            )
        val stream = checkNotNull(capture.openProviderStream())
        try {
            assertTrue(stream.start())
            device.waitingForSpeech.awaitSignal()
            assertNull(capture.silenceMillis())

            device.allowSpeech.countDown()
            device.speechRecorded.awaitSignal()
            assertEquals(0L, capture.silenceMillis())

            clock.advance(3_000L)
            assertEquals(3_000L, capture.silenceMillis())
        } finally {
            device.allowSpeech.countDown()
            device.allowEnd.countDown()
            stream.closeAndDiscard(capture)
        }
    }

    /** Builds a real capture with small bounded PCM storage and an injectable device and writer. */
    private fun callerAudio(
        device: ConversationDictationAudioCaptureDevice = FakeCaptureDevice(),
        buffer: ConversationDictationAudioChunkBuffer =
            ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 4, maxBufferedBytes = 8),
        elapsedRealtime: () -> Long = android.os.SystemClock::elapsedRealtime,
        writer: ConversationDictationAudioPipeWriter =
            ConversationDictationAudioPipeWriter { _, _, _, length -> length },
    ): ConversationDictationCallerAudio =
        ConversationDictationCallerAudio(
            device,
            buffer,
            writer,
            elapsedRealtime = elapsedRealtime,
        )

    private class FakeCaptureDevice(
        reads: List<ShortArray> = emptyList(),
    ) : StubAudioCaptureDevice() {
        private val queuedReads = ArrayDeque(reads)

        @Volatile private var running = true

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            val next = synchronized(queuedReads) { queuedReads.removeFirstOrNull() }
            if (next != null) {
                next.copyInto(target)
                return next.size
            }
            if (running) Thread.yield()
            return 0
        }

        override fun stop() {
            running = false
        }

        override fun release() {
            running = false
        }
    }

    internal class FakeElapsedRealtime {
        private val millis = AtomicLong(0L)

        fun now(): Long = millis.get()

        fun advance(millis: Long) {
            this.millis.addAndGet(millis)
        }
    }

    /** Holds before its first speech read and again after that read is fully observed by capture. */
    private class SpeechTrackingCaptureDevice : StubAudioCaptureDevice() {
        val waitingForSpeech = CountDownLatch(1)
        val allowSpeech = CountDownLatch(1)
        val speechRecorded = CountDownLatch(1)
        val allowEnd = CountDownLatch(1)
        private var reads = 0

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int =
            when (reads++) {
                0 -> {
                    waitingForSpeech.countDown()
                    allowSpeech.awaitSignal()
                    target.fill(1_000)
                    target.size
                }
                else -> {
                    speechRecorded.countDown()
                    allowEnd.awaitSignal()
                    0
                }
            }

        override fun stop() = allowEnd.countDown()

        override fun release() {
            allowSpeech.countDown()
            allowEnd.countDown()
        }
    }

    /** Holds one read across the terminal action, then exposes more native-buffered tail reads. */
    private class FinishingReadCaptureDevice(
        private val availableReads: Int = 5,
        private val clock: FakeElapsedRealtime? = null,
    ) : StubAudioCaptureDevice() {
        val readStarted = CountDownLatch(1)
        val completeRead = CountDownLatch(1)
        val readCount = AtomicInteger(0)
        val readModes = CopyOnWriteArrayList<Boolean>()

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            readModes += waitForSamples
            val readIndex = readCount.getAndIncrement()
            if (readIndex == 0) {
                readStarted.countDown()
                completeRead.awaitSignal()
            } else if (clock == null) {
                check(!waitForSamples) { "Completion must not wait for fresh microphone audio" }
                if (readIndex > availableReads) return 0
            }
            clock?.advance(400L)
            target[0] = 1_000
            target[1] = 1_000
            return 2
        }

        override fun release() = completeRead.countDown()
    }

    /** Holds the recorder after continuous speech and optionally again after the exact five-read quiet gap. */
    internal class QuietGapCaptureDevice(
        private val clock: FakeElapsedRealtime,
        private val finalRead: Boolean = false,
        private val speechLimit: Int = 100,
        private val pauseBeforeQuiet: Boolean = true,
    ) : StubAudioCaptureDevice() {
        val waitingForQuiet = CountDownLatch(1)
        val allowQuiet = CountDownLatch(1)
        val waitingForEnd = CountDownLatch(1)
        val allowEnd = CountDownLatch(1)
        private var speechReads = 0
        private var quietReads = 0

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            when {
                speechReads < speechLimit -> {
                    target.fill(1_000)
                    speechReads += 1
                }
                quietReads < 5 -> {
                    if (pauseBeforeQuiet && quietReads == 0) {
                        waitingForQuiet.countDown()
                        allowQuiet.awaitSignal()
                    }
                    target.fill(0)
                    quietReads += 1
                }
                else -> {
                    waitingForEnd.countDown()
                    allowEnd.awaitSignal()
                    if (!finalRead) return 0
                    target.fill(1)
                }
            }
            clock.advance(100L)
            return target.size
        }

        override fun release() {
            allowQuiet.countDown()
            allowEnd.countDown()
        }
    }
}
