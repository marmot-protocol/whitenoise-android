package dev.ipf.whitenoise.android.translation

import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.runShellCommand
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Sends real mention-bearing text through the installed Offline Translator (EN to ES and DE must be
 * downloaded) and requires every protected span to come back byte for byte. Raw engine output is
 * reported through instrumentation status so a placeholder the engine rewrites is visible. A device
 * without the translator, such as the CI emulator, skips the real translation.
 */
@RunWith(AndroidJUnit4::class)
class MentionTranslationDeviceTest {
    private companion object {
        // A custom status code, so the runner never mistakes a report for a test result (0 is success).
        const val REPORT_STATUS = 7
        const val UIDS_PER_ANDROID_USER = 100_000
    }

    private val npub = "npub1" + "qyxz8vrw9kefm4h3tc2s0pa6jdgnl5u7e".padEnd(58, 'q').take(58)
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private class Recording(
        private val inner: TranslationEngine,
        val calls: MutableList<Pair<String, String>>,
    ) : TranslationEngine by inner {
        override suspend fun translate(
            text: String,
            source: String,
            target: String,
        ): String = inner.translate(text, source, target).also { calls += text to it }
    }

    private val spanPattern =
        Regex(
            "(?:@|nostr:)$npub|https://example\\.com/a\\?b=1|`git status`|:party_blob:",
        )

    private fun report(
        key: String,
        value: String,
    ) = InstrumentationRegistry
        .getInstrumentation()
        .sendStatus(REPORT_STATUS, Bundle().apply { putString("mention.$key", value) })

    private val noEngine =
        object : TranslationEngine {
            override val identity = TranslationEngineIdentity("none", "none", 0L)
            override val trust = TranslationTrust.LOCAL

            /** Fails on any call, because a mention alone must never reach an engine. */
            override suspend fun translate(
                text: String,
                source: String,
                target: String,
            ): String = throw AssertionError("a mention alone reached the engine")
        }

    /**
     * Checks installation for the instrumentation user through the shell, outside app package visibility.
     * The literal package name keeps the check independent of the app's discovery constant.
     */
    private fun translatorInstalledForTestUser(): Boolean {
        val userId = Process.myUid() / UIDS_PER_ANDROID_USER
        return InstrumentationRegistry
            .getInstrumentation()
            .runShellCommand("pm path --user $userId dev.davidv.translator")
            .startsWith("package:")
    }

    /** Translates [text] through the privacy gate with [engine], reporting each engine call and the final output. */
    private fun run(
        text: String,
        target: String,
        engine: TranslationEngine,
    ): String {
        val calls = mutableListOf<Pair<String, String>>()
        val out =
            runBlocking {
                translateWithPrivacyGate(Recording(engine, calls), text, "en", target)
            }
        calls.forEachIndexed { i, (sent, got) ->
            report("$target.${text.hashCode()}.call$i", "sent=[$sent] got=[$got]")
        }
        report("$target.${text.hashCode()}.final", out)
        return out
    }

    /** Every protected span survives a real EN to ES and DE translation, in order, on a device with the translator. */
    @Test
    fun mentionsLinksCodeAndShortcodesSurviveRealTranslation() {
        assumeTrue("Requires the Offline Translator with EN to ES and DE downloaded", translatorInstalledForTestUser())
        val preferences = TranslationPreferences(context)
        val previousProvider = preferences.provider()
        try {
            preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
            val legacy = OfflineTranslatorClient(context)
            assertEquals("dev.davidv.translator", legacy.identity.packageName)
            assertProtectedSpansSurvive(legacy)
        } finally {
            preferences.selectProvider(previousProvider)
        }
    }

    private fun assertProtectedSpansSurvive(engine: TranslationEngine) {
        val cases =
            listOf(
                "Hello @$npub, how are you today?",
                "Thanks nostr:$npub for the help yesterday, see https://example.com/a?b=1 for details.",
                "Please ask @$npub and @$npub about `git status` before lunch :party_blob: ok?",
            )
        for (target in listOf("es", "de")) {
            for (text in cases) {
                val out = run(text, target, engine)
                val protectedSpans = spanPattern.findAll(text).map { it.value }.toList()
                var cursor = 0
                for (span in protectedSpans) {
                    val at = out.indexOf(span, cursor)
                    assertTrue("$target: '$span' lost or reordered in '$out'", at >= 0)
                    cursor = at + span.length
                }
                assertTrue("$target: nothing was translated: '$out'", out != text)
            }
        }
    }

    /** A message that is only a mention comes back unchanged without calling any engine. */
    @Test
    fun aMentionAloneNeedsNoEngine() {
        assertEquals("@$npub", run("@$npub", "es", noEngine))
    }
}
