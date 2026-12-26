package dev.ipf.whitenoise.android.state

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.CountingVoiceTextToSpeech
import dev.ipf.whitenoise.android.audio.tts.TtsEngineCatalog
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsFactory
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryPager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    private val host = RecheckHost()
    private val catalog = SwitchableCatalog(ENGINE)
    private val previousLocale = Locale.getDefault()
    private lateinit var readAloud: AppReadAloud

    /** Reads in English until a test changes the device language. */
    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
    }

    /** Restores the device language and releases whichever connection a test left attached. */
    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
        if (::readAloud.isInitialized) {
            readAloud.ttsController.detachEngine()
            readAloud.attachedTtsHandle?.release()
        }
        host.close()
    }

    /** A device language change rechecks the engine at the next start, so its voice check follows the new language. */
    @Test
    fun deviceLanguageChangeRechecksTheEngine() =
        runBlocking {
            val first = frenchOnly()
            val second = frenchOnly()
            readAloud = readAloudOver(first, second)
            assertTrue(confirmIn(Locale.US))
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.US))
            // Without a recheck the German start would wait on a consent prompt, so a deadline fails it instead.
            Locale.setDefault(Locale.GERMANY)
            assertTrue(confirmIn(Locale.GERMANY))
            assertSame(second, readAloud.attachedTtsHandle?.textToSpeech)
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.GERMANY))
            assertFalse(readAloud.ttsLacksVoiceFor(Locale.US))
        }

    /**
     * A language recheck that cannot connect keeps the working engine and stops that start without a prompt, and the
     * next start rechecks and recovers.
     */
    @Test
    fun failedLanguageRecheckKeepsTheEngineAndRetries() =
        runBlocking {
            val first = frenchOnly()
            val broken = frenchOnly()
            val recovered = frenchOnly()
            readAloud = readAloudOver(first, broken, recovered, failing = broken)
            assertTrue(confirmIn(Locale.US))
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.US))
            // The first start after the change rechecks, and that connection fails to initialize.
            Locale.setDefault(Locale.GERMANY)
            assertFalse(confirmIn(Locale.GERMANY))
            assertSame(first, readAloud.attachedTtsHandle?.textToSpeech)
            assertTrue("the recheck is still due", readAloud.ttsLacksVoiceFor(Locale.US))
            assertTrue(confirmIn(Locale.GERMANY))
            assertSame(recovered, readAloud.attachedTtsHandle?.textToSpeech)
            assertTrue(readAloud.ttsLacksVoiceFor(Locale.GERMANY))
        }

    /** A failed recheck does not keep an engine that Android may no longer reach, and the next start recovers. */
    @Test
    fun failedLanguageRecheckDropsAnEngineFromAChangedRoute() =
        runBlocking {
            val first = frenchOnly()
            val broken = frenchOnly()
            val recovered = frenchOnly()
            readAloud = readAloudOver(first, broken, recovered, failing = broken)
            assertTrue(confirmIn(Locale.US))
            catalog.packages = listOf(ENGINE, LOCAL_ENGINE)
            Locale.setDefault(Locale.GERMANY)
            confirmIn(Locale.GERMANY)
            assertNull(readAloud.attachedTtsHandle)
            assertTrue(confirmIn(Locale.GERMANY))
            assertSame(recovered, readAloud.attachedTtsHandle?.textToSpeech)
        }

    /**
     * A language recheck attaches the new system default, which still needs consent before speech.
     */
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

    /** Asks consent for a start in [locale], failing rather than waiting if a prompt opens. */
    private suspend fun confirmIn(locale: Locale): Boolean {
        val start = readAloud
        return withTimeout(START_DEADLINE_MS) { start.confirmTtsPlaybackTrust(locale) { true } }
    }

    /** An engine connection whose voice catalogue holds a French voice only. */
    private fun frenchOnly() = CountingVoiceTextToSpeech(Voice("French", Locale.FRANCE, 300, 100, false, emptySet()))

    /**
     * Builds the read-aloud owner over the real resolver, handing out [connections] in order. A [failing] connection
     * reports an error, which the resolver answers exactly like an expired deadline. No connection races a short
     * deadline, so a slow test machine cannot fail one that works.
     */
    private fun readAloudOver(
        vararg connections: TextToSpeech,
        failing: TextToSpeech? = null,
    ): AppReadAloud {
        val next = ArrayDeque(connections.toList())
        val resolver =
            TtsEngineResolver(
                context,
                ttsFactory =
                    TtsFactory { _, listener, _ ->
                        next.removeFirst().also {
                            listener.onInit(if (it === failing) TextToSpeech.ERROR else TextToSpeech.SUCCESS)
                        }
                    },
                engineCatalog = catalog,
                bindableEngines = { catalog.packages.toSet() },
            )
        return AppReadAloud(context, host, ttsEngineResolver = resolver)
    }

    /** An engine catalogue whose installed packages and Android default a test can change between discoveries. */
    internal class SwitchableCatalog(
        var defaultPackage: String,
    ) : TtsEngineCatalog {
        var packages = listOf(defaultPackage)

        /** Lists [packages]. */
        override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> =
            packages.map { packageName ->
                TextToSpeech.EngineInfo().apply {
                    name = packageName
                    label = packageName
                }
            }

        /** Android's default is [defaultPackage]. */
        override fun defaultEnginePackage(tts: TextToSpeech): String = defaultPackage

        /** The connection reaches the requested package, or Android's default. */
        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String = requestedPackage ?: defaultPackage
    }

    /** A signed-in account with no conversation history or auto-read, enough for discovery and consent. */
    internal class RecheckHost : AppReadAloudHost {
        private val scopes = mutableListOf<CoroutineScope>()

        override var activeAccountRef: String? = "account-a"
        override val accountSwitchHandoff = AccountSwitchLocalSnapshotHandoff()
        override val mutationsScope = mainScope()
        override val appLockScreenVisible = false

        /** A main-thread scope this host cancels on close. */
        override fun createHistoryScope(): CoroutineScope = mainScope()

        /** These tests never start auto-read. */
        override fun createAutoReadContinuation(): TtsAutoReadContinuation = error("auto-read is out of scope")

        /** No conversation history is paged. */
        override fun historyPager(
            accountRef: String?,
            groupIdHex: String,
        ): TtsHistoryPager? = null

        /** These tests never read a chat aloud on open. */
        override fun conversationAutoReadFor(
            accountRef: String,
            groupIdHex: String,
        ) = false

        /** Cancels every scope this host created. */
        fun close() = scopes.forEach { it.cancel() }

        /** Creates a main-thread scope and records it for [close]. */
        private fun mainScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also(scopes::add)
    }

    private companion object {
        const val ENGINE = "test.vendor.reader"
        const val LOCAL_ENGINE = "com.reecedunn.espeak"
        const val START_DEADLINE_MS = 5_000L
    }
}
