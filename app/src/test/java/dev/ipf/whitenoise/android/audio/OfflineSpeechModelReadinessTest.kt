package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.ComponentName
import android.os.Build
import android.speech.RecognitionSupport
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration

/** The verified provider is asked about its model once, on one connection, before any audio is captured (#5810). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OfflineSpeechModelReadinessTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val providers = OfflineSpeechProviderFixture(context)
    private var wordReads = 0
    private val platform =
        AndroidConversationDictationPlatform(context) {
            wordReads += 1
            sequenceOf("Ada")
        }

    /** Each documented answer means one thing, and only a usable or silent one keeps the connection. */
    @Test
    fun eachDocumentedAnswerDecidesWhetherRecordingMayStart() {
        providers.installOffline()
        val answers =
            mapOf(
                support { addInstalledOnDeviceLanguage("en") } to OfflineSpeechModelReadiness.Ready,
                support { addPendingOnDeviceLanguage("en") } to OfflineSpeechModelReadiness.DownloadPending,
                support { addSupportedOnDeviceLanguage("en") } to OfflineSpeechModelReadiness.SetupNeeded,
                support { } to OfflineSpeechModelReadiness.Unknown,
                support {
                    addSupportedOnDeviceLanguage("en")
                    addPendingOnDeviceLanguage("de")
                    addInstalledOnDeviceLanguage("fr")
                } to OfflineSpeechModelReadiness.Ready,
            )
        for ((support, expected) in answers) {
            val (seen, recognizer) = ask()
            shadowOf(recognizer).triggerSupportResult(support)
            idle()

            assertEquals(listOf(expected), seen)
            assertEquals("$expected keeps the connection", expected.blocks, shadowOf(recognizer).isDestroyed)
        }
    }

    /** A refused language is an answer, while any other support error proves nothing about the model. */
    @Test
    fun onlyARefusedLanguageBlocksAmongSupportErrors() {
        providers.installOffline()
        val errors =
            mapOf(
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to OfflineSpeechModelReadiness.LanguageUnsupported,
                SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT to OfflineSpeechModelReadiness.Unknown,
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED to OfflineSpeechModelReadiness.Unknown,
            )
        for ((error, expected) in errors) {
            val (seen, recognizer) = ask()
            shadowOf(recognizer).triggerSupportError(error)
            idle()

            assertEquals("error $error", listOf(expected), seen)
        }
    }

    /** A provider that stays silent delays the microphone by a bounded time, and its late answer changes nothing. */
    @Test
    fun silenceBecomesUnknownInBoundedTimeAndLateAnswersAreIgnored() {
        providers.installOffline()
        val (seen, recognizer) = ask()

        shadowOf(context.mainLooper).idleFor(Duration.ofMillis(OFFLINE_SPEECH_READINESS_TIMEOUT_MILLIS - 1))
        assertTrue(seen.isEmpty())
        shadowOf(context.mainLooper).idleFor(Duration.ofMillis(1))
        shadowOf(recognizer).triggerSupportResult(support { addPendingOnDeviceLanguage("en") })
        idle()

        assertEquals(listOf(OfflineSpeechModelReadiness.Unknown), seen)
        assertFalse(shadowOf(recognizer).isDestroyed)
    }

    /** The recording uses the connection that answered, and the question itself never asks for a chat's names. */
    @Test
    fun theSessionTakesTheCheckedRecognizer() {
        providers.installOffline()
        val (_, recognizer) = ask()
        shadowOf(recognizer).triggerSupportResult(support { addInstalledOnDeviceLanguage("en") })
        idle()
        assertEquals(0, wordReads)

        val session = platform.createSession(offlineSpeechTarget(), QuietRecognitionListener)
        assertSame(recognizer, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        session.destroy()
        assertTrue(shadowOf(recognizer).isDestroyed)

        platform.createSession(offlineSpeechTarget(), QuietRecognitionListener).destroy()
        assertNotSame(recognizer, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    /** Leaving before the recording starts drops the answer and closes the connection the question opened. */
    @Test
    fun anAbandonedQuestionReleasesItsRecognizerAndStaysQuiet() {
        providers.installOffline()
        val seen = mutableListOf<OfflineSpeechModelReadiness>()
        platform.recognitionConfigured()
        val question = platform.checkSpeechModel { seen += it }
        val recognizer = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())

        question.cancel()
        platform.discardCallerAudio {}
        shadowOf(recognizer).triggerSupportResult(support { addInstalledOnDeviceLanguage("en") })
        shadowOf(context.mainLooper).idleFor(Duration.ofMillis(OFFLINE_SPEECH_READINESS_TIMEOUT_MILLIS))

        assertTrue(seen.isEmpty())
        assertTrue(shadowOf(recognizer).isDestroyed)
    }

    /** Another speech app keeps the behavior it always had, because it never agreed to this question. */
    @Test
    fun anotherProviderIsNeverAsked() {
        providers.install(ComponentName("org.other", "org.other.Recognition"))

        assertPassesThroughWithoutAConnection()
    }

    /** Android 12 has no such question, so the recording starts as before. */
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun olderAndroidVersionsAreNeverAsked() {
        providers.installOffline()

        assertPassesThroughWithoutAConnection()
    }

    /** Expects an immediate unknown answer that created no recognizer. */
    private fun assertPassesThroughWithoutAConnection() {
        val seen = mutableListOf<OfflineSpeechModelReadiness>()
        assertTrue(platform.recognitionConfigured())
        platform.checkSpeechModel { seen += it }

        assertEquals(listOf(OfflineSpeechModelReadiness.Unknown), seen)
        assertNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    /** Asks the installed provider and returns the collected answers with the recognizer that carries them. */
    private fun ask(): Pair<List<OfflineSpeechModelReadiness>, SpeechRecognizer> {
        val seen = mutableListOf<OfflineSpeechModelReadiness>()
        assertTrue(platform.recognitionConfigured())
        platform.checkSpeechModel { seen += it }
        idle()
        assertTrue("no answer before the provider gives one", seen.isEmpty())
        return seen to checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
    }

    /** Runs what is due on the main thread now. */
    private fun idle() = shadowOf(context.mainLooper).idle()

    /** Builds one provider answer. */
    private fun support(build: RecognitionSupport.Builder.() -> Unit): RecognitionSupport {
        val builder = RecognitionSupport.Builder()
        return builder.apply(build).build()
    }
}
