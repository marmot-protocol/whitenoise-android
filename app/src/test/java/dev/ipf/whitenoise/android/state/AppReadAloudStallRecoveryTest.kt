package dev.ipf.whitenoise.android.state

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.FakeHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsEngineCatalog
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsFactory
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.core.TimelineProjector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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
    private val voice = Voice("Offline", Locale.US, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet())
    private val host = RecoveryTestHost()
    private lateinit var readAloud: AppReadAloud
    private var previousLocale: Locale = Locale.US

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        context
            .getSharedPreferences(TtsAutoReadPreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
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
                readAloud.ttsController.resume()
                awaitCondition("replacement handle prompts for consent") { readAloud.ttsPlaybackTrust.pending != null }
                readAloud.ttsPlaybackTrust.pending?.respond(true)
                awaitCondition("fresh recovery speaks second sentence") {
                    !readAloud.stalledRecoveryInFlight &&
                        readAloud.ttsController.state.value is TtsState.Speaking &&
                        fixture.replacementTts.spokenTexts.isNotEmpty()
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
                startWedgedAutoReadSession(
                    onReplacementResolve = {
                        if (discoveryEntered.count > 0L) {
                            discoveryEntered.countDown()
                            releaseDiscovery.await(5, TimeUnit.SECONDS)
                        }
                    },
                )
            val savedPager = host.pager
            try {
                readAloud.ttsController.pause()
                val pausedCursor = readAloud.ttsController.state.value.sentenceIndexWithinMessage
                fixture.useReplacement.set(true)

                // Start Retry while mounted, then leave the chat while replacement discovery is pending.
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
                val stillPaused = readAloud.ttsController.state.value as? TtsState.Paused
                assertNotNull("paused queue must stay retryable when pager unmounts mid-discovery", stillPaused)
                assertEquals(pausedCursor, stillPaused?.sentenceIndexWithinMessage)
                assertEquals(listOf("m1"), readAloud.ttsController.queuedMessageIds())
                assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))

                // Reopen chat (remount pager) and tap Retry: now replaces engine and resumes at saved sentence.
                host.pager = savedPager
                readAloud.ttsController.resume()
                awaitCondition("replacement handle prompts for consent") { readAloud.ttsPlaybackTrust.pending != null }
                readAloud.ttsPlaybackTrust.pending?.respond(true)
                awaitCondition("resumed playback speaks on replacement engine") {
                    readAloud.ttsController.state.value is TtsState.Speaking &&
                        fixture.replacementTts.spokenTexts.isNotEmpty()
                }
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

                // Retry while unmounted (e.g. from chat list notification) keeps the paused queue and cursor intact.
                readAloud.ttsController.resume()
                assertFalse(readAloud.stalledRecoveryInFlight)
                assertTrue("unavailable pager must fail closed", fixture.replacementTts.spokenTexts.isEmpty())
                val stillPaused = readAloud.ttsController.state.value as? TtsState.Paused
                assertNotNull("paused queue must stay retryable when pager is unmounted", stillPaused)
                assertEquals(pausedCursor, stillPaused?.sentenceIndexWithinMessage)
                assertEquals(listOf("m1"), readAloud.ttsController.queuedMessageIds())
                assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))

                // Reopening the chat remounts the pager; retrying now replaces the engine and resumes at the cursor.
                host.pager = savedPager
                readAloud.ttsController.resume()
                awaitCondition("replacement handle prompts for consent") { readAloud.ttsPlaybackTrust.pending != null }
                readAloud.ttsPlaybackTrust.pending?.respond(true)
                awaitCondition("resumed playback speaks on replacement engine") {
                    readAloud.ttsController.state.value is TtsState.Speaking &&
                        fixture.replacementTts.spokenTexts.isNotEmpty()
                }
                assertEquals(pausedCursor, readAloud.ttsController.state.value.sentenceIndexWithinMessage)
                assertTrue(readAloud.ownsTtsAutoReadSession(GROUP_A))
            } finally {
                host.pager = savedPager
                fixture.releaseWedgedSpeak.countDown()
            }
        }

    @Test
    fun stalledRecoveryCancelsWhenStoppedDuringRefresh() =
        runBlocking {
            val refreshEntered = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val fixture =
                startWedgedAutoReadSession(
                    onReplacementResolve = {
                        refreshEntered.countDown()
                        releaseRefresh.await(5, TimeUnit.SECONDS)
                    },
                )
            try {
                readAloud.ttsController.pause()
                fixture.useReplacement.set(true)

                readAloud.ttsController.resume()
                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                readAloud.stopSpeaking()
                releaseRefresh.countDown()

                awaitCondition("cancelled recovery settles cleanly") { !readAloud.stalledRecoveryInFlight }
                assertTrue("intervening stop must abort recovery commit", fixture.replacementTts.spokenTexts.isEmpty())
                assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
            } finally {
                releaseRefresh.countDown()
                fixture.releaseWedgedSpeak.countDown()
            }
        }

    @Test
    fun stalledRecoveryAbortsWhenAutoReadIsDisabledDuringRefresh() =
        runBlocking {
            val refreshEntered = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val fixture =
                startWedgedAutoReadSession(
                    enableAutoRead = true,
                    onReplacementResolve = {
                        refreshEntered.countDown()
                        releaseRefresh.await(5, TimeUnit.SECONDS)
                    },
                )
            try {
                readAloud.ttsController.pause()
                fixture.useReplacement.set(true)

                readAloud.ttsController.resume()
                assertTrue(refreshEntered.await(5, TimeUnit.SECONDS))
                // Disabling auto-read while engine replacement is in flight must advance recovery guard and block it.
                host.autoRead["$ACCOUNT_A|$GROUP_A"] = false
                readAloud.onTtsAutoReadChanged()
                releaseRefresh.countDown()

                awaitCondition("auto-read disable aborts recovery cleanly") { !readAloud.stalledRecoveryInFlight }
                assertTrue(
                    "disabling auto-read must prevent recovery speech",
                    fixture.replacementTts.spokenTexts.isEmpty(),
                )
                assertTrue(readAloud.ttsController.state.value is TtsState.Idle)
            } finally {
                releaseRefresh.countDown()
                fixture.releaseWedgedSpeak.countDown()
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
            scriptedResolver { pkg ->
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
        host.autoReadDefault = enableAutoRead
        readAloud.refreshTtsAvailability()
        val initialHandle = requireNotNull(readAloud.attachedTtsHandle)

        val approval =
            CoroutineScope(Dispatchers.Main.immediate).async(start = CoroutineStart.UNDISPATCHED) {
                readAloud.confirmTtsPlaybackTrust(Locale.US) { true }
            }
        readAloud.ttsPlaybackTrust.pending?.respond(true)
        assertTrue(approval.await())

        val entry = TtsSpeakableEntry("alice", "Alice", body, messageIdHex = "m1", timelineAt = 1uL, sourceText = body)
        assertTrue(readAloud.speakAloudAutoRead(GROUP_A, listOf(entry), Locale.US, startSentenceIndex = 1))
        assertTrue(speakEntered.await(5, TimeUnit.SECONDS))
        return WedgedRecoveryFixture(initialHandle, replacementTts, useReplacement, releaseWedgedSpeak)
    }

    private fun scriptedResolver(nextTts: (String?) -> TextToSpeech): TtsEngineResolver =
        TtsEngineResolver(
            context,
            ttsFactory = TtsFactory { _, listener, pkg -> nextTts(pkg).also { listener.onInit(TextToSpeech.SUCCESS) } },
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

    private class RecoveryTestHost : AppReadAloudHost {
        lateinit var readAloud: AppReadAloud
        var pager: TtsHistoryPager? = null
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

        override fun createAutoReadContinuation(): TtsAutoReadContinuation =
            TtsAutoReadContinuation(
                object : TtsAutoReadContinuationHost {
                    override val controller: TtsController get() = readAloud.ttsController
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
                },
                CoroutineScope(StandardTestDispatcher()),
            )

        override fun historyPager(
            accountRef: String?,
            groupIdHex: String,
        ): TtsHistoryPager? = pager

        fun close() = scopes.forEach { it.cancel() }

        private fun mainScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also(scopes::add)
    }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val GROUP_A = "group-a"
        const val ENGINE = "test.local.reader"
    }
}
