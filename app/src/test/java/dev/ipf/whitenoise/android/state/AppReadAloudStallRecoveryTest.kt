package dev.ipf.whitenoise.android.state

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.FakeHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.core.TimelineProjector
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** End-to-end tests for production [AppReadAloud] stalled-engine recovery, ownership, and fail-closed gates. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppReadAloudStallRecoveryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val voice = offlineVoice(quality = Voice.QUALITY_NORMAL, latency = Voice.LATENCY_NORMAL)
    private val host = TestReadAloudHost(ACCOUNT_A)
    private lateinit var readAloud: AppReadAloud
    private var previousLocale: Locale = Locale.US

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        context.clearPrefs(TtsAutoReadPreferences.PREFERENCES_NAME)
        shadowOf(context.getSystemService(AudioManager::class.java))
            .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
    }

    @After
    fun tearDown() {
        if (::readAloud.isInitialized) {
            readAloud.publishTtsResolution(null)
            readAloud.ttsController.stop()
        }
        host.close()
        Locale.setDefault(previousLocale)
    }

    @Test
    fun retryAfterQuarantinedStallRebindsFreshHandleAndPreservesConversationOwnership() =
        runBlocking {
            val fixture = startWedgedAutoReadSession()
            try {
                readAloud.ttsController.pause()
                assertTrue(readAloud.ttsController.state.value is TtsState.Paused)
                assertTrue(requireNotNull(readAloud.ttsController.currentEngine).isQuarantined)

                fixture.useReplacement.set(true)
                resumeApproveAndAwaitSpoken(fixture, "fresh recovery speaks second sentence") {
                    !readAloud.stalledRecoveryInFlight
                }
                assertNotSame(fixture.initialHandle, readAloud.attachedTtsHandle)
                assertEquals(1, readAloud.ttsController.state.value.sentenceIndexWithinMessage)
                assertTrue(fixture.replacementTts.spokenTexts.any { "Second sentence." in it })
                assertTrue(
                    "pipe-keyed auto-read ownership must survive recovery",
                    readAloud.ownsTtsAutoReadSession(GROUP_A),
                )
                assertTrue("live tail attachment must survive recovery", readAloud.ttsHistorySession.liveTailAttached)
            } finally {
                fixture.releaseWedgedSpeak.countDown()
            }
        }

    @Test
    fun stalledRecoveryKeepsPausedCursorWhenPagerUnmountsDuringDiscoveryThenResumes() =
        runBlocking {
            val discoveryEntered = CountDownLatch(1)
            val releaseDiscovery = CountDownLatch(1)
            val fixture =
                startWedgedAutoReadSession {
                    if (discoveryEntered.count > 0L) {
                        discoveryEntered.countDown()
                        releaseDiscovery.await(5, TimeUnit.SECONDS)
                    }
                }
            val savedPager = host.pager
            try {
                readAloud.ttsController.pause()
                val pausedCursor = readAloud.ttsController.state.value.sentenceIndexWithinMessage
                fixture.useReplacement.set(true)

                readAloud.ttsController.resume()
                assertTrue(discoveryEntered.await(5, TimeUnit.SECONDS))
                host.pager = null
                releaseDiscovery.countDown()
                awaitCondition("aborted discovery settles cleanly") { !readAloud.stalledRecoveryInFlight }

                assertSame(
                    "candidate must be discarded without replacing engine",
                    fixture.initialHandle,
                    readAloud.attachedTtsHandle,
                )
                assertTrue("aborted candidate must be shut down", fixture.replacementTts.shutdownCount.get() >= 1)
                assertTrue(fixture.replacementTts.spokenTexts.isEmpty())
                assertPausedAtCursor(pausedCursor, "paused queue must stay retryable when pager unmounts mid-discovery")

                host.pager = savedPager
                resumeApproveAndAwaitSpoken(fixture, "resumed playback speaks on replacement engine")
                assertEquals(pausedCursor, readAloud.ttsController.state.value.sentenceIndexWithinMessage)
                assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
            } finally {
                host.pager = savedPager
                releaseDiscovery.countDown()
                fixture.releaseWedgedSpeak.countDown()
            }
        }

    @Test
    fun stalledRecoveryStaysPausedUntilHistoryPagerRemountsThenResumesAtCursor() =
        runBlocking {
            val fixture = startWedgedAutoReadSession()
            val savedPager = host.pager
            try {
                readAloud.ttsController.pause()
                val pausedCursor = readAloud.ttsController.state.value.sentenceIndexWithinMessage
                host.pager = null
                fixture.useReplacement.set(true)

                readAloud.ttsController.resume()
                assertFalse(readAloud.stalledRecoveryInFlight)
                assertTrue("unavailable pager must fail closed", fixture.replacementTts.spokenTexts.isEmpty())
                assertPausedAtCursor(pausedCursor, "paused queue must stay retryable when pager is unmounted")

                host.pager = savedPager
                resumeApproveAndAwaitSpoken(fixture, "resumed playback speaks on replacement engine")
                assertEquals(pausedCursor, readAloud.ttsController.state.value.sentenceIndexWithinMessage)
                assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
            } finally {
                host.pager = savedPager
                fixture.releaseWedgedSpeak.countDown()
            }
        }

    @Test
    fun stalledRecoveryCancelsWhenStoppedDuringRefresh() =
        assertRefreshAbort(
            enableAutoRead = false,
            settleMsg = "cancelled recovery settles cleanly",
            emptyMsg = "intervening stop must abort recovery commit",
        ) { readAloud.stopSpeaking() }

    @Test
    fun stalledRecoveryAbortsWhenAutoReadIsDisabledDuringRefresh() =
        assertRefreshAbort(
            enableAutoRead = true,
            settleMsg = "auto-read disable aborts recovery cleanly",
            emptyMsg = "disabling auto-read must prevent recovery speech",
        ) { readAloud.setConversationAutoReadOverride(GROUP_A, TtsAutoReadOverride.OFF) }

    private fun assertRefreshAbort(
        enableAutoRead: Boolean,
        settleMsg: String,
        emptyMsg: String,
        interrupt: () -> Unit,
    ) = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture =
            startWedgedAutoReadSession(enableAutoRead) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        try {
            readAloud.ttsController.pause()
            fixture.useReplacement.set(true)
            readAloud.ttsController.resume()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            interrupt()
            release.countDown()
            awaitCondition(settleMsg) { !readAloud.stalledRecoveryInFlight }
            assertTrue(emptyMsg, fixture.replacementTts.spokenTexts.isEmpty())
            assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
        } finally {
            release.countDown()
            fixture.releaseWedgedSpeak.countDown()
        }
    }

    private fun assertPausedAtCursor(
        pausedCursor: Int,
        pausedMsg: String,
    ) {
        val stillPaused = readAloud.ttsController.state.value as? TtsState.Paused
        assertNotNull(pausedMsg, stillPaused)
        assertEquals(pausedCursor, stillPaused?.sentenceIndexWithinMessage)
        assertEquals(listOf("m1"), readAloud.ttsController.queuedMessageIds())
        assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
    }

    private fun resumeApproveAndAwaitSpoken(
        fixture: WedgedRecoveryFixture,
        description: String,
        extra: () -> Boolean = { true },
    ) {
        readAloud.ttsController.resume()
        awaitCondition("replacement handle prompts for consent") { readAloud.ttsPlaybackTrust.pending != null }
        readAloud.ttsPlaybackTrust.pending?.respond(true)
        awaitCondition(description) {
            extra() &&
                readAloud.ttsController.state.value is TtsState.Speaking &&
                fixture.replacementTts.spokenTexts.isNotEmpty()
        }
    }

    private suspend fun startWedgedAutoReadSession(
        enableAutoRead: Boolean = false,
        onReplacementResolve: () -> Unit = {},
    ): WedgedRecoveryFixture {
        val speakEntered = CountDownLatch(1)
        val releaseWedgedSpeak = CountDownLatch(1)
        val useReplacement = AtomicBoolean(false)
        val initialTts =
            RecoveryTts(context, voice) {
                speakEntered.countDown()
                releaseWedgedSpeak.await(5, TimeUnit.SECONDS)
            }
        val replacementTts = RecoveryTts(context, voice)
        val resolver =
            context.testTtsEngineResolver(SwitchableTtsEngineCatalog(ENGINE, labelOverride = "Engine")) { pkg ->
                when {
                    pkg != null -> RecoveryTts(context, voice)
                    useReplacement.get() -> {
                        onReplacementResolve()
                        replacementTts
                    }
                    else -> initialTts
                }
            }
        val pager = FakeHistoryPager()
        val body = "First sentence. Second sentence."
        pager.loaded.add(TimelineProjector.toAppMessageRecord(timelineRecord("m1", 1uL, body)))
        host.pager = pager
        readAloud = AppReadAloud(context, host, ttsEngineResolver = resolver)
        host.readAloud = readAloud
        if (enableAutoRead) readAloud.setTtsAutoReadGlobalDefault(true)
        readAloud.refreshTtsAvailability()
        val initialHandle = requireNotNull(readAloud.attachedTtsHandle)
        readAloud.grantTtsPlaybackTrust(Locale.US)
        val entry = TtsSpeakableEntry("alice", "Alice", body, messageIdHex = "m1", timelineAt = 1uL, sourceText = body)
        assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry), Locale.US, startSentenceIndex = 1))
        assertTrue(speakEntered.await(5, TimeUnit.SECONDS))
        return WedgedRecoveryFixture(initialHandle, replacementTts, useReplacement, releaseWedgedSpeak)
    }

    private fun awaitCondition(
        description: String,
        predicate: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        ShadowLooper.idleMainLooper()
        assertTrue(description, predicate())
    }

    private data class WedgedRecoveryFixture(
        val initialHandle: TtsEngineHandle,
        val replacementTts: RecoveryTts,
        val useReplacement: AtomicBoolean,
        val releaseWedgedSpeak: CountDownLatch,
    )

    private class RecoveryTts(
        context: Context,
        private val offlineVoice: Voice,
        private val onSpeakEntered: () -> Unit = {},
    ) : TextToSpeech(context, {}) {
        val spokenTexts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val shutdownCount = AtomicInteger(0)

        override fun setLanguage(locale: Locale?): Int = LANG_AVAILABLE

        override fun getVoices(): MutableSet<Voice> = mutableSetOf(offlineVoice)

        override fun getVoice(): Voice = offlineVoice

        override fun setVoice(voice: Voice?): Int = SUCCESS

        override fun setSpeechRate(speechRate: Float): Int = SUCCESS

        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener?): Int = SUCCESS

        override fun speak(
            text: CharSequence?,
            queueMode: Int,
            params: Bundle?,
            utteranceId: String?,
        ): Int {
            spokenTexts += text?.toString().orEmpty()
            onSpeakEntered()
            return SUCCESS
        }

        override fun stop(): Int = SUCCESS

        override fun shutdown() {
            shutdownCount.incrementAndGet()
        }
    }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val GROUP_A = "group-a"
        const val ENGINE = "test.local.reader"
    }
}
