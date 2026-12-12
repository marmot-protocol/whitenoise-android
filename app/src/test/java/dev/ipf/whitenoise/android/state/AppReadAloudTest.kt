package dev.ipf.whitenoise.android.state

import android.content.Context
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.AttachmentSpeechDestination
import dev.ipf.whitenoise.android.audio.AttachmentSpeechOwner
import dev.ipf.whitenoise.android.audio.tts.CountingVoiceTextToSpeech
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceResolution
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
    private val host = TestReadAloudHost(ACCOUNT_A)
    private lateinit var readAloud: AppReadAloud

    @Before
    fun setUp() {
        context.clearPrefs(TtsAutoReadPreferences.PREFERENCES_NAME)
        readAloud = AppReadAloud(context, host)
        host.readAloud = readAloud
        readAloud.ttsController.attachEngine(FakeSessionEngine())
    }

    @After
    fun tearDown() {
        readAloud.ttsController.stop()
        host.close()
    }

    private fun startManual(text: String = "Manual.") = assertTrue(readAloud.speakAloud(listOf(entry(text)), Locale.US))

    private fun startAuto(
        group: String = GROUP_A,
        text: String = "Backlog.",
    ) = assertTrue(readAloud.speakAloudAutoRead(group, listOf(entry(text)), Locale.US))

    /** Concurrent first demand shares the initial resolution and keeps the same live handle. */
    @Test
    fun firstDemandDiscoversOnce() =
        runBlocking {
            val playback = CountingVoiceTextToSpeech(offlineVoice())
            withResolver(speechResolver(playback)) {
                assertFalse(readAloud.ttsDiscoveryComplete)
                val first = async { readAloud.refreshTtsAvailability(onlyIfUnresolved = true) }
                val second = async { readAloud.refreshTtsAvailability(onlyIfUnresolved = true) }
                first.await()
                second.await()
                assertTrue(readAloud.ttsDiscoveryComplete)
                assertSame(playback, readAloud.attachedTtsHandle?.textToSpeech)
            }
        }

    /** Refresh keeps a live same-package adapter but replaces it once its catalogue call stalls. */
    @Test
    fun refreshReplacesTheStalledVoiceCatalogueWithoutSpeakingTheOldQueue() =
        runBlocking {
            val voice = offlineVoice()
            val held = CountDownLatch(1)
            val playback = CountingVoiceTextToSpeech(voice)
            val catalogue = CountingVoiceTextToSpeech(voice).apply { voicesGate = held }
            val replacement = CountingVoiceTextToSpeech(voice, expectedSpeaks = 1).apply { finishAtOnce = false }
            val duplicate = CountingVoiceTextToSpeech(voice)
            val freshCat = CountingVoiceTextToSpeech(voice)
            withResolver(speechResolver(playback, catalogue, duplicate, replacement, freshCat), held) {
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
            }
        }

    /** Refresh recovers while an old start holds playback's language lookup, and that start never plays later. */
    @Test
    fun refreshReplacesTheStalledPlaybackLanguageChange() =
        runBlocking {
            val voice = offlineVoice()
            val held = CountDownLatch(1)
            val playback = CountingVoiceTextToSpeech(voice)
            val replacement = CountingVoiceTextToSpeech(voice, expectedSpeaks = 1).apply { finishAtOnce = false }
            withResolver(speechResolver(playback, replacement, CountingVoiceTextToSpeech(voice)), held) {
                val controller = readAloud.ttsController
                readAloud.refreshTtsAvailability()
                playback.voicesGate = held
                playback.voicesStarted = CountDownLatch(1)
                val old = async { controller.speakAsync(listOf(entry("Old.")), Locale.US) { true } }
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
            }
        }

    /** Refresh adopts a same-package candidate whose voice report differs, so no connection takes another's report. */
    @Test
    fun refreshAdoptsACandidateWithADifferentVoiceReport() =
        runBlocking {
            val device = Locale.getDefault()
            val withVoice = CountingVoiceTextToSpeech(offlineVoice("Device", device))
            val withoutVoice = CountingVoiceTextToSpeech(offlineVoice("French", Locale.FRANCE))
            val withVoiceAgain = CountingVoiceTextToSpeech(offlineVoice("Device", device))
            withResolver(speechResolver(withVoice, withoutVoice, withVoiceAgain)) {
                readAloud.refreshTtsAvailability()
                assertFalse(readAloud.ttsLacksVoiceFor(device))
                readAloud.refreshTtsAvailability()
                assertSame(withoutVoice, readAloud.attachedTtsHandle?.textToSpeech)
                assertTrue(readAloud.ttsLacksVoiceFor(device))
                readAloud.refreshTtsAvailability()
                assertSame(withVoiceAgain, readAloud.attachedTtsHandle?.textToSpeech)
                assertFalse(readAloud.ttsLacksVoiceFor(device))
            }
        }

    @Test
    fun manualSpeechBelongsToTheAccountThatStartedIt() {
        startManual()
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
        startManual("Private.")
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
        startAuto()
        assertEquals("$ACCOUNT_A|$GROUP_A", readAloud.ttsAutoReadSessionKey)
        assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
        assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
        assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A.uppercase()))
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_B))
        assertEquals(1, host.continuationsCreated)
        val source = requireNotNull(readAloud.ttsHistorySession.conversationSource.value)
        assertEquals(ACCOUNT_A, source.accountRef)
        assertEquals(GROUP_A, source.groupIdHex)
        host.activeAccountRef = ACCOUNT_B
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_A))
    }

    @Test
    fun removingTheOwningAccountTearsDownTheAutoReadSession() {
        startAuto()
        readAloud.attachmentSpeechDestination.value = attachmentDestination()
        readAloud.stopTtsForRemovedAccount(ACCOUNT_A)
        assertSessionCleared()
        assertNull(readAloud.attachmentSpeechDestination.value)
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_A))
    }

    @Test
    fun turningOffTheOwnedConversationEndsOnlyThatSession() {
        readAloud.setConversationAutoReadOverride(GROUP_A, TtsAutoReadOverride.ON)
        readAloud.setConversationAutoReadOverride(GROUP_B, TtsAutoReadOverride.ON)
        startAuto()
        val session = readAloud.ttsController.state.value.sessionId
        readAloud.setConversationAutoReadOverride(GROUP_B, TtsAutoReadOverride.OFF)
        assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
        val playing = readAloud.ttsController.state.value
        assertTrue(playing is TtsState.Speaking)
        assertEquals(session, playing.sessionId)
        readAloud.setConversationAutoReadOverride(GROUP_A, TtsAutoReadOverride.OFF)
        assertSessionCleared()
    }

    @Test
    fun manualSpeechReplacesAnAutoReadSessionAndKeepsItsAccount() {
        startAuto()
        startManual()
        assertNull(readAloud.ttsAutoReadSessionKey)
        assertFalse(readAloud.ownsTtsAutoReadSession(GROUP_A))
        assertNull(readAloud.ttsHistorySession.conversationSource.value)
        assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
    }

    /** Turning off auto-read for the replaced conversation leaves a prepared start running. */
    @Test
    fun turningOffTheReplacedConversationLeavesAPreparedStartRunning() =
        runBlocking {
            val engine = FakeSessionEngine()
            readAloud.ttsController.attachEngine(engine)
            readAloud.setConversationAutoReadOverride(GROUP_A, TtsAutoReadOverride.ON)
            startAuto()
            val hold = engine.holdNextLanguageChange()
            val start =
                async(start = CoroutineStart.UNDISPATCHED) {
                    readAloud.speakAloudPrepared(listOf(entry("Manual.")), Locale.US)
                }
            assertTrue(hold.started.await(5, TimeUnit.SECONDS))
            readAloud.setConversationAutoReadOverride(GROUP_A, TtsAutoReadOverride.OFF)
            hold.release.countDown()
            assertTrue(start.await())
            assertTrue(readAloud.ttsController.state.value is TtsState.Speaking)
            assertNull(readAloud.ttsAutoReadSessionKey)
            assertEquals(ACCOUNT_A, readAloud.ttsSpeechAccountRef)
        }

    /** A replaced engine's late voice report leaves the replacement's voice state in place. */
    @Test
    fun replacedEngineCannotOverwriteTheVoiceState() =
        runBlocking {
            val changing = CountDownLatch(1)
            val finish = CountDownLatch(1)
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
        startAuto()
        readAloud.attachmentSpeechDestination.value = attachmentDestination()
        readAloud.stopSpeaking()
        assertSessionCleared()
        assertNull(readAloud.attachmentSpeechDestination.value)
        assertFalse(readAloud.ownsCurrentAccountSpeech())
    }

    /** Publishing the attached handle again keeps the voice its engine resolved at runtime. */
    @Test
    fun republishingTheAttachedHandleKeepsItsRuntimeVoice() {
        val playback = CountingVoiceTextToSpeech(offlineVoice(), expectedSpeaks = 1)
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
            val initialVoice = offlineVoice("Initial", Locale.US, quality = 300)
            val addedVoice = offlineVoice("Added", Locale.US, quality = 400)
            val firstTts = CountingVoiceTextToSpeech(initialVoice).apply { finishAtOnce = false }
            val secondTts = CountingVoiceTextToSpeech(addedVoice)
            val refreshSecond = AtomicBoolean(false)
            val resolver =
                context.testTtsEngineResolver(SwitchableTtsEngineCatalog(ENGINE, labelOverride = "Engine")) { pkg ->
                    if (pkg != null) {
                        CountingVoiceTextToSpeech(initialVoice)
                    } else if (refreshSecond.get()) {
                        secondTts
                    } else {
                        firstTts
                    }
                }
            var keptHandle: TtsEngineHandle? = null
            try {
                withResolver(resolver) {
                    shadowOf(context.getSystemService(AudioManager::class.java))
                        .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    readAloud.refreshTtsAvailability()
                    keptHandle = readAloud.attachedTtsHandle
                    assertEquals(listOf("Initial"), readAloud.ttsVoiceResolution.options.map { it.label })

                    readAloud.grantTtsPlaybackTrust(Locale.US)
                    startManual("Active utterance.")
                    val sessionBefore = readAloud.ttsController.state.value.sessionId
                    val queuedBefore = readAloud.ttsController.queuedMessageIds()
                    val stopsBefore = firstTts.events.count { it == "stop" }

                    refreshSecond.set(true)
                    readAloud.refreshTtsAvailability()
                    val current = readAloud.attachedTtsHandle
                    assertSame("healthy handle must be preserved across refresh", keptHandle, current)
                    assertEquals(listOf("Added"), readAloud.ttsVoiceResolution.options.map { it.label })
                    assertTrue(readAloud.ttsController.state.value is TtsState.Speaking)
                    assertTrue("audio focus must remain held", readAloud.ttsController.listensForNoisyRoute)
                    assertEquals(sessionBefore, readAloud.ttsController.state.value.sessionId)
                    assertEquals(queuedBefore, readAloud.ttsController.queuedMessageIds())
                    assertEquals(stopsBefore, firstTts.events.count { it == "stop" })
                }
            } finally {
                readAloud.publishTtsResolution(null)
                keptHandle?.release()
                Locale.setDefault(previousLocale)
            }
        }

    private suspend fun withResolver(
        resolver: TtsEngineResolver,
        releaseLatch: CountDownLatch? = null,
        block: suspend () -> Unit,
    ) {
        readAloud = AppReadAloud(context, host, ttsEngineResolver = resolver)
        host.readAloud = readAloud
        try {
            block()
        } finally {
            releaseLatch?.countDown()
            readAloud.ttsController.detachEngine()
            readAloud.attachedTtsHandle?.release()
        }
    }

    private fun speechResolver(vararg tts: TextToSpeech) = context.sequenceTtsEngineResolver(ENGINE, *tts)

    private fun assertSessionCleared() {
        assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
        assertNull(readAloud.ttsAutoReadSessionKey)
        assertNull(readAloud.ttsSpeechAccountRef)
        assertNull(readAloud.ttsHistorySession.conversationSource.value)
    }

    private fun resolution(h: TtsEngineHandle): TtsResolutionResult {
        val pkg = h.enginePackage
        return TtsResolutionResult(TextToSpeech.SUCCESS, emptyList(), pkg, h)
    }

    private fun entry(text: String) = TtsSpeakableEntry("message-${text.hashCode()}", "Sender", text)

    private fun attachmentDestination() =
        AttachmentSpeechDestination(
            AttachmentSpeechOwner(ACCOUNT_A, GROUP_A, "message", attachmentIndex = 0),
            sessionId = readAloud.ttsController.state.value.sessionId,
        )

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val GROUP_A = "group-a"
        const val GROUP_B = "group-b"
        const val ENGINE = "test.local.reader"
    }
}
