package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.os.Build
import android.speech.RecognitionSupport
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A voice note is not decoded for a speech model that is known to be missing (#5810). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentModelReadinessTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var recording: File

    /** Installs the verified provider and an empty file, which the decoder refuses before it needs a service. */
    @Before
    fun prepare() {
        OfflineSpeechProviderFixture(context).installOffline()
        recording = File.createTempFile("voice", ".ogg", context.cacheDir)
    }

    /** Stops whatever a failed assertion left running. */
    @After
    fun finish() = scope.cancel()

    /** A blocking answer is the whole result, and the connection it used is closed. */
    @Test
    fun aBlockingAnswerEndsTheTranscriptionBeforeDecoding() {
        val expected =
            mapOf(
                RecognitionSupport.Builder().addSupportedOnDeviceLanguage("en").build() to
                    AttachmentSpeechFailure.MODEL_NEEDED,
                RecognitionSupport.Builder().addPendingOnDeviceLanguage("en").build() to
                    AttachmentSpeechFailure.MODEL_DOWNLOADING,
            )
        for ((support, failure) in expected) {
            val (transcription, recognizer) = askedTranscription()
            shadowOf(recognizer).triggerSupportResult(support)

            assertEquals(failure, transcription.failure())
            assertTrue(shadowOf(recognizer).isDestroyed)
        }
        val (transcription, recognizer) = askedTranscription()
        shadowOf(recognizer).triggerSupportError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
        assertEquals(AttachmentSpeechFailure.LANGUAGE_UNSUPPORTED, transcription.failure())
    }

    /** An answer that proves nothing lets decoding go ahead, which this empty file then fails. */
    @Test
    fun anUnknownAnswerGoesOnToDecode() {
        val (transcription, recognizer) = askedTranscription()
        shadowOf(recognizer).triggerSupportResult(RecognitionSupport.Builder().build())

        assertTrue("the decoder refused the file", transcription.end() is IOException)
        assertTrue(shadowOf(recognizer).isDestroyed)
    }

    /** Android 12 cannot hand a recording to the provider, so nothing is asked, decoded or connected there. */
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun olderAndroidVersionsAreRefusedBeforeTheProviderIsAsked() {
        ShadowSpeechRecognizer.reset()
        val transcription = scope.async { runCatching { transcribeAttachment(context, recording) } }

        assertEquals(AttachmentSpeechFailure.ANDROID_VERSION, transcription.failure())
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    /** Starts a transcription and returns it once the provider holds the readiness question. */
    private fun askedTranscription(): Pair<Deferred<Result<String>>, SpeechRecognizer> {
        ShadowSpeechRecognizer.reset()
        val transcription = scope.async { runCatching { transcribeAttachment(context, recording) } }
        pumpUntil { ShadowSpeechRecognizer.getLatestSpeechRecognizer() != null }
        shadowOf(context.mainLooper).idle()
        return transcription to checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    /** Waits for this transcription to end and returns why it failed. */
    private fun Deferred<Result<String>>.failure(): AttachmentSpeechFailure {
        val cause = end()
        return (cause as? AttachmentSpeechException ?: throw AssertionError("unexpected end", cause)).failure
    }

    /** Waits for this transcription to end and returns what stopped it. */
    private fun Deferred<Result<String>>.end(): Throwable? {
        pumpUntil { isCompleted }
        return getCompleted().exceptionOrNull()
    }

    /** Runs the main thread until work on other threads reaches [done]. */
    private fun pumpUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!done()) {
            assertTrue("the transcription moved on in time", System.nanoTime() < deadline)
            shadowOf(context.mainLooper).idle()
            Thread.yield()
        }
    }
}
