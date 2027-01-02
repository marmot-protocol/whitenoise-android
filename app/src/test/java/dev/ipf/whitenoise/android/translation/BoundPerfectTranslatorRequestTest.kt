package dev.ipf.whitenoise.android.translation

import app.offlinetranslator.aidl.ITranslationCallback
import app.offlinetranslator.aidl.ITranslationService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BoundPerfectTranslatorRequestTest {
    /** An early response is valid and equivalent language aliases are mapped before the one submission. */
    @Test
    fun earlyCallbackReturnsTheRequestedLanguageWithoutAProbeSubmission() =
        runBlocking {
            val service = TestService()
            assertEquals("你好", request(service, source = "", target = "zh_hant"))
            assertEquals(listOf("Hello", "", "zh-TW"), service.submission)
            assertEquals("你好", request(service, source = "tl", target = "nb"))
            assertEquals(listOf("Hello", "fil", "no"), service.submission)
        }

    /** Every failed capability check leaves the message on this side of Binder. */
    @Test
    fun incompatibleProtocolMissingModelAndUnadvertisedLanguagesBlockSubmission() =
        runBlocking {
            val cases =
                listOf(
                    TestService(protocol = 2) to TranslationFailure.INCOMPATIBLE_ENGINE,
                    TestService(installed = false) to TranslationFailure.MODEL_MISSING,
                    TestService(languages = arrayOf("en")) to TranslationFailure.UNSUPPORTED_LANGUAGE,
                    TestService(languages = arrayOf("es")) to TranslationFailure.UNSUPPORTED_MESSAGE_LANGUAGE,
                )
            for ((service, expected) in cases) {
                assertEquals(expected, failureOf { request(service) })
                assertNull(service.submission)
            }
        }

    /** The advertised input limit includes its final UTF-16 code unit. */
    @Test
    fun limitRejectsOnlyInputsAboveEightThousandCharacters() =
        runBlocking {
            val service = TestService()
            val supported = "a".repeat(8_000)
            assertEquals("你好", request(service, text = supported))
            assertEquals(supported, service.submission?.first())
            val noSubmission = TestService()
            assertEquals(TranslationFailure.INPUT_TOO_LONG, failureOf { request(noSubmission, text = supported + "a") })
            assertNull(noSubmission.submission)
        }

    /** A provider rejected after capability discovery receives no message text. */
    @Test
    fun providerIsRevalidatedAfterReadinessBeforeTextIsSent() =
        runBlocking {
            val service = TestService()
            var validations = 0
            val failure =
                failureOf {
                    translateOnBoundPerfectTranslator(service, "Hello", "en", "es") {
                        if (++validations == 2) throw TranslationException(TranslationFailure.UNVERIFIED_ENGINE)
                    }
                }
            assertEquals(TranslationFailure.UNVERIFIED_ENGINE, failure)
            assertNull(service.submission)
        }

    /** Mismatched IDs and invalid result sizes fail without publishing a rendition. */
    @Test
    fun onlyAValidatedCallbackBecomesAResult() =
        runBlocking {
            val wrongId = TestService { callback -> callback.onTranslationResult("previous", "Wrong message", "en") }
            assertEquals(TranslationFailure.ENGINE, failureOf { request(wrongId) })
            val malformed = TestService { callback -> callback.onTranslationResult(ID, "", "en") }
            assertEquals(TranslationFailure.ENGINE, failureOf { request(malformed) })
            val oversized =
                TestService { callback ->
                    callback.onTranslationResult(ID, "x".repeat(MAX_TRANSLATION_TEXT + 1), "en")
                }
            assertEquals(TranslationFailure.ENGINE, failureOf { request(oversized) })
        }

    /** Provider diagnostics stay out of public errors for known and unknown codes. */
    @Test
    fun errorsExposeOnlyTheTypedReason() =
        runBlocking {
            val cases =
                listOf(
                    1 to TranslationFailure.INVALID_REQUEST,
                    2 to TranslationFailure.INPUT_TOO_LONG,
                    3 to TranslationFailure.UNSUPPORTED_REQUEST_LANGUAGE,
                    4 to TranslationFailure.MODEL_MISSING,
                    5 to TranslationFailure.ENGINE_BUSY,
                    6 to TranslationFailure.ENGINE,
                    7 to TranslationFailure.TIMEOUT,
                    8 to TranslationFailure.ENGINE,
                    99 to TranslationFailure.ENGINE,
                )
            for ((code, expected) in cases) {
                val service = TestService { it.onTranslationError(ID, code, "original message") }
                assertEquals(expected, failureOf { request(service) })
            }
        }

    /** A provider language callback leaves its message original and lets the next message translate. */
    @Test
    fun unsupportedLanguageCallbackDoesNotPauseOtherMessages() =
        runBlocking {
            val refusal = TestService { it.onTranslationError(ID, 3, "provider rejected this message") }
            val accepted = TestService()
            val engine =
                object : TranslationEngine {
                    override val identity = TranslationEngineIdentity(PERFECT_TRANSLATOR_PACKAGE, "verified", 171L)
                    override val trust = TranslationTrust.LOCAL

                    override suspend fun translate(
                        text: String,
                        source: String,
                        target: String,
                    ): String {
                        val service = if (text == "unrecognized source") refusal else accepted
                        return request(service, text, source, target)
                    }
                }
            val session = ConversationTranslationSession(this, { engine }, { true })
            val unsupported = TranslationSource("one", "unrecognized source", "es")
            val supported = TranslationSource("two", "recognized source", "es")

            session.requestAutomatic(listOf(unsupported))
            withTimeout(5_000L) { while (session.pendingSources.isNotEmpty()) yield() }
            assertEquals(listOf(unsupported.text, "", "es"), refusal.submission)
            assertNull(session.renditions[unsupported])
            assertNull(session.failure)

            session.requestAutomatic(listOf(supported))
            withTimeout(5_000L) { while (session.pendingSources.isNotEmpty()) yield() }
            assertEquals("你好", session.renditions[supported]?.text)
        }

    /** A cancelled coroutine retires its exact provider ID before any late reply can be used. */
    @Test
    fun cancellingAnAcceptedRequestCancelsItsIdAndIgnoresTheLateCallback() =
        runBlocking {
            val callback = CompletableDeferred<ITranslationCallback>()
            val service = TestService { callback.complete(it) }
            val translation = async { request(service) }
            val late = withTimeout(3_000L) { callback.await() }
            assertFalse(translation.isCompleted)
            translation.cancelAndJoin()
            assertEquals(ID, withTimeout(3_000L) { service.cancelled.await() })
            late.onTranslationResult(ID, "late text", "en")
            assertEquals(true, translation.isCancelled)
        }

    /** A synchronous Binder reply can supply the ID after the waiting coroutine has cancelled. */
    @Test
    fun cancellationBeforeBinderReturnsStillCancelsTheReturnedId() =
        runBlocking {
            val allowReturn = CountDownLatch(1)
            val entered = CompletableDeferred<Unit>()
            val service =
                TestService {
                    entered.complete(Unit)
                    // The synchronous remote Binder transaction may finish after the caller was cancelled.
                    try {
                        check(allowReturn.await(5, TimeUnit.SECONDS))
                    } catch (_: InterruptedException) {
                        check(allowReturn.await(5, TimeUnit.SECONDS))
                    }
                }
            try {
                val translation = async { request(service) }
                withTimeout(3_000L) { entered.await() }
                translation.cancelAndJoin()
            } finally {
                allowReturn.countDown()
            }
            assertEquals(ID, withTimeout(3_000L) { service.cancelled.await() })
        }

    /** Submit one bounded request to the fake provider. */
    private suspend fun request(
        service: ITranslationService,
        text: String = "Hello",
        source: String = "en",
        target: String = "es",
    ): String = withTimeout(5_000L) { translateOnBoundPerfectTranslator(service, text, source, target) {} }

    /** Require a typed public failure whose message contains only the code. */
    private suspend fun failureOf(operation: suspend () -> String): TranslationFailure {
        val error = runCatching { operation() }.exceptionOrNull() as TranslationException
        assertEquals(error.failure.name, error.message)
        return error.failure
    }

    internal class TestService(
        private val protocol: Int = 1,
        private val installed: Boolean = true,
        private val languages: Array<String> = arrayOf("en", "es", "zh-TW", "fil", "no"),
        private val reply: (ITranslationCallback) -> Unit = { it.onTranslationResult(ID, "你好", "en") },
    ) : ITranslationService.Stub() {
        var submission: List<String?>? = null
            private set
        val cancelled = CompletableDeferred<String>()

        override fun getProtocolVersion(): Int = protocol

        override fun isModelInstalled(): Boolean = installed

        override fun getSupportedLanguages(): Array<String> = languages

        /** Record the arguments and run the test callback before returning the ID. */
        override fun translate(
            text: String?,
            fromLanguage: String?,
            toLanguage: String?,
            callback: ITranslationCallback?,
        ): String {
            submission = listOf(text, fromLanguage, toLanguage)
            reply(checkNotNull(callback))
            return ID
        }

        /** Record the ID independently for the cancellation assertions. */
        override fun cancel(requestId: String): Boolean = cancelled.complete(requestId)
    }

    private companion object {
        const val ID = "active"
    }
}
