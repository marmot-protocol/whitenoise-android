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

        /** Android can refuse a microphone without an exception. Only the recording state then shows it. */
        override fun start() {
            recording = starts
        }

        /** Never delivers sound: these tests look only at who holds the microphone. */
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

    /** White Noise's own recorder; with [starts] false Android refuses it the microphone. */
    private fun capture(
        starts: Boolean,
        continuous: Boolean = false,
    ) = ConversationDictationCallerAudio(
        device = Recorder(starts),
        buffer = ConversationDictationAudioChunkBuffer(sessionId = 1L, chunkBytes = 4, maxBufferedBytes = 64),
        continuousStreaming = continuous,
    )

    /** A session of the real recognizer class. Without [capture] the provider records for itself. */
    private fun session(
        capture: ConversationDictationCallerAudio?,
        providerIsCurrent: () -> Boolean = { true },
    ) = AndroidConversationDictationPlatformSession(
        recognizer = SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService),
        callerAudio = capture?.let { checkNotNull(it.openProviderStream({}, contextEdges = null)) },
        listener =
            object : ConversationDictationRecognitionListener {
                override fun onReady() = Unit

                override fun onEndOfSpeech() = Unit

                override fun onResult(transcript: String?) = Unit

                /** Collects failures in order, since a second report for one session would also be a fault. */
                override fun onError(error: ConversationDictationFailure) {
                    errors += error
                }
            },
        offline = null,
        providerIsCurrent = providerIsCurrent,
    )

    /** Raises a platform error code and waits until the delayed lookup of its cause has reported a failure. */
    private fun reportError(code: Int) {
        shadowOf(context.mainLooper).idle()
        shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerOnError(code)
        awaitCondition {
            shadowOf(context.mainLooper).idle()
            errors.isNotEmpty()
        }
    }

    /** The provider's microphone stops after a short pause, so a silent switch would cut a long dictation. */
    @Test
    fun recorderThatCannotStartFailsVisiblyInsteadOfUsingTheProvidersMicrophone() {
        val session = session(capture(starts = false))
        assertThrows(ConversationDictationCaptureUnavailableException::class.java) { session.start() }
        shadowOf(context.mainLooper).idle()
        assertFalse(session.usesCallerAudioCapture())
        session.destroy()
    }

    /** Here an audio error does mean the microphone, so the person is told that something else uses it. */
    @Test
    fun providerThatRecordsForItselfReportsItsOwnMicrophone() {
        val session = session(capture = null)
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
        val session = session(capture)
        session.start()
        assertTrue(session.usesCallerAudioCapture())
        reportError(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(listOf(ConversationDictationFailure.ProviderDisconnected), errors)
        session.destroy()
        capture.discard {}
    }

    /** The language needs the user, however often the service is asked; a bare server error may pass. */
    @Test
    fun onlyAProblemThatTheUserMustSolveNeedsSetup() {
        assertTrue(needsSetupAfter(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
        assertTrue(needsSetupAfter(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
        assertFalse(needsSetupAfter(SpeechRecognizer.ERROR_SERVER))
        assertEquals(List(3) { ConversationDictationFailure.ProviderUnavailable }, errors)
    }

    /** Runs a fresh session into the platform error [code] and returns its verdict once the failure is reported. */
    private fun needsSetupAfter(code: Int): Boolean {
        val capture = capture(starts = true)
        val session = session(capture)
        session.start()
        val before = errors.size
        shadowOf(context.mainLooper).idle()
        shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerOnError(code)
        awaitCondition {
            shadowOf(context.mainLooper).idle()
            errors.size > before
        }
        return session.needsSetup().also {
            session.destroy()
            capture.discard {}
        }
    }

    /** The cause decides the outcome: a lost microphone is final, while a failed pipe is worth another request. */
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
