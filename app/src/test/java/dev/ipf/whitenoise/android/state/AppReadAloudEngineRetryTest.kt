package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.CountingVoiceTextToSpeech
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsFactory
import dev.ipf.whitenoise.android.state.AppReadAloudLanguageRecheckTest.RecheckHost
import dev.ipf.whitenoise.android.state.AppReadAloudLanguageRecheckTest.SwitchableCatalog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * A search for a speech engine that failed runs again when the person asks for speech. Automatic reads keep the failed
 * answer. A language recheck that is still due is separate: it searches again for any start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppReadAloudEngineRetryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val host = RecheckHost()
    private val catalog = SwitchableCatalog(ENGINE)
    private val previousLocale = Locale.getDefault()
    private val connections = AtomicInteger()

    /** How many of the first connections report an initialization error. */
    private var failures = 1

    /** When set, holds the first connection open until a test answers it. */
    private var heldConnection: CompletableDeferred<TextToSpeech.OnInitListener>? = null
    private val readAloud = AppReadAloud(context, host, ttsEngineResolver = countingResolver())

    /** Reads in English. The engine speaks French only, so no start waits on the privacy question. */
    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
    }

    /** Restores the device language and releases the connection a test left attached. */
    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
        readAloud.ttsController.detachEngine()
        readAloud.attachedTtsHandle?.release()
        host.close()
    }

    /** The first search fails, for example because the engine was still starting, and the next tap finds it. */
    @Test
    fun tapAfterAFailedFirstSearchFindsTheEngine() =
        runBlocking {
            install(ENGINE)
            tap()
            assertNull(readAloud.attachedTtsHandle)
            tap()
            assertNotNull("a new tap must search again", readAloud.attachedTtsHandle)
            assertEquals(2, connections.get())
        }

    /** The chosen engine answers the second tap when it failed the first one. */
    @Test
    fun tapAfterTheSavedEngineFailedConnectsIt() =
        runBlocking {
            install(ENGINE)
            readAloud.ttsEnginePreferences.setSelectedEngine(ENGINE)
            tap()
            assertNull(readAloud.attachedTtsHandle)
            tap()
            assertEquals("a new tap must search again", ENGINE, readAloud.attachedTtsHandle?.enginePackage)
            assertEquals(2, connections.get())
        }

    /** An installed engine that did not answer is not the same as no engine, so Speak stays on messages. */
    @Test
    fun failedSearchStillOffersAnInstalledEngine() =
        runBlocking {
            install(ENGINE)
            tap()
            assertNull(readAloud.attachedTtsHandle)
            assertTrue("Speak must stay offered for a later try", readAloud.ttsCanOfferPlayback)
            assertEquals(ENGINE, readAloud.resolvedTtsEnginePackage())
        }

    /** With no engine installed Speak is hidden, and a tap that was already on its way still finds a new engine. */
    @Test
    fun searchWithoutAnInstalledEngineHidesSpeakUntilOneIsFound() =
        runBlocking {
            tap()
            assertFalse(readAloud.ttsCanOfferPlayback)
            install(ENGINE)
            tap()
            assertTrue("a new tap must find the installed engine", readAloud.ttsCanOfferPlayback)
            assertNotNull(readAloud.attachedTtsHandle)
        }

    /** Automatic reads ask through the ordinary check, which leaves a failed search alone. */
    @Test
    fun arrivingMessagesDoNotSearchAgain() =
        runBlocking {
            install(ENGINE)
            repeat(3) { withTimeout(HANG_GUARD_MS) { readAloud.confirmTtsPlaybackTrust(Locale.US) { true } } }
            assertNull(readAloud.attachedTtsHandle)
            assertEquals(1, connections.get())
        }

    /** Two engines without a default wait for the person's choice, which no further search can replace. */
    @Test
    fun tapWhileAnEngineChoiceIsDueDoesNotSearchAgain() =
        runBlocking {
            failures = 0
            install(ENGINE, OTHER_ENGINE)
            catalog.defaultPackage = "test.removed.engine"
            tap()
            tap()
            assertNull(readAloud.attachedTtsHandle)
            assertEquals(1, connections.get())
        }

    /** A second tap that waited for the first one's search takes its answer instead of starting the engine again. */
    @Test
    fun secondTapDuringAFailingSearchSharesItsAnswer() =
        runBlocking {
            install(ENGINE)
            val held = CompletableDeferred<TextToSpeech.OnInitListener>()
            heldConnection = held
            val first = async(start = CoroutineStart.UNDISPATCHED) { tap() }
            val second = async(start = CoroutineStart.UNDISPATCHED) { tap() }
            withTimeout(HANG_GUARD_MS) { held.await() }.onInit(TextToSpeech.ERROR)
            first.await()
            second.await()
            assertNull(readAloud.attachedTtsHandle)
            assertEquals(1, connections.get())
        }

    /** A tap whose message, chat or account is gone starts no engine. */
    @Test
    fun retiredTapDoesNotSearch() =
        runBlocking {
            install(ENGINE)
            tap()
            withTimeout(HANG_GUARD_MS) { readAloud.confirmTappedTtsPlayback(Locale.US) { false } }
            assertEquals(1, connections.get())
        }

    /** Asks for speech the way a tap on a message does. */
    private suspend fun tap() {
        withTimeout(HANG_GUARD_MS) { readAloud.confirmTappedTtsPlayback(Locale.US) { true } }
    }

    /** Installs [engines], the first as Android's default. */
    private fun install(vararg engines: String) {
        catalog.packages = engines.toList()
        catalog.defaultPackage = engines.first()
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            engines.map(::speechService),
        )
        Settings.Secure.putString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH, engines.first())
    }

    /** One installed speech engine as the package manager lists it. */
    private fun speechService(engine: String) =
        ResolveInfo().apply {
            serviceInfo =
                ServiceInfo().apply {
                    packageName = engine
                    name = "$engine.Service"
                    applicationInfo = ApplicationInfo().apply { packageName = engine }
                }
        }

    /** The real resolver over connections this test counts, of which the first [failures] cannot start. */
    private fun countingResolver() =
        TtsEngineResolver(
            context,
            ttsFactory =
                TtsFactory { _, listener, _ ->
                    val failed = connections.incrementAndGet() <= failures
                    CountingVoiceTextToSpeech(Voice("French", Locale.FRANCE, 300, 100, false, emptySet())).also {
                        val held = heldConnection
                        if (held == null) {
                            listener.onInit(if (failed) TextToSpeech.ERROR else TextToSpeech.SUCCESS)
                        } else {
                            held.complete(listener)
                        }
                    }
                },
            engineCatalog = catalog,
            bindableEngines = { catalog.packages.toSet() },
        )

    private companion object {
        const val ENGINE = "test.vendor.reader"
        const val OTHER_ENGINE = "test.other.reader"

        /** Only bounds a hang; no test waits for it. */
        const val HANG_GUARD_MS = 20_000L
    }
}
