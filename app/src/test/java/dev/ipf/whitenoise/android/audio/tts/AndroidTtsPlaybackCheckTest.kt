package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import dev.ipf.whitenoise.android.audio.awaitSignal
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
            tts.allSpoken.awaitSignal()
            // Submitted once the first has its check, so that check does not cover it.
            engine.speak("Second.", "u1")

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
            tts.lookupStarted.awaitSignal()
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
            tts.lookupStarted.awaitSignal()
            try {
                val change = others.submit<Int> { engine.setLanguage(Locale.UK) }
                tts.languageStarted.awaitSignal()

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
            waiting.awaitSignal()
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
            waiting.awaitSignal()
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
            waiting.awaitSignal()
            val stop = others.submit(engine::stop)
            tts.stopStarted.awaitSignal()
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

    /** With an applied voice, each check loads the voice list once and never asks for the current voice as well. */
    @Test
    fun eachCheckOfAnAppliedVoiceLoadsTheVoiceListOnce() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        val engine = offlineEngine(tts)
        engine.recordRefusals()
        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
        val currentReads = tts.voiceReads
        val listReads = tts.listReads

        engine.speak("First.", "u0")
        engine.speak("Second.", "u1")

        assertEquals(listOf("u0", "u1"), tts.spokenIds)
        assertEquals("one voice-list read per check", listReads + 2, tts.listReads)
        assertEquals("no current-voice read", currentReads, tts.voiceReads)
    }

    /** A single list read still refuses an applied voice that the list no longer holds. */
    @Test
    fun removedAppliedVoiceIsRefused() = assertListRefusesTheAppliedVoice(emptySet())

    /** A single list read still refuses an applied voice that the list holds twice. */
    @Test
    fun appliedVoiceListedTwiceIsRefused() {
        val twice = setOf(voice("Offline", Locale.US, 300), voice("Offline", Locale.US, 200))
        assertListRefusesTheAppliedVoice(twice)
    }

    /** A single list read still refuses an applied voice that now needs the network. */
    @Test
    fun appliedVoiceNeedingTheNetworkIsRefused() {
        val needsNetwork = Voice("Offline", Locale.US, 300, 100, true, emptySet())
        assertListRefusesTheAppliedVoice(setOf(needsNetwork))
    }

    /** Applies an offline voice, changes what the playback connection lists, and expects the sentence refused. */
    private fun assertListRefusesTheAppliedVoice(listed: Set<Voice>) {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        val engine = offlineEngine(tts)
        val refused = engine.recordRefusals()
        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
        tts.listedVoices = listed

        engine.speak("Private.", "u0")

        assertEquals(emptyList<String?>(), tts.spokenIds)
        assertEquals(listOf("u0:${TextToSpeech.ERROR}"), refused)
    }

    /**
     * A five-sentence message submitted the way the queue does, three ahead, takes two checks in silence: each one
     * covers the sentences then waiting, so they reach the engine while the one before still plays.
     */
    @Test
    fun oneCheckCoversTheSentencesAlreadyWaiting() =
        onHeldHandOffs { tts, engine, held ->
            val listReads = tts.listReads
            repeat(3) { engine.speak("Sentence $it.", "u$it") }
            held.run()
            assertEquals("all three wait in the engine", listOf("u0", "u1", "u2"), tts.spokenIds)

            requireNotNull(tts.listener).onDone("u0")
            engine.speak("Sentence 3.", "u3")
            requireNotNull(tts.listener).onDone("u1")
            engine.speak("Sentence 4.", "u4")
            requireNotNull(tts.listener).onDone("u2")
            held.run()

            assertEquals(listOf("u0", "u1", "u2", "u3", "u4"), tts.spokenIds)
            assertEquals("two checks for five sentences", listReads + 2, tts.listReads)
        }

    /** A check covers no more than the queue's look-ahead, however many sentences wait behind it. */
    @Test
    fun oneCheckCoversNoMoreThanTheLookAhead() =
        onHeldHandOffs { tts, engine, held ->
            val listReads = tts.listReads
            tts.finishAtOnce = true
            repeat(4) { engine.speak("Sentence $it.", "u$it") }
            held.run()

            assertEquals(listOf("u0", "u1", "u2", "u3"), tts.spokenIds)
            assertEquals(listReads + 2, tts.listReads)
        }

    /** A sentence submitted after a check read the voice list was not waiting for it, so it gets its own check. */
    @Test
    fun sentenceSubmittedAfterTheVoiceReadGetsItsOwnCheck() =
        onHeldHandOffs { tts, engine, held ->
            tts.finishAtOnce = true
            engine.speak("First.", "u0")
            tts.afterNextListRead = {
                tts.listedVoices = emptySet()
                engine.speak("Second.", "u1")
            }

            held.run()
            held.run()

            assertEquals("the withdrawn voice gets no second sentence", listOf("u0"), tts.spokenIds)
        }

    /** A sentence submitted while a check waits for silence is waiting when the voice is read, so it is covered. */
    @Test
    fun sentenceSubmittedDuringTheSilenceWaitIsCovered() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300), expectedSpeaks = 1)
        tts.finishAtOnce = false
        onHandOffThread { thread ->
            val handOffThread = thread.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
            val engine = offlineEngine(tts, thread)
            engine.recordRefusals()
            assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
            val listReads = tts.listReads
            engine.speak("First.", "u0")
            tts.allSpoken.awaitSignal()
            engine.speak("Second.", "u1")
            awaitParkedIn(handOffThread, "awaitSilent")

            engine.speak("Third.", "u2")
            requireNotNull(tts.listener).onDone("u0")
            thread.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals("the third goes with the second", listOf("u0", "u1", "u2"), tts.spokenIds)
            assertEquals(listReads + 2, tts.listReads)
        }
    }

    /** The queue submits its next sentence while it is told one ended, so the waiting check covers that one too. */
    @Test
    fun sentenceSubmittedFromTheEndingReportIsCovered() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300), expectedSpeaks = 1)
        tts.finishAtOnce = false
        onHandOffThread { thread ->
            val handOffThread = thread.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
            val engine = offlineEngine(tts, thread)
            val queueNext: (String?) -> Unit = {
                // A check that did not wait for this report would read the voice list meanwhile.
                tts.voicesStarted.await(SETTLE_MS, TimeUnit.MILLISECONDS)
                engine.speak("Third.", "u2")
            }
            engine.setCallbacks({}, queueNext, { _, _ -> }, { _, _, _, _ -> }, { _, _ -> })
            assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
            val listReads = tts.listReads
            engine.speak("First.", "u0")
            tts.allSpoken.awaitSignal()
            engine.speak("Second.", "u1")
            awaitParkedIn(handOffThread, "awaitSilent")
            tts.voicesStarted = CountDownLatch(1)

            requireNotNull(tts.listener).onDone("u0")
            thread.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(listOf("u0", "u1", "u2"), tts.spokenIds)
            assertEquals(listReads + 2, tts.listReads)
        }
    }

    /** A sentence handed over from inside the report of an ended one does not wait for the report it is part of. */
    @Test
    fun sentenceHandedOverInsideTheReportDoesNotWaitForIt() {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        tts.finishAtOnce = false
        val engine = offlineEngine(tts)
        engine.setCallbacks({}, { engine.speak("Second.", "u1") }, { _, _ -> }, { _, _, _, _ -> }, { _, _ -> })
        engine.speak("First.", "u0")

        onHandOffThread { callbacks ->
            callbacks.submit { requireNotNull(tts.listener).onDone("u0") }.get(5, TimeUnit.SECONDS)
        }

        assertEquals(listOf("u0", "u1"), tts.spokenIds)
    }

    /** A stop between two hand-overs of one check sends nothing more, and the next sentence is checked afresh. */
    @Test
    fun stopBetweenCoveredHandOversSendsNothingMore() =
        onHeldHandOffs { tts, engine, held ->
            val listReads = tts.listReads
            repeat(3) { engine.speak("Sentence $it.", "u$it") }
            held.run(1)

            engine.stop()
            held.run()
            assertEquals(listOf("u0", "stop"), tts.events)

            engine.speak("Again.", "u3")
            held.run()
            assertEquals(listOf("u0", "stop", "u3"), tts.events)
            assertEquals(listReads + 2, tts.listReads)
        }

    /** A language change between a check and a covered hand-over makes that sentence check the new voice. */
    @Test
    fun languageChangeBetweenCoveredHandOversChecksAgain() =
        onHeldHandOffs { tts, engine, held ->
            engine.speak("First.", "u0")
            engine.speak("Second.", "u1")
            held.run(1)
            requireNotNull(tts.listener).onDone("u0")

            assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.UK))
            val listReads = tts.listReads
            held.run()

            assertEquals(listOf("u0", "u1"), tts.spokenIds)
            assertEquals(listReads + 1, tts.listReads)
        }

    /** An engine change after a check still keeps a covered sentence in the app. */
    @Test
    fun engineChangeKeepsCoveredSentencesInTheApp() {
        var routeIsCurrent = true
        onHeldHandOffs(providerRouteIsCurrent = { routeIsCurrent }) { tts, engine, held ->
            engine.speak("First.", "u0")
            engine.speak("Second.", "u1")
            held.run(1)

            routeIsCurrent = false
            held.run()

            assertEquals(listOf("u0"), tts.spokenIds)
        }
    }

    /**
     * Runs [block] on an engine whose voice checks read the playback connection, with its language applied and no
     * sentence ending unless [block] says so. Hand-offs wait until [block] runs them, all or a given number.
     */
    private fun onHeldHandOffs(
        providerRouteIsCurrent: () -> Boolean = { true },
        block: (CountingVoiceTextToSpeech, AndroidTtsSpeechEngine, HeldHandOffs) -> Unit,
    ) {
        val tts = CountingVoiceTextToSpeech(voice("Offline", Locale.US, 300))
        tts.finishAtOnce = false
        val held = HeldHandOffs()
        val engine =
            AndroidTtsSpeechEngine(
                tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                handOff = held,
                providerRouteIsCurrent = providerRouteIsCurrent,
            )
        engine.recordRefusals()
        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
        try {
            block(tts, engine, held)
        } finally {
            held.close()
        }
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

    /** Keeps hand-offs until the test runs them, so it can act between two of them. */
    private class HeldHandOffs : Executor {
        private val tasks = ArrayDeque<Runnable>()
        private val thread = Executors.newSingleThreadExecutor()

        /** Holds [command] until [run]. */
        override fun execute(command: Runnable) {
            tasks.add(command)
        }

        /** Runs up to [count] held hand-offs in order, failing instead of hanging on one still waiting for silence. */
        fun run(count: Int = Int.MAX_VALUE) {
            repeat(minOf(count, tasks.size)) { thread.submit(tasks.removeFirst()).get(HANG_GUARD_S, TimeUnit.SECONDS) }
        }

        /** Ends the hand-off thread, interrupting a hand-off that is still waiting. */
        fun close() {
            thread.shutdownNow()
        }
    }

    private companion object {
        /** Long enough for a check that should not run yet to show that it ran. */
        const val SETTLE_MS = 200L

        /** How long one hand-off may take before the test counts it as stuck. */
        const val HANG_GUARD_S = 5L
    }
}
