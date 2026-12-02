package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * When no catalogue can vouch for the playback engine, each sentence's voice check reads the playback connection.
 * These tests hold that read the way Android holds the connection, and check that no stop or language change waits
 * behind it while speech could be audible.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidTtsPlaybackCheckTest {
    /**
     * Without a catalogue that can vouch for the playback engine, a sentence's check reads the playback connection, and
     * it waits until the sentence before it has ended. No earlier sentence is then audible while the read holds the
     * connection.
     */
    @Test
    fun playbackCheckWaitsUntilTheSentenceBeforeItEnds() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300), expectedSpeaks = 1)
        tts.finishAtOnce = false
        onHandOffThread { thread ->
            val handOffThread = thread.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
            val engine = offlineEngine(tts, thread)
            engine.recordRefusals()
            engine.speak("First.", "u0")
            engine.speak("Second.", "u1")
            assertTrue(tts.allSpoken.await(5, TimeUnit.SECONDS))

            awaitParkedIn(handOffThread, "awaitSilent")
            assertEquals("no read while the first sentence is audible", 1, tts.voiceReads)
            requireNotNull(tts.listener).onDone("u0")
            thread.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(listOf("u0", "u1"), tts.spokenIds)
            assertEquals(2, tts.voiceReads)
        }
    }

    /**
     * A stop on the silent connection drops queued work immediately while a playback check holds the connection.
     */
    @Test
    fun stopDuringAPlaybackCheckLeavesTheSilentConnectionAlone() {
        val lookup = CountDownLatch(1)
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300), lookupGate = lookup)
        onHandOffThread { thread ->
            val engine = offlineEngine(tts, thread)
            engine.recordRefusals()
            engine.speak("Private.", "u1")
            assertTrue(tts.lookupStarted.await(5, TimeUnit.SECONDS))
            engine.speak("Queued first.", "u2")
            engine.speak("Queued second.", "u3")
            assertEquals(2, thread.queue.size)

            val stopper = Executors.newSingleThreadExecutor()
            try {
                stopper.submit(engine::stop).get(1, TimeUnit.SECONDS)
            } finally {
                stopper.shutdownNow()
            }
            assertTrue("Stop left work queued behind the held connection", thread.queue.isEmpty())
            lookup.countDown()
            thread.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(emptyList<String?>(), tts.events)
        }
    }

    /**
     * A language change for the next message waits on the playback connection while a voice check reads it, but a
     * stop during that wait still returns at once, and the checked sentence never reaches the engine.
     */
    @Test
    fun stopDuringALanguageChangeBehindAPlaybackCheckReturnsAtOnce() {
        val lookup = CountDownLatch(1)
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300), lookupGate = lookup)
        val others = Executors.newFixedThreadPool(2)
        onHandOffThread { thread ->
            val engine = offlineEngine(tts, thread)
            engine.recordRefusals()
            engine.speak("Private.", "u1")
            assertTrue(tts.lookupStarted.await(5, TimeUnit.SECONDS))
            try {
                val change = others.submit<Int> { engine.setLanguage(Locale.UK) }
                assertTrue(tts.languageStarted.await(5, TimeUnit.SECONDS))

                others.submit(engine::stop).get(1, TimeUnit.SECONDS)
                lookup.countDown()
                change.get(5, TimeUnit.SECONDS)
                thread.submit {}.get(5, TimeUnit.SECONDS)
            } finally {
                others.shutdownNow()
            }

            assertEquals(emptyList<String?>(), tts.spokenIds)
        }
    }

    /** A stop reaches the engine while a handed-off sentence may be audible, and not once every one has ended. */
    @Test
    fun stopReachesTheEngineOnlyWhileASentenceMayBeAudible() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        tts.finishAtOnce = false
        val engine = offlineEngine(tts)
        engine.recordRefusals()

        engine.speak("Audible.", "u0")
        engine.stop()
        engine.speak("Finished.", "u1")
        requireNotNull(tts.listener).onDone("u1")
        engine.stop()

        assertEquals(listOf("u0", "stop", "u1"), tts.events)
    }

    /**
     * A new start's language change calls the playback connection only once the sentence still audible has ended, so a
     * stop meanwhile reaches the engine at once. The change then completes on the silent connection.
     */
    @Test
    fun languageChangeWaitsUntilTheAudibleSentenceEnds() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        tts.finishAtOnce = false
        val engine = offlineEngine(tts)
        engine.recordRefusals()
        engine.speak("Audible.", "u0")
        val lookup = CountDownLatch(1)
        tts.voicesGate = lookup
        val others = Executors.newFixedThreadPool(2)
        try {
            val waiting = CountDownLatch(1)
            val change = others.submit<Int> { engine.setLanguageWhenSilent(Locale.UK, waiting.marking { true }) }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            assertEquals("no playback call while a sentence is audible", 1L, tts.languageStarted.count)

            others.submit(engine::stop).get(1, TimeUnit.SECONDS)
            lookup.countDown()
            change.get(5, TimeUnit.SECONDS)
        } finally {
            others.shutdownNow()
        }

        assertEquals(listOf("u0", "stop"), tts.events)
    }

    /**
     * A trusted catalogue does not let a new start's language change call the playback connection while a sentence is
     * audible: Android's language change reads the voice list there too, under the lock a stop needs.
     */
    @Test
    fun languageChangeWaitsForSilenceEvenWithATrustedCatalogue() {
        val offline = voice("Offline", Locale.US, 300)
        val tts = CountingVoiceTextToSpeech(offline)
        tts.finishAtOnce = false
        val engine =
            AndroidTtsSpeechEngine(
                tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = FakeCatalogue(listOf(offline)),
                handOff = Executor(Runnable::run),
            )
        engine.recordRefusals()
        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
        engine.speak("Audible.", "u0")
        tts.languageStarted = CountDownLatch(1)
        val others = Executors.newSingleThreadExecutor()
        try {
            val waiting = CountDownLatch(1)
            val change = others.submit<Int> { engine.setLanguageWhenSilent(Locale.UK, waiting.marking { true }) }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            assertEquals("no playback call while a sentence is audible", 1L, tts.languageStarted.count)

            requireNotNull(tts.listener).onDone("u0")
            assertEquals(TextToSpeech.LANG_AVAILABLE, change.get(5, TimeUnit.SECONDS))
        } finally {
            others.shutdownNow()
        }
    }

    /**
     * Playback stays marked audible until the framework stop returns, so a language change waiting for silence cannot
     * reach the playback connection while the stop is still silencing it.
     */
    @Test
    fun stopKeepsPlaybackAudibleUntilTheFrameworkStopReturns() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        tts.finishAtOnce = false
        val engine = offlineEngine(tts)
        engine.recordRefusals()
        engine.speak("Audible.", "u0")
        val stopping = CountDownLatch(1)
        tts.stopGate = stopping
        val others = Executors.newFixedThreadPool(2)
        try {
            val waiting = CountDownLatch(1)
            val change = others.submit<Int> { engine.setLanguageWhenSilent(Locale.UK, waiting.marking { true }) }
            // The change reaches its wait for silence before the stop begins.
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            val stop = others.submit(engine::stop)
            assertTrue(tts.stopStarted.await(5, TimeUnit.SECONDS))
            assertFalse(
                "the language change ran while the stop was silencing playback",
                tts.languageStarted.await(SETTLE_MS, TimeUnit.MILLISECONDS),
            )

            stopping.countDown()
            stop.get(5, TimeUnit.SECONDS)
            change.get(5, TimeUnit.SECONDS)
        } finally {
            others.shutdownNow()
        }

        assertEquals(0L, tts.languageStarted.count)
    }

    /** A language change cancelled while it waited for silence never reaches the playback connection. */
    @Test
    fun cancelledLanguageChangeNeverReachesTheEngine() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        tts.finishAtOnce = false
        val engine = offlineEngine(tts)
        engine.recordRefusals()
        engine.speak("Audible.", "u0")
        val current = AtomicBoolean(true)
        val others = Executors.newSingleThreadExecutor()
        try {
            val worker = others.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
            val change = others.submit<Int> { engine.setLanguageWhenSilent(Locale.UK, current::get) }
            // Cancelled only once the change is parked in its wait for silence, not before it reads the predicate.
            awaitParkedIn(worker, "awaitSilent")
            current.set(false)
            engine.stop()

            assertEquals(TextToSpeech.ERROR, change.get(5, TimeUnit.SECONDS))
        } finally {
            others.shutdownNow()
        }

        assertEquals(1L, tts.languageStarted.count)
        assertEquals(listOf("u0", "stop"), tts.events)
    }

    /**
     * When Android accepts a language that has no installed offline voice, the change is refused and no voice stays
     * recorded: even the trusted catalogue's listing of the earlier offline voice lets no sentence through until a
     * later language change applies one.
     */
    @Test
    fun refusedLanguageDropsTheVoiceSentencesAreCheckedAgainst() {
        val offline = voice("Offline", Locale.US, 300)
        val tts = CountingVoiceTextToSpeech(offline)
        val engine =
            AndroidTtsSpeechEngine(
                tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = FakeCatalogue(listOf(offline)),
                handOff = Executor(Runnable::run),
            )
        val refused = engine.recordRefusals()
        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))

        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, engine.setLanguageWhenSilent(Locale.FRANCE) { true })
        engine.speak("After the refusal.", "u0")

        assertEquals(Locale.FRANCE, engine.effectiveLocale)
        assertEquals(emptyList<String?>(), tts.spokenIds)
        assertEquals(listOf("u0:${TextToSpeech.ERROR}"), refused)
    }

    /** Without a catalogue, a refused language still keeps every sentence out, even on an installed offline voice. */
    @Test
    fun refusedLanguageKeepsSentencesOutWithoutACatalogue() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        val engine = offlineEngine(tts)
        val refused = engine.recordRefusals()
        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))

        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, engine.setLanguageWhenSilent(Locale.FRANCE) { true })
        engine.speak("After the refusal.", "u0")

        assertEquals(emptyList<String?>(), tts.spokenIds)
        assertEquals(listOf("u0:${TextToSpeech.ERROR}"), refused)
    }

    /** An engine that requires an installed offline voice and checks it over the playback connection. */
    private fun offlineEngine(
        tts: TextToSpeech,
        handOff: Executor = Executor(Runnable::run),
    ) = AndroidTtsSpeechEngine(tts, enginePackage = "engine.a", requireOfflineVoice = true, handOff = handOff)

    /** Installs the queue's listener, as the controller does, and records refused sentences. */
    private fun AndroidTtsSpeechEngine.recordRefusals(): MutableList<String> {
        val refused = mutableListOf<String>()
        setCallbacks({}, {}, { id, code -> refused += "$id:$code" }, { _, _, _, _ -> }, { _, _ -> })
        return refused
    }

    /**
     * [isCurrent], opening this latch the first time a language change evaluates it, which it does on reaching its
     * wait for silence while a sentence is audible.
     */
    private fun CountDownLatch.marking(isCurrent: () -> Boolean): () -> Boolean =
        {
            countDown()
            isCurrent()
        }

    /** Runs [block] with one hand-off thread a test can submit to, shut down afterwards. */
    private fun onHandOffThread(block: (ThreadPoolExecutor) -> Unit) {
        val thread = ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, LinkedBlockingQueue())
        try {
            block(thread)
        } finally {
            thread.shutdownNow()
        }
    }

    /** An installed offline voice for [locale]. */
    private fun voice(
        name: String,
        locale: Locale,
        quality: Int,
    ) = Voice(name, locale, quality, 100, false, emptySet())

    private companion object {
        /** Long enough for a check that should not run yet to show that it ran. */
        const val SETTLE_MS = 200L
    }
}
