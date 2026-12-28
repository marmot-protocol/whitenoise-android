package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.ComponentName
import android.content.ContentProvider
import android.os.SystemClock
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The provider's stored cause replaces an Android error only when it is certainly about that request (#5810). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OfflineSpeechFailureReasonTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val providers = OfflineSpeechProviderFixture(context)
    private val requests = OfflineSpeechRequests()

    /** Every documented cause leads to the one recovery that can clear it. */
    @Test
    fun eachCauseNamesItsRecovery() {
        val expected =
            mapOf(
                ("no_model" to 13) to ConversationDictationFailure.SpeechModelNeeded,
                ("no_model" to 4) to ConversationDictationFailure.SpeechModelNeeded,
                ("model_load_failed" to 13) to ConversationDictationFailure.SpeechModelNeeded,
                ("language_not_supported" to 13) to ConversationDictationFailure.SpeechLanguageUnsupported,
                ("service_stopped" to 4) to ConversationDictationFailure.ProviderDisconnected,
                ("busy" to 8) to ConversationDictationFailure.RecognizerBusy,
                ("mic_unavailable" to 3) to ConversationDictationFailure.MicrophoneInUse,
                ("input_failed" to 3) to ConversationDictationFailure.Unknown,
                ("engine_failed" to 4) to ConversationDictationFailure.Unknown,
                ("job_lost" to 4) to ConversationDictationFailure.Unknown,
            )
        for ((cause, failure) in expected) {
            assertEquals("$cause", failure, accept(cause.first, cause.second)?.dictationFailure)
        }
    }

    /** A cause that cannot produce the reported error belongs to something else, and an unknown one to nothing. */
    @Test
    fun aCauseThatDoesNotFitTheErrorIsRefused() {
        val mismatched = listOf("busy" to 4, "no_model" to 8, "input_failed" to 13, "mic_unavailable" to 4)

        for ((wire, code) in mismatched) assertNull("$wire for $code", accept(wire, code))
        assertNull(accept("quota_exceeded", SpeechRecognizer.ERROR_SERVER))
        assertNull(accept("", SpeechRecognizer.ERROR_SERVER))
    }

    /** Only a failure recorded during this request, close to when its error arrived, can be its own. */
    @Test
    fun aStaleOrImpossibleAgeIsRefused() {
        val request = OfflineSpeechRequest(startedAtMillis = 10_000L, contested = false)

        /** Reads a missing-model row recorded [age] ago, 100 ms after the error arrived at 60 s. */
        fun read(age: Long): OfflineSpeechFailureReason? {
            val row = OfflineSpeechFailureRow("no_model", age, askedAtMillis = 60_100L)
            return offlineSpeechFailureReason(row, request, 13, 60_000L)
        }

        assertEquals(OfflineSpeechFailureReason.NoModel, read(0L))
        assertEquals(OfflineSpeechFailureReason.NoModel, read(2_100L))
        assertNull("recorded long before the error", read(2_101L))
        assertNull("recorded in the future", read(-1L))
        val quick = OfflineSpeechRequest(startedAtMillis = 59_900L, contested = false)
        assertNull(
            "recorded before the request started",
            offlineSpeechFailureReason(OfflineSpeechFailureRow("no_model", 201L, 60_100L), quick, 13, 60_000L),
        )
    }

    /** Two requests that overlapped cannot tell whose failure is stored, even after one of them ended. */
    @Test
    fun overlappingRequestsNeverClaimTheStoredCause() {
        val dictation = requests.begin(0L)
        val voiceNote = requests.begin(0L)
        requests.end(voiceNote)

        assertTrue(dictation.contested && voiceNote.contested)
        requests.end(dictation)
        assertEquals(false, requests.begin(0L).contested)
    }

    /** A session that fails for a missing model says so, although Android only reported a server error. */
    @Test
    fun aVerifiedSessionReportsTheStoredCause() {
        providers.installOffline()
        val provider = publish(FakeSpeechFailureProvider("no_model"))

        assertEquals(listOf(ConversationDictationFailure.SpeechModelNeeded), failSession(SpeechRecognizer.ERROR_SERVER))
        val (uri, columns) = provider.queries.single()
        assertEquals("content://app.offlinespeechtotext.failure/last", uri.toString())
        assertEquals(listOf("reason", "age_ms"), columns)
    }

    /** Errors that already name their cause are reported at once, without asking the provider. */
    @Test
    fun aClearErrorIsNotLookedUp() {
        providers.installOffline()
        val provider = publish(FakeSpeechFailureProvider("no_model"))

        assertEquals(listOf(ConversationDictationFailure.NoMatch), failSession(SpeechRecognizer.ERROR_NO_MATCH))
        assertEquals(
            listOf(ConversationDictationFailure.SpeechLanguageUnsupported),
            failSession(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED),
        )
        assertTrue(provider.queries.isEmpty())
    }

    /** Without a trustworthy row the plain Android error stands, and the session still ends. */
    @Test
    fun aMissingStaleOrFailedAnswerKeepsTheAndroidError() {
        providers.installOffline()
        val raw = listOf(ConversationDictationFailure.ProviderUnavailable)

        assertEquals("no provider published", raw, failSession(SpeechRecognizer.ERROR_SERVER))
        publish(FakeSpeechFailureProvider(reason = null))
        assertEquals("no row", raw, failSession(SpeechRecognizer.ERROR_SERVER))
        publish(FakeSpeechFailureProvider("no_model", ageMillis = 59_000L))
        assertEquals("an older request's row", raw, failSession(SpeechRecognizer.ERROR_SERVER))
        publish(FakeSpeechFailureProvider("no_model") { throw IllegalStateException("provider crashed") })
        assertEquals("a failing provider", raw, failSession(SpeechRecognizer.ERROR_SERVER))
    }

    /** An older build leaves the address free, so another app that claims it is not even asked. */
    @Test
    fun anotherAppAtTheAddressIsNotAsked() {
        providers.installOffline()
        val squatter = FakeSpeechFailureProvider("no_model")
        providers.publishFailures(squatter, owner = "org.squatter")

        assertEquals(
            listOf(ConversationDictationFailure.ProviderUnavailable),
            failSession(SpeechRecognizer.ERROR_SERVER),
        )
        assertTrue(squatter.queries.isEmpty())
    }

    /** A provider that never answers holds the error back for a bounded time only. */
    @Test
    fun aSilentProviderIsAbandonedInBoundedTime() {
        providers.installOffline()
        val release = CountDownLatch(1)
        publish(FakeSpeechFailureProvider("no_model") { release.await(30, TimeUnit.SECONDS) })
        try {
            val reported = mutableListOf<OfflineSpeechFailureReason?>()
            val request = requests.begin()
            askOfflineSpeechFailureReason(context, request, SpeechRecognizer.ERROR_SERVER) { reported += it }

            shadowOf(context.mainLooper).idleFor(Duration.ofMillis(OFFLINE_SPEECH_FAILURE_TIMEOUT_MILLIS - 1))
            assertTrue(reported.isEmpty())
            shadowOf(context.mainLooper).idleFor(Duration.ofMillis(1))
            assertEquals(listOf<OfflineSpeechFailureReason?>(null), reported)
        } finally {
            release.countDown()
        }
    }

    /** A slow answer never makes an older failure look recent enough to explain this request. */
    @Test
    fun aSlowAnswerDoesNotWidenTheFreshnessBounds() {
        providers.installOffline()

        assertNull("recorded 100 ms before the start", askSlowly(ranFor = 200L, age = 300L, answerDelay = 200L))
        assertNull("recorded 2.5 s before the error", askSlowly(ranFor = 60_000L, age = 2_500L, answerDelay = 900L))
        val own = askSlowly(ranFor = 200L, age = 150L, answerDelay = 200L)
        assertEquals("recorded during the request", OfflineSpeechFailureReason.NoModel, own)
    }

    /** Another speech app's error is never explained by the offline provider's table. */
    @Test
    fun anotherProvidersErrorIsNeverLookedUp() {
        providers.installOffline()
        val provider = publish(FakeSpeechFailureProvider("no_model"))
        providers.install(ComponentName("org.other", "org.other.Recognition"))

        val errors = failSession(SpeechRecognizer.ERROR_SERVER, ComponentName("org.other", "org.other.Recognition"))

        assertEquals(listOf(ConversationDictationFailure.ProviderUnavailable), errors)
        assertTrue(provider.queries.isEmpty())
    }

    /** Classifies a row recorded just now by an uncontested request that failed with [code]. */
    private fun accept(
        wire: String,
        code: Int,
    ): OfflineSpeechFailureReason? {
        val request = OfflineSpeechRequest(startedAtMillis = 0L, contested = false)
        return offlineSpeechFailureReason(OfflineSpeechFailureRow(wire, 0L, 5_010L), request, code, 5_000L)
    }

    /**
     * Asks about a request that started [ranFor] ms ago and failed just now. The provider reads its missing-model
     * row, by then [age] ms old, and needs another [answerDelay] ms to return it.
     */
    private fun askSlowly(
        ranFor: Long,
        age: Long,
        answerDelay: Long,
    ): OfflineSpeechFailureReason? {
        publish(
            FakeSpeechFailureProvider("no_model", ageMillis = age) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(answerDelay))
            },
        )
        val request = OfflineSpeechRequest(SystemClock.elapsedRealtime() - ranFor, contested = false)
        val answers = mutableListOf<OfflineSpeechFailureReason?>()
        askOfflineSpeechFailureReason(context, request, SpeechRecognizer.ERROR_SERVER) { answers += it }
        awaitMain { answers.isNotEmpty() }
        return answers.single()
    }

    /** Publishes [provider] as the offline app's own and returns it. */
    private fun <T : ContentProvider> publish(provider: T): T = provider.also(providers::publishFailures)

    /** Ends one real platform session on [service] with [code] and returns the errors its owner heard. */
    private fun failSession(
        code: Int,
        service: ComponentName = offlineSpeechRecognitionService,
    ): List<ConversationDictationFailure> {
        val errors = mutableListOf<ConversationDictationFailure>()
        val verified = service == offlineSpeechRecognitionService
        val session =
            AndroidConversationDictationPlatformSession(
                recognizer = SpeechRecognizer.createSpeechRecognizer(context, service),
                callerAudio = null,
                listener =
                    object : ConversationDictationRecognitionListener by QuietRecognitionListener {
                        /** Records what the dictation controller would hear. */
                        override fun onError(error: ConversationDictationFailure) {
                            errors += error
                        }
                    },
                offline = OfflineSpeechSession(context, { arrayListOf() }, requests).takeIf { verified },
                providerIsCurrent = { true },
            )
        session.start()
        shadowOf(context.mainLooper).idle()
        shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerOnError(code)
        awaitMain { errors.isNotEmpty() }
        session.destroy()
        return errors
    }

    /** Pumps the main thread until the lookup's own worker thread has reported. */
    private fun awaitMain(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(context.mainLooper).idle()
            if (!done()) Thread.yield()
        }
        assertTrue("the session reported in time at ${SystemClock.elapsedRealtime()}", done())
    }
}
