package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** Boundary regressions exercise the real capture and feeder with the shared recorder fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationBoundaryCaptureTest {
    /** Retiring an allocated generation before listening leaves the pending audio available for its successor. */
    @Test
    fun retiringUnstartedSessionReleasesStreamWithoutDiscardingPendingAudio() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clock = ConversationDictationCallerAudioTest.FakeElapsedRealtime()
        val device = ConversationDictationCallerAudioTest.QuietGapCaptureDevice(clock)
        val buffer = ConversationDictationAudioChunkBuffer(sessionId = 10L)
        assertTrue(buffer.append(byteArrayOf(1, 0, 2, 0), 4, hasSpeech = true))
        buffer.finish()
        val capture = ConversationDictationCallerAudio(device, buffer, elapsedRealtime = clock::now)
        try {
            for (cancelFirst in listOf(false, true)) {
                val stream = checkNotNull(capture.openProviderStream())
                val session =
                    AndroidConversationDictationPlatformSession(
                        SpeechRecognizer.createSpeechRecognizer(
                            context,
                            ComponentName(context.packageName, "TestRecognitionService"),
                        ),
                        stream,
                        object : ConversationDictationRecognitionListener {
                            override fun onReady() = Unit

                            override fun onEndOfSpeech() = Unit

                            override fun onResult(transcript: String?) = Unit

                            override fun onError(error: ConversationDictationFailure) = Unit
                        },
                        offline = OfflineSpeechSession(context, { arrayListOf() }, OfflineSpeechRequests()),
                        providerIsCurrent = { true },
                    )
                try {
                    if (cancelFirst) {
                        session.cancel()
                        val successor = checkNotNull(capture.openProviderStream())
                        successor.cancel()
                        successor.closeProviderEnd()
                    }
                } finally {
                    session.destroy()
                }
                val successor = checkNotNull(capture.openProviderStream())
                successor.cancel()
                successor.closeProviderEnd()
                assertEquals(4, buffer.bufferedBytes)
            }
        } finally {
            capture.discard {}
        }
    }

    /** Stop after a quiet boundary includes the native drain in the same contextual provider request. */
    @Test
    fun finishJustAfterQuietBoundaryFeedsOneContextualRequestIncludingNativeDrain() {
        val clock = ConversationDictationCallerAudioTest.FakeElapsedRealtime()
        val device = ConversationDictationCallerAudioTest.QuietGapCaptureDevice(clock, finalRead = true)
        val writes = CopyOnWriteArrayList<Int>()
        val buffer =
            ConversationDictationAudioChunkBuffer(
                sessionId = 9L,
                minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
            )
        val capture =
            ConversationDictationCallerAudio(
                device = device,
                buffer = buffer,
                pipeWriter = ConversationDictationAudioPipeWriter { _, _, _, length -> length.also(writes::add) },
                elapsedRealtime = clock::now,
            )
        val stream = checkNotNull(capture.openProviderStream())
        val closed = CountDownLatch(1)
        val fed = CountDownLatch(1)
        stream.onFeedClosed(fed::countDown)
        try {
            assertTrue(stream.start())
            device.waitingForQuiet.awaitSignal()
            device.allowQuiet.countDown()
            device.waitingForEnd.awaitSignal()
            assertTrue(writes.isEmpty())
            stream.finishCapture(closed::countDown)
            device.allowEnd.countDown()
            closed.awaitSignal()
            fed.awaitSignal()
            assertEquals(listOf(355_200), writes)
            assertEquals(true, stream.containsSpeech())
            assertTrue(stream.fullyFed())
            assertTrue(stream.isFinalChunk())
            assertTrue(stream.acknowledge())
            assertFalse(capture.hasPending())
        } finally {
            device.allowQuiet.countDown()
            device.allowEnd.countDown()
            stream.cancel()
            stream.closeProviderEnd()
            capture.discard {}
        }
    }
}
