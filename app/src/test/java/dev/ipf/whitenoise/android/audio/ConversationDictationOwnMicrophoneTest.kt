package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer

/** A provider that reads White Noise's audio must never take over the microphone unnoticed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationOwnMicrophoneTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val errors = mutableListOf<ConversationDictationFailure>()

    private class Recorder(
        private val starts: Boolean,
    ) : ConversationDictationAudioCaptureDevice {
        override val initialized = true
        override var recording = false

        override fun start() {
            recording = starts
        }

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            Thread.sleep(1L)
            return 0
        }

        override fun stop() {
            recording = false
        }

        override fun release() = Unit
    }

    private fun capture(
        starts: Boolean,
        continuous: Boolean = false,
    ) = ConversationDictationCallerAudio(
        device = Recorder(starts),
        buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 4, maxBufferedBytes = 64),
        continuousStreaming = continuous,
    )

    private fun session(
        capture: ConversationDictationCallerAudio,
        ownMicrophoneOnly: Boolean,
    ) = AndroidConversationDictationPlatformSession(
        recognizer = SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService),
        callerAudio = checkNotNull(capture.openProviderStream({}, contextEdges = null)),
        listener =
            object : ConversationDictationRecognitionListener {
                override fun onReady() = Unit

                override fun onEndOfSpeech() = Unit

                override fun onResult(transcript: String?) = Unit

                override fun onError(error: ConversationDictationFailure) {
                    errors += error
                }
            },
        offline = null,
        providerIsCurrent = { true },
        ownMicrophoneOnly = ownMicrophoneOnly,
    )

    private fun reportError(code: Int) {
        shadowOf(context.mainLooper).idle()
        shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerOnError(code)
        awaitCondition {
            shadowOf(context.mainLooper).idle()
            errors.isNotEmpty()
        }
    }

    @Test
    fun recorderThatCannotStartFailsVisiblyInsteadOfUsingTheProvidersMicrophone() {
        val session = session(capture(starts = false), ownMicrophoneOnly = true)
        assertThrows(ConversationDictationCaptureUnavailableException::class.java) { session.start() }
        shadowOf(context.mainLooper).idle()
        assertFalse(session.usesCallerAudioCapture())
        session.destroy()
    }

    @Test
    fun providerWithoutKnownCallerAudioSupportKeepsItsOwnMicrophone() {
        val session = session(capture(starts = false), ownMicrophoneOnly = false)
        session.start()
        assertFalse(session.usesCallerAudioCapture())
        reportError(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(listOf(ConversationDictationFailure.MicrophoneInUse), errors)
        session.destroy()
    }

    /** White Noise holds the microphone, so the provider can only mean our pipe. */
    @Test
    fun audioErrorBesideTheOwnRecorderIsAProviderFault() {
        val capture = capture(starts = true)
        val session = session(capture, ownMicrophoneOnly = true)
        session.start()
        assertTrue(session.usesCallerAudioCapture())
        reportError(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(listOf(ConversationDictationFailure.ProviderDisconnected), errors)
        session.destroy()
        capture.discard {}
    }

    @Test
    fun onlyProvidersWithoutAReadableDescriptorMayRecordThemselves() {
        val supported = ConversationDictationCallerAudioRequirement.Supported
        val unknown = ConversationDictationCallerAudioRequirement.Unknown
        val notNeeded = ConversationDictationCallerAudioRequirement.NotNeeded
        assertTrue(conversationDictationOwnMicrophoneOnly(null, true, supported))
        assertFalse(conversationDictationOwnMicrophoneOnly(null, true, unknown))
        assertFalse(conversationDictationOwnMicrophoneOnly(null, true, notNeeded))
        assertFalse(conversationDictationOwnMicrophoneOnly(null, false, notNeeded))
        assertTrue(conversationDictationOwnMicrophoneOnly(capture(starts = true, continuous = true), true, unknown))
        // A recorder that ended by itself is never replaced by another microphone.
        val ended = capture(starts = true).apply { finish {} }
        assertTrue(conversationDictationOwnMicrophoneOnly(ended, true, unknown))
    }

    @Test
    fun missingStreamNamesWhatIsMissing() {
        assertTrue(missingCallerAudioStream(null, true) is ConversationDictationCaptureUnavailableException)
        assertTrue(
            missingCallerAudioStream(capture(starts = true, continuous = true), providerContinuous = false)
                is ConversationDictationProviderUnavailableException,
        )
        val pipeFailed = missingCallerAudioStream(capture(starts = true), providerContinuous = false)
        assertFalse(pipeFailed is ConversationDictationCaptureUnavailableException)
    }
}
