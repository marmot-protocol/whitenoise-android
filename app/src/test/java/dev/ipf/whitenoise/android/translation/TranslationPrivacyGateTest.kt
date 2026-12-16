package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private class CountingEngine(
        override val trust: TranslationTrust,
    ) : TranslationEngine {
        override val identity = TranslationEngineIdentity("provider", "verified", 1)
        val pairs = mutableListOf<Pair<String, String>>()
        val texts = mutableListOf<String>()
        val requests get() = pairs.size

        /** Records the submitted text and language pair and returns a fixed rendition. */
        override suspend fun translate(
            text: String,
            source: String,
            target: String,
        ): String {
            pairs += source to target
            texts += text
            return "translated"
        }
    }
}
