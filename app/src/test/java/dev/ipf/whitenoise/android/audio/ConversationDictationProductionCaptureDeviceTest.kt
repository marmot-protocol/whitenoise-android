package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowSystemClock
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** Production caller audio keeps the recorder’s samples through dictation readiness and cue handoff. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationProductionCaptureDeviceTest : ConversationDictationControllerHarness() {
    /** Leaves the next test with Robolectric's default silent recorder. */
    @After
    fun defaultRecorder() {
        ShadowAudioRecord.clearSource()
    }

    /** The recognizer's audio descriptor receives the caller-owned recorder's opening PCM unchanged. */
    @Test
    fun callerAudioTapSendsTheFirstSamplesToTheRecognizerAndSignalsReadiness() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val speaker = SpeakerCue()
        val source = OpeningSpeech()
        val capture =
            ConversationDictationCallerAudio(
                device = captureDevice(source),
                buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = READ_BYTES),
                pipeWriter = FileBackedPipeWriter(),
            )
        val stream = checkNotNull(capture.openProviderStream())
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService)
        val f = fixture(TextFieldValue(), platform = speaker.platformForRecognizer(stream, recognizer))
        val fed = CountDownLatch(1)
        stream.onFeedClosed(fed::countDown)
        try {
            f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
            source.firstRead.awaitSignal()
            val recognizerShadow = shadowOf(recognizer)
            shadowOf(context.mainLooper).idle()
            val request = checkNotNull(recognizerShadow.lastRecognizerIntent)
            recognizerShadow.triggerOnReadyForSpeech(Bundle())
            shadowOf(context.mainLooper).idle()
            speaker.queued.removeFirstOrNull()?.run()
            ShadowSystemClock.advanceBy(Duration.ofMillis(READ_MILLIS / 4))
            source.completeRead.countDown()
            fed.awaitSignal()

            val descriptor =
                checkNotNull(
                    request.getParcelableExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, ParcelFileDescriptor::class.java),
                )
            val received = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            val expected = ByteBuffer.allocate(READ_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            expected.asShortBuffer().put(OPENING_SAMPLES)
            assertArrayEquals(expected.array(), received)
            assertTrue(stream.fullyFed())
            assertEquals(0, speaker.tonesStarted)
            val listening = f.controller.state as ConversationDictationState.Listening
            assertEquals(listening.sessionId, f.controller.microphone.listeningSessionId)
        } finally {
            f.controller.cancel()
            capture.discard()
            source.completeRead.countDown()
            source.endCapture.countDown()
            stream.closeProviderEnd()
        }
    }

    /** A cut-off provider cue cannot silence the next recorder while the old output drains. */
    @Test
    fun callerAudioKeepsTheFirstSamplesDuringAProviderCueHandoff() {
        val speaker = SpeakerCue()
        val platform = speaker.platform
        val provider = fixture(TextFieldValue(), platform = platform)
        val caller = fixture(TextFieldValue(), platform = speaker.platformForCallerAudio())
        var captured: Int? = null
        speaker.whileSounding = {
            provider.controller.cancel()
            val device = startCaptureDevice()
            try {
                caller.controller.requestStart(ACCOUNT, GROUP, caller.drafts.getValue(key()))
                caller.platform.listener.onReady()
                ShadowSystemClock.advanceBy(Duration.ofMillis(READ_MILLIS))
                captured = loudSamplesOfARead(device)
            } finally {
                caller.controller.cancel()
                device.stop()
                device.release()
            }
        }

        provider.controller.requestStart(ACCOUNT, GROUP, provider.drafts.getValue(key()))
        platform.listener.onReady()
        speaker.queued.removeFirst().run()

        assertEquals(1, speaker.tonesStarted)
        assertEquals(1, speaker.tonesStopped)
        assertEquals(READ_SAMPLES, requireNotNull(captured))
    }

    /** Starts the production recorder adapter with a known PCM source. */
    private fun startCaptureDevice(): ConversationDictationAudioCaptureDevice {
        val device = captureDevice(LoudSource)
        assertTrue(device.initialized)
        device.start()
        return device
    }

    /** Adapts the fake microphone through the same recorder used by app-owned dictation. */
    private fun captureDevice(source: ShadowAudioRecord.AudioRecordSource): ConversationDictationAudioCaptureDevice {
        ShadowAudioRecord.setSourceProvider { source }
        val recorder =
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                CALLER_AUDIO_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                READ_BYTES,
            )
        return productionCaptureDevice(recorder)
    }

    /** Schedules the production speaker cue on a controllable worker. */
    private class SpeakerCue {
        private val audioManager =
            ApplicationProvider.getApplicationContext<Context>().getSystemService(AudioManager::class.java)
        val queued = ArrayDeque<Runnable>()
        var tonesStarted = 0
            private set
        var tonesStopped = 0
            private set
        var whileSounding: () -> Unit = {}
        private val cue =
            AndroidMicrophoneStartCue(
                audioManager = audioManager,
                background = queued::addLast,
                tone = { _, run ->
                    if (run.startIfAllowed(play = { tonesStarted += 1 }, cutOff = { tonesStopped += 1 })) {
                        whileSounding()
                    }
                },
            )
        val platform = cuePlatform()

        init {
            audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, 5, 0)
            audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
        }

        /** Uses the same process-wide playback instance for the next platform. */
        fun platformForCallerAudio(): FakePlatform = cuePlatform().apply { sessionCallerAudioOwnedOverride = true }

        /** Keeps the production session bound to the fixture's recorder and recognizer. */
        fun platformForRecognizer(
            stream: ConversationDictationCallerAudioStream,
            recognizer: SpeechRecognizer,
        ): FakePlatform =
            object : FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported) {
                override fun playListeningCue(listeningAtElapsedMillis: Long): (() -> Unit)? = cue.start()

                override fun createSession(listener: ConversationDictationRecognitionListener) =
                    AndroidConversationDictationPlatformSession(
                        recognizer = recognizer,
                        callerAudio = stream,
                        listener = listener,
                        offline = null,
                        providerIsCurrent = { true },
                    )
            }

        private fun cuePlatform(): FakePlatform =
            object : FakePlatform() {
                override fun playListeningCue(listeningAtElapsedMillis: Long): (() -> Unit)? = cue.start()
            }
    }

    /** Reads 100 ms from [device] and counts the samples that still carry the recorder's signal. */
    private fun loudSamplesOfARead(device: ConversationDictationAudioCaptureDevice): Int {
        val target = ShortArray(READ_SAMPLES)
        assertEquals(READ_SAMPLES, device.read(target, waitForSamples = true))
        return target.count { it == LOUD }
    }

    /** Lets the first native read finish at a fixed point in the cue, then waits for capture to end. */
    private class OpeningSpeech : ShadowAudioRecord.AudioRecordSource {
        val firstRead = CountDownLatch(1)
        val completeRead = CountDownLatch(1)
        val endCapture = CountDownLatch(1)

        override fun readInShortArray(
            shortArray: ShortArray,
            offsetInShorts: Int,
            sizeInShorts: Int,
            isBlocking: Boolean,
        ): Int {
            if (firstRead.count == 0L) {
                if (isBlocking) endCapture.awaitSignal()
                return 0
            }
            firstRead.countDown()
            completeRead.awaitSignal()
            check(sizeInShorts == OPENING_SAMPLES.size)
            OPENING_SAMPLES.copyInto(shortArray, offsetInShorts)
            return sizeInShorts
        }
    }

    /** Writes real bytes to Robolectric's file-backed pipe through the stream's owned write descriptor. */
    private class FileBackedPipeWriter : ConversationDictationAudioPipeWriter {
        private var output: FileOutputStream? = null

        override fun write(
            descriptor: FileDescriptor,
            source: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            val stream = output ?: FileOutputStream(descriptor).also { output = it }
            stream.write(source, offset, length)
            return length
        }
    }

    /** A recorder source that fills every read with one loud sample value. */
    private object LoudSource : ShadowAudioRecord.AudioRecordSource {
        /** Fills the asked part of [shortArray] and reports it all as read. */
        override fun readInShortArray(
            shortArray: ShortArray,
            offsetInShorts: Int,
            sizeInShorts: Int,
            isBlocking: Boolean,
        ): Int {
            shortArray.fill(LOUD, offsetInShorts, offsetInShorts + sizeInShorts)
            return sizeInShorts
        }
    }

    private companion object {
        const val READ_MILLIS = 100L
        const val READ_SAMPLES = 1_600
        const val READ_BYTES = READ_SAMPLES * Short.SIZE_BYTES
        const val LOUD: Short = 9_000
        val OPENING_SAMPLES = ShortArray(READ_SAMPLES) { (LOUD + it).toShort() }
    }
}
