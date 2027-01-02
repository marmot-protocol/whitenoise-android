package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TranslationPrivacyGateTest {
    @Test
    fun networkProviderGetsNoTextUntilExactIdentityIsAcknowledged() =
        runTest {
            val engine = CountingEngine(TranslationTrust.NETWORK_CAPABLE)
            for (consent in listOf(null, engine.identity.copy(version = 2))) {
                try {
                    translateWithPrivacyGate(engine, "private text", "", "de", consent)
                    fail("unacknowledged provider ran")
                } catch (failure: TranslationException) {
                    assertEquals(TranslationFailure.CONSENT_REQUIRED, failure.failure)
                }
            }
            assertEquals(0, engine.requests)
            assertEquals("translated", translateWithPrivacyGate(engine, "private text", "", "de", engine.identity))
            assertEquals(1, engine.requests)
        }

    @Test
    fun verifiedLocalAdapterDoesNotShowRemoteWarning() =
        runTest {
            val engine = CountingEngine(TranslationTrust.LOCAL)
            assertEquals("translated", translateWithPrivacyGate(engine, "text", "", "fr"))
            assertEquals(1, engine.requests)
        }

    @Test
    fun malformedLanguageAndOversizedRequestNeverReachProvider() =
        runTest {
            val engine = CountingEngine(TranslationTrust.LOCAL)
            for ((text, target) in listOf("text" to "", "text" to "../../secret", "x".repeat(16_385) to "en")) {
                try {
                    translateWithPrivacyGate(engine, text, "", target)
                    fail("invalid request ran")
                } catch (failure: TranslationException) {
                    assertEquals(TranslationFailure.INVALID_REQUEST, failure.failure)
                }
            }
            assertEquals(0, engine.requests)
        }

    /** Catalog codes, including Slovak and engine-only variant identifiers, reach the provider unchanged. */
    @Test
    fun catalogCodesIncludingSlovakAndVariantsReachTheProviderUnchanged() =
        runTest {
            val engine = CountingEngine(TranslationTrust.LOCAL)
            val pairs = listOf("en" to "sk", "sk" to "en", "" to "sk", "" to "zh_hant", "zh_hant" to "nb", "en" to "ka")
            for ((source, target) in pairs) translateWithPrivacyGate(engine, "text", source, target)
            assertEquals(pairs, engine.pairs)
        }

    /** Display tags, regional tags, unknown codes and into-English-only targets never reach the provider. */
    @Test
    fun codesOutsideTheEngineCatalogNeverReachTheProvider() =
        runTest {
            val engine = CountingEngine(TranslationTrust.LOCAL)
            val rejected = listOf("" to "zh-Hant", "" to "zh-TW", "" to "sk-SK", "" to "xx", "" to "nn", "eng" to "en")
            for ((source, target) in rejected) {
                try {
                    translateWithPrivacyGate(engine, "text", source, target)
                    fail("unsupported pair $source -> $target ran")
                } catch (failure: TranslationException) {
                    assertEquals(TranslationFailure.INVALID_REQUEST, failure.failure)
                }
            }
            assertEquals(0, engine.requests)
        }

    /** Nostr private keys never reach the underlying translation engine across the privacy gate. */
    @Test
    fun privateKeysNeverReachTranslationEngineThroughPrivacyGate() =
        runTest {
            val nsec = "nsec1" + "q".repeat(58)
            val ncryptsec = "ncryptsec1" + "q".repeat(152)
            val engine = CountingEngine(TranslationTrust.LOCAL)
            assertEquals(nsec, translateWithPrivacyGate(engine, nsec, "", "fr"))
            assertEquals("nostr:$ncryptsec", translateWithPrivacyGate(engine, "nostr:$ncryptsec", "", "fr"))
            assertEquals(0, engine.requests)

            val embedded = "Save $nsec and $ncryptsec safely"
            val result = translateWithPrivacyGate(engine, embedded, "", "fr")
            assertFalse(engine.texts.any { it.contains("nsec1", ignoreCase = true) })
            assertFalse(engine.texts.any { it.contains("ncryptsec1", ignoreCase = true) })
            assertEquals("translated $nsec translated $ncryptsec translated", result)
        }

    /** Protecting short code spans must not make an otherwise supported message exceed Perfect's input limit. */
    @Test
    fun fitsPerfectLimitBeforeProtectingInlineCode() =
        runTest {
            val prose = "x".repeat(7_890)
            val inlineCode = " `x` ".repeat(20)
            val original = prose + inlineCode
            val engine = CountingEngine(TranslationTrust.LOCAL, perfectIdentity) { it.uppercase() }

            assertEquals(7_990, original.length)
            assertTrue(protectTranslationSpans(original).masked.length > PERFECT_MAX_INPUT_CHARS)
            assertEquals(prose.uppercase() + inlineCode, translateWithPrivacyGate(engine, original, "", "fr"))
            assertEquals(listOf(prose), engine.texts)
        }

    /** When Perfect drops a marker, outgoing fragment calls must share the original request's budget. */
    @Test
    fun outgoingPerfectFallbackUsesTheOriginalDeadline() =
        runTest {
            val engine =
                CountingEngine(TranslationTrust.LOCAL, perfectIdentity) {
                    delay(90_000L)
                    "translated"
                }

            try {
                translateWithPrivacyGate(engine, "before `code` after", "", "fr")
                fail("fragment fallback outlasted the request deadline")
            } catch (failure: TranslationException) {
                assertEquals(TranslationFailure.REQUEST_DEADLINE, failure.failure)
            }
            assertEquals(2, engine.requests)
            assertTrue(testScheduler.currentTime in 149_000L..150_000L)
        }

    /** Unsupported input stays original. Loss of the target language still pauses automatic work. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unsupportedSourceDoesNotPauseOtherMessages() =
        runTest {
            val engine =
                CountingEngine(TranslationTrust.LOCAL, perfectIdentity) {
                    when (it) {
                        "unrecognized source" ->
                            throw TranslationException(TranslationFailure.UNSUPPORTED_MESSAGE_LANGUAGE)
                        "unavailable target" -> throw TranslationException(TranslationFailure.UNSUPPORTED_LANGUAGE)
                        else -> "translated"
                    }
                }
            val session = ConversationTranslationSession(this, { engine }, { true })
            val unrecognized = TranslationSource("one", "unrecognized source", "fr")
            val recognized = TranslationSource("two", "recognized source", "fr")
            val unavailable = TranslationSource("three", "unavailable target", "fr")
            val paused = TranslationSource("four", "paused source", "fr")

            session.requestAutomatic(listOf(unrecognized))
            runCurrent()
            assertNull(session.renditions[unrecognized])
            assertNull(session.failure)
            session.requestAutomatic(listOf(recognized))
            runCurrent()
            assertEquals("translated", session.renditions[recognized]?.text)

            session.requestAutomatic(listOf(unavailable))
            runCurrent()
            assertEquals(TranslationFailure.UNSUPPORTED_LANGUAGE, session.failure)
            session.requestAutomatic(listOf(paused))
            runCurrent()
            assertNull(session.renditions[paused])
            assertEquals(listOf(unrecognized.text, recognized.text, unavailable.text), engine.texts)
        }

    private val perfectIdentity = TranslationEngineIdentity(PERFECT_TRANSLATOR_PACKAGE, "verified", 171L)

    private class CountingEngine(
        override val trust: TranslationTrust,
        override val identity: TranslationEngineIdentity = TranslationEngineIdentity("provider", "verified", 1),
        private val translateText: suspend (String) -> String = { "translated" },
    ) : TranslationEngine {
        val pairs = mutableListOf<Pair<String, String>>()
        val texts = mutableListOf<String>()
        val requests get() = pairs.size

        /** Records the submitted text and language pair before returning the scripted rendition. */
        override suspend fun translate(
            text: String,
            source: String,
            target: String,
        ): String {
            pairs += source to target
            texts += text
            return translateText(text)
        }
    }
}
