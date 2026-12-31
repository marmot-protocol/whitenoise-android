package dev.ipf.whitenoise.android.translation

import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.runShellCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit Pixel qualification for the publisher-signed app with either zero models or an offline model. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class PerfectTranslatorOfflineDeviceTest {
    /** Qualify the recovery path before downloading a model into the signed app. */
    @Test
    fun signedProviderWithoutModelKeepsTheOriginalAndBlocksComposerSend() = qualifyProvider(offline = false)

    /** Exercise offline manual, automatic and composer translation with the downloaded model. */
    @Test
    fun signedProviderTranslatesManualAutomaticAndComposerTextOffline() = qualifyProvider(offline = true)

    /** Use the selected installed provider and restore the original app choice after the test. */
    private fun qualifyProvider(offline: Boolean) =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
            val preferences = TranslationPreferences(context)
            val previous = preferences.provider()
            assertTrue(
                "Requires the publisher-signed Perfect Offline Translator in the fixture user",
                hasVerifiedOfflineTranslatorPackage(context, TranslationProvider.PERFECT_OFFLINE_TRANSLATOR),
            )
            if (offline) {
                assertEquals("1", instrumentation.runShellCommand("settings get global airplane_mode_on").trim())
                assertNull(connectivity.activeNetwork)
            }
            withContext(Dispatchers.Main) {
                preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
                val incoming = ConversationTranslationSession(this, { selectedTranslationEngine(context) }, { true })
                val composer =
                    ComposerTranslationState(
                        scope = this,
                        engine = { selectedTranslationEngine(context) },
                        ownerCurrent = { true },
                        initialTarget = "fr",
                        onTargetSaved = {},
                        noticeAccepted = { true },
                        onNoticeAccepted = {},
                    )
                val message = TranslationSource("one", "Hello, how are you today?", "es", "first")
                val draft = "Good morning. Thank you very much."
                try {
                    incoming.request(message)
                    waitFor { incoming.failure != null || message in incoming.renditions }
                    composer.toggle()
                    composer.update(draft)
                    waitFor { composer.failure != null || composer.outgoingFor(draft) != null }
                    if (!offline) {
                        assertEquals(TranslationFailure.MODEL_MISSING, incoming.failure)
                        assertTrue(incoming.renditions.isEmpty())
                        assertEquals(TranslationFailure.MODEL_MISSING, composer.failure)
                        assertNull(composer.outgoingFor(draft))
                    } else {
                        assertOfflineTranslations(incoming, composer, message, draft)
                        assertNull(connectivity.activeNetwork)
                    }
                } finally {
                    composer.close()
                    incoming.clear()
                    preferences.selectProvider(previous)
                }
            }
        }

    /** Check words from two target languages and exercise the same session's automatic path. */
    private suspend fun assertOfflineTranslations(
        incoming: ConversationTranslationSession,
        composer: ComposerTranslationState,
        message: TranslationSource,
        draft: String,
    ) {
        assertNull(incoming.failure)
        val rendered = incoming.renditions.getValue(message).text
        assertNotEquals(message.text, rendered)
        assertTrue(rendered, "hola" in rendered.lowercase() || "cómo" in rendered.lowercase())
        assertNull(composer.failure)
        val outgoing = checkNotNull(composer.outgoingFor(draft))
        assertNotEquals(draft, outgoing)
        assertTrue(outgoing, "bonjour" in outgoing.lowercase() || "merci" in outgoing.lowercase())
        val automatic = TranslationSource("two", "See you tomorrow!", "es", "second")
        incoming.requestAutomatic(listOf(automatic))
        waitFor { incoming.failure != null || automatic in incoming.renditions }
        assertNull(incoming.failure)
        val automaticText = incoming.renditions.getValue(automatic).text
        assertNotEquals(automatic.text, automaticText)
        assertTrue(automaticText, "mañana" in automaticText.lowercase())
    }

    /** Wait for either a rendition or a typed failure while the main dispatcher remains available. */
    private suspend fun waitFor(predicate: () -> Boolean) {
        withTimeout(160_000L) {
            while (!predicate()) delay(100L)
        }
    }
}
