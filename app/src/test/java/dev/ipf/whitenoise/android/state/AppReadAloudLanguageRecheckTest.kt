package dev.ipf.whitenoise.android.state

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.CountingVoiceTextToSpeech
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * After a device language change, the next start rechecks the engine's voices for the new language. A recheck that
 * fails to connect keeps the working engine and stops that start, and one that needs an engine choice publishes it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppReadAloudLanguageRecheckTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val host = TestReadAloudHost(allowAutoRead = false)
    private val catalog = SwitchableTtsEngineCatalog(ENGINE)
    private val previousLocale = Locale.getDefault()
    private lateinit var readAloud: AppReadAloud

    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
        if (::readAloud.isInitialized) {
            readAloud.ttsController.detachEngine()
            readAloud.attachedTtsHandle?.release()
        }
        host.close()
    }

    @Test
    fun deviceLanguageChangeRechecksTheEngine() =
        runBlocking {
            val first = frenchOnly()
            val second = frenchOnly()
            readAloud = readAloudOver(first, second)
            assertTrue(confirmIn(Locale.US))
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.US))
            Locale.setDefault(Locale.GERMANY)
            assertTrue(confirmIn(Locale.GERMANY))
            assertSame(second, readAloud.attachedTtsHandle?.textToSpeech)
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.GERMANY))
            assertFalse(readAloud.ttsLacksVoiceFor(Locale.US))
        }

    @Test
    fun timedOutLanguageRecheckKeepsTheEngineAndRetries() =
        runBlocking {
            val first = frenchOnly()
            val hung = frenchOnly()
            val recovered = frenchOnly()
            readAloud = readAloudOver(first, hung, recovered, silent = hung)
            assertTrue(confirmIn(Locale.US))
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.US))
            Locale.setDefault(Locale.GERMANY)
            assertFalse(confirmIn(Locale.GERMANY))
            assertSame(first, readAloud.attachedTtsHandle?.textToSpeech)
            assertTrue("the recheck is still due", readAloud.ttsLacksVoiceFor(Locale.US))
            assertTrue(confirmIn(Locale.GERMANY))
            assertSame(recovered, readAloud.attachedTtsHandle?.textToSpeech)
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.GERMANY))
        }

    @Test
    fun timedOutLanguageRecheckDropsAnEngineFromAChangedRoute() =
        runBlocking {
            val first = frenchOnly()
            val hung = frenchOnly()
            val recovered = frenchOnly()
            readAloud = readAloudOver(first, hung, recovered, silent = hung)
            assertTrue(confirmIn(Locale.US))
            catalog.packages = listOf(ENGINE, LOCAL_ENGINE)
            Locale.setDefault(Locale.GERMANY)
            confirmIn(Locale.GERMANY)
            assertNull(readAloud.attachedTtsHandle)
            assertTrue(confirmIn(Locale.GERMANY))
            assertSame(recovered, readAloud.attachedTtsHandle?.textToSpeech)
        }

    @Test
    fun languageRecheckAttachesNewDefaultWithoutConsent() =
        runBlocking {
            val local = frenchOnly()
            val vendor = frenchOnly()
            catalog.packages = listOf(LOCAL_ENGINE)
            catalog.defaultPackage = LOCAL_ENGINE
            readAloud = readAloudOver(local, vendor)
            readAloud.refreshTtsAvailability()
            assertSame(local, readAloud.attachedTtsHandle?.textToSpeech)
            catalog.packages = listOf(LOCAL_ENGINE, ENGINE)
            catalog.defaultPackage = ENGINE
            Locale.setDefault(Locale.GERMANY)
            readAloud.refreshTtsAvailability()
            assertEquals(listOf(LOCAL_ENGINE, ENGINE), readAloud.ttsResolution?.engines?.map { it.packageName })
            assertSame(vendor, readAloud.attachedTtsHandle?.textToSpeech)
            assertTrue(readAloud.ttsEngineNeedsAcknowledgment())
        }

    private suspend fun confirmIn(locale: Locale): Boolean {
        val owner = readAloud
        return withTimeout(START_DEADLINE_MS) { owner.confirmTtsPlaybackTrust(locale) { true } }
    }

    private fun frenchOnly() = CountingVoiceTextToSpeech(offlineVoice("French", Locale.FRANCE))

    private fun readAloudOver(
        vararg connections: TextToSpeech,
        silent: TextToSpeech? = null,
    ): AppReadAloud =
        AppReadAloud(
            context,
            host,
            ttsEngineResolver =
                context.sequenceTtsEngineResolver(
                    ENGINE,
                    *connections,
                    catalog = catalog,
                    silent = silent,
                    initTimeoutMs = SILENT_INIT_TIMEOUT_MS,
                ),
        )

    private companion object {
        const val ENGINE = "test.vendor.reader"
        const val LOCAL_ENGINE = "com.reecedunn.espeak"
        const val START_DEADLINE_MS = 5_000L
        const val SILENT_INIT_TIMEOUT_MS = 100L
    }
}
