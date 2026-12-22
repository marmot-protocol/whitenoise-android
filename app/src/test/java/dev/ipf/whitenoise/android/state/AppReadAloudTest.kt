package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.AttachmentSpeechDestination
import dev.ipf.whitenoise.android.audio.AttachmentSpeechOwner
import dev.ipf.whitenoise.android.audio.tts.CountingVoiceTextToSpeech
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsEngineCatalog
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsFactory
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceResolution
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Pins speech-account ownership and auto-read teardown at the read-aloud owner, without a full AppState. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppReadAloudTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val host = TestHost()
    private lateinit var readAloud: AppReadAloud

    @Before
    fun setUp() {
        context
            .getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        readAloud = AppReadAloud(context, host)
        host.readAloud = readAloud
        readAloud.ttsController.attachEngine(FakeSessionEngine())
    }

    @After
    fun tearDown() {
        readAloud.ttsController.stop()
        host.close()
    }

    /** Concurrent first demand shares the initial resolution and keeps the same live handle. */
    @Test
    fun firstDemandDiscoversOnce() =
        runBlocking {
            val playback = CountingVoiceTextToSpeech(Voice("Offline", Locale.US, 300, 100, false, emptySet()))
            readAloud = AppReadAloud(context, host, ttsEngineResolver = speechResolver(playback))
            host.readAloud = readAloud
            assertFalse(readAloud.ttsDiscoveryComplete)
            try {
                val first = async { readAloud.refreshTtsAvailability(onlyIfUnresolved = true) }
                val second = async { readAloud.refreshTtsAvailability(onlyIfUnresolved = true) }
                first.await()
                second.await()
                assertTrue(readAloud.ttsDiscoveryComplete)
                assertSame(playback, readAloud.attachedTtsHandle?.textToSpeech)
            } finally {
                readAloud.ttsController.detachEngine()
                readAloud.attachedTtsHandle?.release()
            }
        }

    /** The first Listen connects only to the saved engine, and settings still see every engine and the default. */
    @Test
    fun savedEngineIsTheOnlyOneStarted() =
        withInstalledEngines(DEFAULT_ENGINE, SAVED_ENGINE) { requested ->
            readAloud.ttsEnginePreferences.setSelectedEngine(SAVED_ENGINE)
            readAloud.refreshTtsAvailability(onlyIfUnresolved = true)

            assertEquals(listOf<String?>(SAVED_ENGINE), requested)
            assertEquals(SAVED_ENGINE, readAloud.attachedTtsHandle?.enginePackage)
            val choice = readAloud.ttsEngineChoice()
            assertEquals(listOf(DEFAULT_ENGINE, SAVED_ENGINE), choice.engines.map { it.packageName })
            assertEquals(DEFAULT_ENGINE, choice.defaultPackage)
        }

    /** A default engine that cannot start does not stop the saved one. */
    @Test
    fun savedEngineWorksWhenTheDefaultFails() =
        withInstalledEngines(DEFAULT_ENGINE, SAVED_ENGINE, failing = DEFAULT_ENGINE) { requested ->
            readAloud.ttsEnginePreferences.setSelectedEngine(SAVED_ENGINE)
            readAloud.refreshTtsAvailability()

            assertEquals(listOf<String?>(SAVED_ENGINE), requested)
            assertEquals(SAVED_ENGINE, readAloud.attachedTtsHandle?.enginePackage)
        }

    /** A saved engine that fails is not replaced by another one, and the user can still choose from every engine. */
    @Test
    fun failedSavedEngineIsNotReplacedAndLeavesTheChoice() =
        withInstalledEngines(DEFAULT_ENGINE, SAVED_ENGINE, failing = SAVED_ENGINE) { requested ->
            readAloud.ttsEnginePreferences.setSelectedEngine(SAVED_ENGINE)
            readAloud.refreshTtsAvailability()

            assertEquals(listOf<String?>(SAVED_ENGINE), requested)
            assertNull(readAloud.attachedTtsHandle)
            assertTrue(readAloud.ttsCanOfferPlayback)
            val choice = readAloud.ttsEngineChoice()
            assertEquals(listOf(DEFAULT_ENGINE, SAVED_ENGINE), choice.engines.map { it.packageName })
            assertEquals(DEFAULT_ENGINE, choice.defaultPackage)
        }

    /** An engine Android reports in place of the saved one is not used, and the user can still choose. */
    @Test
    fun reportedSubstituteIsNotUsedForTheSavedEngine() =
        withInstalledEngines(DEFAULT_ENGINE, SAVED_ENGINE, reached = DEFAULT_ENGINE) { requested ->
            readAloud.ttsEnginePreferences.setSelectedEngine(SAVED_ENGINE)
            readAloud.refreshTtsAvailability()

            assertEquals(listOf<String?>(SAVED_ENGINE), requested)
            assertNull(readAloud.attachedTtsHandle)
            assertTrue(readAloud.ttsCanOfferPlayback)
        }

    /**
     * When Android cannot bind the saved engine it may connect its default instead, and its public API does not say
     * so. The connection then goes by the saved engine's name, but it stays unverified and vouches for no other one.
     */
    @Test
    fun unreportedSubstituteLeavesTheSavedEngineUnverified() =
        withInstalledEngines(DEFAULT_ENGINE, SAVED_ENGINE) {
            readAloud.ttsEnginePreferences.setSelectedEngine(SAVED_ENGINE)
            readAloud.refreshTtsAvailability()

            val handle = requireNotNull(readAloud.attachedTtsHandle)
            assertEquals(SAVED_ENGINE, handle.enginePackage)
            assertFalse(handle.connectedPackageVerified)
            assertNull(handle.voiceCatalogue)
        }

    /** Without a saved engine, or after it was uninstalled, Android's default engine is used. */
    @Test
    fun missingSavedEngineFallsBackToTheDefault() =
        withInstalledEngines(DEFAULT_ENGINE) { requested ->
            readAloud.refreshTtsAvailability()
            readAloud.ttsEnginePreferences.setSelectedEngine(SAVED_ENGINE)
            readAloud.refreshTtsAvailability()

            assertEquals(listOf<String?>(null, null), requested)
            assertEquals(DEFAULT_ENGINE, readAloud.attachedTtsHandle?.enginePackage)
        }

    /**
     * Runs [test] with [engines] installed, the first being Android's default. It receives the package each opened
     * connection asked for, null meaning Android's default. The [failing] engine reports an initialization error.
     * Every connection reports that it [reached] that engine, or as on Android, does not say.
     */
    private fun withInstalledEngines(
        vararg engines: String,
        failing: String? = null,
        reached: String? = null,
        test: suspend (List<String?>) -> Unit,
    ) = runBlocking {
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            engines.map(::installedSpeechService),
        )
        Settings.Secure.putString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH, engines.first())
        val requested = mutableListOf<String?>()
        val factory =
            TtsFactory { _, listener, engine ->
                requested += engine
                val failed = (engine ?: engines.first()) == failing
                CountingVoiceTextToSpeech(Voice("Offline", Locale.US, 300, 100, false, emptySet()))
                    .also { listener.onInit(if (failed) TextToSpeech.ERROR else TextToSpeech.SUCCESS) }
            }
        val resolver = TtsEngineResolver(context, factory, installedEngineCatalog(*engines, reached = reached))
        readAloud = AppReadAloud(context, host, ttsEngineResolver = resolver)
        host.readAloud = readAloud
        try {
            test(requested)
        } finally {
            readAloud.ttsController.detachEngine()
            readAloud.attachedTtsHandle?.release()
        }
    }

    /** One installed speech engine service as the package manager lists it. */
    private fun installedSpeechService(engine: String) =
        ResolveInfo().apply {
            serviceInfo =
                ServiceInfo().apply {
                    packageName = engine
                    name = "$engine.Service"
                    applicationInfo = ApplicationInfo().apply { packageName = engine }
                }
        }

    /** What a connection that [reached] an engine reports about the installed [engines], Android's default first. */
    private fun installedEngineCatalog(
        vararg engines: String,
        reached: String?,
    ) =
        object : TtsEngineCatalog {
            /** Every installed engine. */
            override fun installedEngines(tts: TextToSpeech) =
                engines.map { engine ->
                    TextToSpeech.EngineInfo().apply {
                        name = engine
                        label = engine
                    }
                }

            /** Android's default engine. */
            override fun defaultEnginePackage(tts: TextToSpeech): String = engines.first()

            /** Android itself does not say which engine a connection reached. */
            override fun connectedEnginePackage(
                tts: TextToSpeech,
                requestedPackage: String?,
            ): String? = reached
        }

    /** Refresh keeps a live same-package adapter but replaces it once its catalogue call stalls. */
    @Test
    fun refreshReplacesTheStalledVoiceCatalogueWithoutSpeakingTheOldQueue() =
        runBlocking {
            val voice = Voice("Offline", Locale.US, 300, 100, false, emptySet())
            val held = CountDownLatch(1)
            val playback = CountingVoiceTextToSpeech(voice)
            val catalogue = CountingVoiceTextToSpeech(voice).apply { voicesGate = held }
            val duplicate = CountingVoiceTextToSpeech(voice)
            val replacement = CountingVoiceTextToSpeech(voice, expectedSpeaks = 1).apply { finishAtOnce = false }
            val newCatalogue = CountingVoiceTextToSpeech(voice)
            readAloud =
                AppReadAloud(
                    context,
                    host,
                    ttsEngineResolver = speechResolver(playback, catalogue, duplicate, replacement, newCatalogue),
                )
            host.readAloud = readAloud
            try {
                readAloud.refreshTtsAvailability()
                assertTrue(readAloud.ttsController.speak("Old first. Old second.", Locale.US))
                assertTrue(catalogue.voicesStarted.await(2, TimeUnit.SECONDS))
                ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
                readAloud.refreshTtsAvailability()
                assertSame(playback, readAloud.attachedTtsHandle?.textToSpeech)
                ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
                readAloud.refreshTtsAvailability()
                assertSame(replacement, readAloud.attachedTtsHandle?.textToSpeech)
                assertTrue(readAloud.ttsController.speak("Fresh.", Locale.US))
                assertTrue(replacement.allSpoken.await(2, TimeUnit.SECONDS))
                assertFalse("The old catalogue timed out before replacement speech", catalogue.voicesGateTimedOut)
                assertTrue(playback.spokenIds.isEmpty())
            } finally {
                held.countDown()
                readAloud.ttsController.detachEngine()
                readAloud.attachedTtsHandle?.release()
            }
        }

    /** Refresh recovers while an old start holds playback's language lookup, and that start never plays later. */
    @Test
    fun refreshReplacesTheStalledPlaybackLanguageChange() =
        runBlocking {
            val voice = Voice("Offline", Locale.US, 300, 100, false, emptySet())
            val held = CountDownLatch(1)
            val playback = CountingVoiceTextToSpeech(voice)
            val replacement = CountingVoiceTextToSpeech(voice, expectedSpeaks = 1).apply { finishAtOnce = false }
            val newCatalogue = CountingVoiceTextToSpeech(voice)
            readAloud =
                AppReadAloud(context, host, ttsEngineResolver = speechResolver(playback, replacement, newCatalogue))
            host.readAloud = readAloud
            val controller = readAloud.ttsController
            readAloud.refreshTtsAvailability()
            playback.voicesGate = held
            playback.voicesStarted = CountDownLatch(1)
            val old = async { controller.speakAsync(listOf(entry("Old.")), Locale.US) { true } }
            try {
                assertTrue(withContext(Dispatchers.IO) { playback.voicesStarted.await(2, TimeUnit.SECONDS) })
                ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
                readAloud.refreshTtsAvailability()
                assertSame(replacement, readAloud.attachedTtsHandle?.textToSpeech)
                assertTrue(controller.speak("Fresh.", Locale.US))
                assertTrue(replacement.allSpoken.await(2, TimeUnit.SECONDS))
                assertFalse("The old language lookup timed out before replacement speech", playback.voicesGateTimedOut)
                held.countDown()
                assertFalse(old.await())
                assertTrue(playback.spokenIds.isEmpty())
            } finally {
                held.countDown()
                controller.detachEngine()
                readAloud.attachedTtsHandle?.release()
            }
        }

    /** Refresh adopts a same-package candidate whose voice report differs, so no connection takes another's report. */
    @Test
    fun refreshAdoptsACandidateWithADifferentVoiceReport() =
        runBlocking {
            val device = Locale.getDefault()
            val withVoice = CountingVoiceTextToSpeech(Voice("Device", device, 300, 100, false, emptySet()))
            val withoutVoice = CountingVoiceTextToSpeech(Voice("French", Locale.FRANCE, 300, 100, false, emptySet()))
            val withVoiceAgain = CountingVoiceTextToSpeech(Voice("Device", device, 300, 100, false, emptySet()))
            readAloud =
                AppReadAloud(context, host, ttsEngineResolver = speechResolver(withVoice, withoutVoice, withVoiceAgain))
            host.readAloud = readAloud
            try {
                readAloud.refreshTtsAvailability()
                assertFalse(readAloud.ttsLacksVoiceFor(device))
                readAloud.refreshTtsAvailability()
                assertSame(withoutVoice, readAloud.attachedTtsHandle?.textToSpeech)
                assertTrue(readAloud.ttsLacksVoiceFor(device))
                readAloud.refreshTtsAvailability()
                assertSame(withVoiceAgain, readAloud.attachedTtsHandle?.textToSpeech)
                assertFalse(readAloud.ttsLacksVoiceFor(device))
            } finally {
                readAloud.ttsController.detachEngine()
                readAloud.attachedTtsHandle?.release()
            }
        }

    /** Supplies real resolver handoffs with controlled Android connections to one package. */
    private fun speechResolver(vararg connections: TextToSpeech): TtsEngineResolver {
        val next = ArrayDeque(connections.toList())
        val catalog =
            object : TtsEngineCatalog {
                override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> =
                    listOf(
                        TextToSpeech.EngineInfo().apply {
                            name = ENGINE
                            label = ENGINE
                        },
                    )

                override fun defaultEnginePackage(tts: TextToSpeech): String = ENGINE

                override fun connectedEnginePackage(
                    tts: TextToSpeech,
                    requestedPackage: String?,
                ): String = ENGINE
            }
        return TtsEngineResolver(
            context,
            ttsFactory =
                TtsFactory { _, listener, _ ->
                    next.removeFirst().also { listener.onInit(TextToSpeech.SUCCESS) }
                },
            engineCatalog = catalog,
            bindableEngines = { setOf(ENGINE) },
        )
    }

    @Test
    fun manualSpeechBelongsToTheAccountThatStartedIt() {
        assertTrue(readAloud.speakAloud(listOf(entry("Manual.")), Locale.US))
        assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
        assertNull(readAloud.ttsAutoReadSessionKey)
        assertTrue(readAloud.ownsCurrentAccountSpeech())
        assertEquals(0, host.continuationsCreated)
        host.activeAccountRef = ACCOUNT_B
        assertFalse(readAloud.ownsCurrentAccountSpeech())
        assertTrue(readAloud.ttsController.state.value is TtsState.Speaking)
    }

    @Test
    fun removingAnotherAccountKeepsSpeechAndRemovingTheOwnerStopsIt() {
        assertTrue(readAloud.speakAloud(listOf(entry("Private.")), Locale.US))
        val destination = attachmentDestination()
        readAloud.attachmentSpeechDestination.value = destination
        readAloud.stopTtsForRemovedAccount(ACCOUNT_B)
        assertTrue(readAloud.ttsController.state.value is TtsState.Speaking)
        assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
        assertEquals(destination, readAloud.attachmentSpeechDestination.value)
        readAloud.stopTtsForRemovedAccount(ACCOUNT_A)
        assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
        assertNull(readAloud.ttsSpeechAccountRef)
        assertNull(readAloud.attachmentSpeechDestination.value)
    }

    @Test
    fun speechWithoutARecordedOwnerStopsWhenAnyAccountIsRemoved() {
        assertTrue(readAloud.ttsController.speak(listOf(entry("Unowned.")), Locale.US))
        assertNull(readAloud.ttsSpeechAccountRef)
        readAloud.stopTtsForRemovedAccount(ACCOUNT_B)
        assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
    }

    @Test
    fun autoReadSessionIsScopedToItsAccountAndConversation() {
        assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry("Backlog.")), Locale.US))
        assertEquals("$ACCOUNT_A|$GROUP_A", readAloud.ttsAutoReadSessionKey)
        assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
        assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
        assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A.uppercase()))
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_B))
        assertEquals(1, host.continuationsCreated)
        val source = requireNotNull(readAloud.ttsHistorySession.conversationSource.value)
        assertEquals(ACCOUNT_A, source.accountRef)
        assertEquals(GROUP_A, source.groupIdHex)
        // Another account's view of the same group never owns the session.
        host.activeAccountRef = ACCOUNT_B
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_A))
    }

    @Test
    fun removingTheOwningAccountTearsDownTheAutoReadSession() {
        assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry("Backlog.")), Locale.US))
        readAloud.attachmentSpeechDestination.value = attachmentDestination()
        readAloud.stopTtsForRemovedAccount(ACCOUNT_A)
        assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
        assertNull(readAloud.ttsAutoReadSessionKey)
        assertNull(readAloud.ttsSpeechAccountRef)
        assertNull(readAloud.ttsHistorySession.conversationSource.value)
        assertNull(readAloud.attachmentSpeechDestination.value)
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_A))
    }

    @Test
    fun turningOffTheOwnedConversationEndsOnlyThatSession() {
        setChatAutoRead(GROUP_A, true)
        setChatAutoRead(GROUP_B, true)
        assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry("Backlog.")), Locale.US))
        val session = readAloud.ttsController.state.value.sessionId
        setChatAutoRead(GROUP_B, false)
        assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
        val playing = readAloud.ttsController.state.value
        assertTrue(playing is TtsState.Speaking)
        assertEquals(session, playing.sessionId)
        setChatAutoRead(GROUP_A, false)
        assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
        assertNull(readAloud.ttsAutoReadSessionKey)
        assertNull(readAloud.ttsSpeechAccountRef)
        assertNull(readAloud.ttsHistorySession.conversationSource.value)
    }

    @Test
    fun manualSpeechReplacesAnAutoReadSessionAndKeepsItsAccount() {
        assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry("Backlog.")), Locale.US))
        assertTrue(readAloud.speakAloud(listOf(entry("Manual.")), Locale.US))
        assertNull(readAloud.ttsAutoReadSessionKey)
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_A))
        assertNull(readAloud.ttsHistorySession.conversationSource.value)
        assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
    }

    /**
     * Turning off auto-read for the conversation a prepared start replaced, while that start applies its language,
     * leaves the new start running: the replaced conversation stopped owning the speech when the start claimed it.
     */
    @Test
    fun turningOffTheReplacedConversationLeavesAPreparedStartRunning() =
        runBlocking {
            val engine = FakeSessionEngine()
            readAloud.ttsController.attachEngine(engine)
            setChatAutoRead(GROUP_A, true)
            assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry("Backlog.")), Locale.US))
            val hold = engine.holdNextLanguageChange()
            val start =
                async(start = CoroutineStart.UNDISPATCHED) {
                    readAloud.speakAloudPrepared(listOf(entry("Manual.")), Locale.US)
                }
            assertTrue(hold.started.await(5, TimeUnit.SECONDS))
            setChatAutoRead(GROUP_A, false)
            hold.release.countDown()
            assertTrue(start.await())
            assertTrue(readAloud.ttsController.state.value is TtsState.Speaking)
            assertNull(readAloud.ttsAutoReadSessionKey)
            assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
        }

    /**
     * An engine replaced while its language change runs reports its voices after the replacement is published; that
     * late report leaves the replacement's voice state in place.
     */
    @Test
    fun replacedEngineCannotOverwriteTheVoiceState() =
        runBlocking {
            val changing = CountDownLatch(1)
            val finish = CountDownLatch(1)
            // Set when the old engine's language change outlived its gate, so its report was not late after all.
            val gateExpired = AtomicBoolean()
            val original =
                object : TextToSpeech(context, {}) {
                    override fun setLanguage(locale: Locale?): Int {
                        changing.countDown()
                        if (!finish.await(5, TimeUnit.SECONDS)) gateExpired.set(true)
                        return LANG_COUNTRY_AVAILABLE
                    }

                    override fun getVoices(): MutableSet<Voice> = mutableSetOf()
                }
            val replacement = TextToSpeech(context) {}
            val replacementVoices = TtsVoiceResolution("fr-FR", emptyList(), null, null)
            try {
                readAloud.publishTtsResolution(resolution(TtsEngineHandle(original, ENGINE, EngineTrust.Local)))
                val start =
                    async(Dispatchers.Default) {
                        readAloud.ttsController.speakAsync(listOf(entry("Private.")), Locale.US) { true }
                    }
                assertTrue(changing.await(5, TimeUnit.SECONDS))
                readAloud.publishTtsResolution(
                    resolution(TtsEngineHandle(replacement, ENGINE, EngineTrust.Local, replacementVoices)),
                )
                finish.countDown()
                assertFalse(start.await())
                assertFalse("the old engine must still be held when the replacement is published", gateExpired.get())
                assertEquals(replacementVoices, readAloud.ttsVoiceResolution)
            } finally {
                finish.countDown()
                readAloud.publishTtsResolution(null)
                original.shutdown()
                replacement.shutdown()
            }
        }

    @Test
    fun stopSpeakingRevokesEveryOwnershipCredential() {
        assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry("Backlog.")), Locale.US))
        readAloud.attachmentSpeechDestination.value = attachmentDestination()
        readAloud.stopSpeaking()
        assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
        assertNull(readAloud.ttsAutoReadSessionKey)
        assertNull(readAloud.ttsSpeechAccountRef)
        assertNull(readAloud.ttsHistorySession.conversationSource.value)
        assertNull(readAloud.attachmentSpeechDestination.value)
        assertFalse(readAloud.ownsCurrentAccountSpeech())
    }

    /** Publishing the attached handle again keeps the voice its engine resolved at runtime. */
    @Test
    fun republishingTheAttachedHandleKeepsItsRuntimeVoice() {
        val playback =
            CountingVoiceTextToSpeech(Voice("Offline", Locale.US, 300, 100, false, emptySet()), expectedSpeaks = 1)
        val discovered = TtsVoiceResolution("fr-FR", emptyList(), null, null)
        val handle = TtsEngineHandle(playback, ENGINE, EngineTrust.Local, discovered)
        try {
            readAloud.publishTtsResolution(resolution(handle))
            assertTrue(readAloud.ttsController.speak("Hello.", Locale.US))
            assertTrue(playback.allSpoken.await(2, TimeUnit.SECONDS))
            val runtime = readAloud.ttsVoiceResolution
            assertNotEquals(discovered, runtime)
            readAloud.publishTtsResolution(resolution(handle))
            assertEquals(runtime, readAloud.ttsVoiceResolution)
        } finally {
            readAloud.publishTtsResolution(null)
        }
    }

    /** Refresh updates displayed Settings voice choices even when keeping the healthy active handle. */
    @Test
    fun refreshUpdatesDisplayedVoicesWhileKeepingHealthyHandleAndPlayback() =
        runBlocking {
            val previousLocale = Locale.getDefault()
            Locale.setDefault(Locale.US)
            val initialVoice = Voice("Initial", Locale.US, 300, 100, false, emptySet())
            val addedVoice = Voice("Added", Locale.US, 400, 100, false, emptySet())
            val firstTts = CountingVoiceTextToSpeech(initialVoice).apply { finishAtOnce = false }
            val secondTts = CountingVoiceTextToSpeech(addedVoice)
            val refreshSecond = AtomicBoolean(false)
            val resolver =
                scriptedEngineResolver { pkg ->
                    when {
                        pkg != null -> CountingVoiceTextToSpeech(initialVoice)
                        refreshSecond.get() -> secondTts
                        else -> firstTts
                    }
                }
            readAloud = AppReadAloud(context, host, ttsEngineResolver = resolver)
            host.readAloud = readAloud
            var keptHandle: TtsEngineHandle? = null
            try {
                shadowOf(context.getSystemService(AudioManager::class.java))
                    .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                readAloud.refreshTtsAvailability()
                keptHandle = readAloud.attachedTtsHandle
                assertEquals(listOf("Initial"), readAloud.ttsVoiceResolution.options.map { it.label })

                val approval =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        readAloud.confirmTtsPlaybackTrust(Locale.US) { true }
                    }
                readAloud.ttsPlaybackTrust.pending?.respond(true)
                assertTrue(approval.await())
                assertTrue(readAloud.speakAloud(listOf(entry("Active utterance.")), Locale.US))
                val sessionBefore = readAloud.ttsController.state.value.sessionId
                val queuedBefore = readAloud.ttsController.queuedMessageIds()
                val stopsBefore = firstTts.events.count { it == "stop" }

                refreshSecond.set(true)
                readAloud.refreshTtsAvailability()
                assertSame("healthy handle must be preserved across refresh", keptHandle, readAloud.attachedTtsHandle)
                assertEquals(listOf("Added"), readAloud.ttsVoiceResolution.options.map { it.label })
                assertTrue(readAloud.ttsController.state.value is TtsState.Speaking)
                assertTrue("audio focus must remain held", readAloud.ttsController.listensForNoisyRoute)
                assertEquals(sessionBefore, readAloud.ttsController.state.value.sessionId)
                assertEquals(queuedBefore, readAloud.ttsController.queuedMessageIds())
                assertEquals(stopsBefore, firstTts.events.count { it == "stop" })
            } finally {
                readAloud.publishTtsResolution(null)
                keptHandle?.release()
                Locale.setDefault(previousLocale)
            }
        }

    private fun scriptedEngineResolver(nextTts: (String?) -> TextToSpeech): TtsEngineResolver =
        TtsEngineResolver(
            context,
            ttsFactory =
                TtsFactory { _, listener, pkg ->
                    nextTts(pkg).also { listener.onInit(TextToSpeech.SUCCESS) }
                },
            engineCatalog =
                object : TtsEngineCatalog {
                    override fun installedEngines(tts: TextToSpeech) =
                        listOf(
                            TextToSpeech.EngineInfo().apply {
                                name = ENGINE
                                label = "Engine"
                            },
                        )

                    override fun defaultEnginePackage(tts: TextToSpeech): String = ENGINE

                    override fun connectedEnginePackage(
                        tts: TextToSpeech,
                        requestedPackage: String?,
                    ): String = ENGINE
                },
            bindableEngines = { setOf(ENGINE) },
        )

    /** A discovery result whose only engine is [handle]. */
    private fun resolution(handle: TtsEngineHandle): TtsResolutionResult {
        val engine = handle.enginePackage
        return TtsResolutionResult(TextToSpeech.SUCCESS, emptyList(), engine, handle)
    }

    /** Stores chat [group]'s auto-read choice for account A and reports it, as a committed save does. */
    private fun setChatAutoRead(
        group: String,
        on: Boolean,
    ) {
        host.autoRead["$ACCOUNT_A|$group"] = on
        readAloud.onTtsAutoReadChanged()
    }

    private fun entry(text: String) = TtsSpeakableEntry("message-${text.hashCode()}", "Sender", text)

    private fun attachmentDestination() =
        AttachmentSpeechDestination(
            AttachmentSpeechOwner(ACCOUNT_A, GROUP_A, "message", attachmentIndex = 0),
            sessionId = readAloud.ttsController.state.value.sessionId,
        )

    private class TestHost : AppReadAloudHost {
        lateinit var readAloud: AppReadAloud
        var continuationsCreated = 0
        private val scopes = mutableListOf<CoroutineScope>()

        override var activeAccountRef: String? = ACCOUNT_A
        override val accountSwitchHandoff = AccountSwitchLocalSnapshotHandoff()
        override val mutationsScope = mainScope()
        override val appLockScreenVisible = false

        /** Auto-read choices by `account|group`; a chat without one reads aloud when [autoReadDefault] is on. */
        val autoRead = mutableMapOf<String, Boolean>()
        var autoReadDefault = false

        override fun conversationAutoReadFor(
            accountRef: String,
            groupIdHex: String,
        ) = autoRead["$accountRef|$groupIdHex"] ?: autoReadDefault

        override fun createHistoryScope(): CoroutineScope = mainScope()

        // The continuation's native subscription never runs: its scope has no scheduler driving it.
        override fun createAutoReadContinuation(): TtsAutoReadContinuation {
            continuationsCreated += 1
            return TtsAutoReadContinuation(
                IdleContinuationHost(readAloud.ttsController),
                CoroutineScope(StandardTestDispatcher()),
            )
        }

        override fun historyPager(
            accountRef: String?,
            groupIdHex: String,
        ): TtsHistoryPager? = null

        fun close() = scopes.forEach { it.cancel() }

        private fun mainScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also(scopes::add)
    }

    private class IdleContinuationHost(
        override val controller: TtsController,
    ) : TtsAutoReadContinuationHost {
        override val appendDeferred = false

        override fun owns(
            account: String,
            group: String,
            session: Long,
        ) = false

        override suspend fun awaitAppendReadiness() = Unit

        override suspend fun awaitTailAttachment() = Unit

        override fun allowsAppend() = false

        override suspend fun open(
            account: String,
            group: String,
        ): ConversationTimelineSubscriptionHandle = awaitCancellation()

        override suspend fun project(record: TimelineMessageRecordFfi): TtsSpeakableEntry? = null
    }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val GROUP_A = "group-a"
        const val GROUP_B = "group-b"
        const val ENGINE = "test.local.reader"
        const val DEFAULT_ENGINE = "engine.default"
        const val SAVED_ENGINE = "engine.saved"
    }
}
