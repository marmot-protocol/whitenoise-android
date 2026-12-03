package dev.ipf.whitenoise.android.audio.tts

import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.robolectric.RuntimeEnvironment
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Playback-connection fakes for AndroidTtsSpeechEngineTest, kept apart so that class stays readable.

/** Counts voice reads and records each utterance, its rate and the thread that handed it off. */
internal class CountingVoiceTextToSpeech(
    @Volatile var activeVoice: Voice,
    expectedSpeaks: Int = 0,
    private val lookupGate: CountDownLatch? = null,
    private val rateGate: CountDownLatch? = null,
) : TextToSpeech(RuntimeEnvironment.getApplication(), {}) {
    val allSpoken = CountDownLatch(expectedSpeaks)
    val lookupStarted = CountDownLatch(1)
    val rateStarted = CountDownLatch(1)

    /** Opened by the next catalogue read on the playback connection. */
    @Volatile
    var voicesStarted = CountDownLatch(1)

    /** What the engine answers to a language change. */
    @Volatile
    var languageStatus = TextToSpeech.LANG_AVAILABLE

    /** When set, holds each catalogue read on the playback connection until a test releases it. */
    @Volatile
    var voicesGate: CountDownLatch? = null

    /** Whether a voice read was released by the fixture deadline instead of by the test. */
    @Volatile
    var voicesGateTimedOut = false
        private set

    @Volatile
    var lookupFinished = false
        private set
    val spokenIds: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    /** Utterance ids and framework stops, in the order the engine received them. */
    val events: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    val spokenRates = mutableListOf<Float>()
    val callingThreads: MutableSet<Thread> = Collections.synchronizedSet(mutableSetOf())

    @Volatile
    var voiceReads = 0
        private set
    private var rate = 1f

    /** Held across a voice read and a stop, as Android runs one call at a time per instance. */
    private val instanceLock = Any()

    /** The queue's listener, so a test can end an utterance. */
    @Volatile
    var listener: UtteranceProgressListener? = null
        private set

    /** When true, each accepted utterance ends at once, as a very short sentence would. */
    @Volatile
    var finishAtOnce = true

    /** Captures the listener without a framework connection. */
    override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener?): Int {
        this.listener = listener
        return TextToSpeech.SUCCESS
    }

    /** Accepts the resolver's media attributes without a bound speech service. */
    override fun setAudioAttributes(audioAttributes: AudioAttributes?): Int = TextToSpeech.SUCCESS

    /** Counts each binder-backed voice read and the thread making it, holding the instance like Android does. */
    override fun getVoice(): Voice =
        synchronized(instanceLock) {
            callingThreads += Thread.currentThread()
            voiceReads++
            lookupStarted.countDown()
            lookupGate?.await(5, TimeUnit.SECONDS)
            lookupFinished = true
            activeVoice
        }

    /** Records the rate the next utterance uses, optionally blocking while a test acts. */
    override fun setSpeechRate(speechRate: Float): Int {
        rateStarted.countDown()
        rateGate?.await(5, TimeUnit.SECONDS)
        rate = speechRate
        return TextToSpeech.SUCCESS
    }

    /** Opened by the next language change, before it waits for the instance. */
    @Volatile
    var languageStarted = CountDownLatch(1)

    /** Languages with no voice in this engine: a support query and a language change both answer not supported. */
    @Volatile
    var unsupportedLanguages: Set<String> = emptySet()

    /** When set, a support query throws it, as a broken binder call can. */
    @Volatile
    var languageQueryFailure: RuntimeException? = null

    /** Answers a language change with [languageStatus], once no voice read holds the instance. */
    override fun setLanguage(locale: Locale?): Int {
        languageStarted.countDown()
        return synchronized(instanceLock) { languageAnswer(locale) }
    }

    /** Answers a support query the way a change of [loc] would be answered. */
    override fun isLanguageAvailable(loc: Locale?): Int {
        languageQueryFailure?.let { throw it }
        return synchronized(instanceLock) { languageAnswer(loc) }
    }

    /** Not supported for [unsupportedLanguages], otherwise [languageStatus]. */
    private fun languageAnswer(locale: Locale?): Int {
        val unsupported = locale?.language in unsupportedLanguages
        return if (unsupported) TextToSpeech.LANG_NOT_SUPPORTED else languageStatus
    }

    /** Offers only the active voice, holding the instance like Android and optionally the read on [voicesGate]. */
    override fun getVoices(): MutableSet<Voice> =
        synchronized(instanceLock) {
            voicesStarted.countDown()
            if (voicesGate?.await(5, TimeUnit.SECONDS) == false) voicesGateTimedOut = true
            mutableSetOf(activeVoice)
        }

    /** Accepts the active voice. */
    override fun setVoice(voice: Voice?): Int {
        val accepted = voice == activeVoice
        return if (accepted) TextToSpeech.SUCCESS else TextToSpeech.ERROR
    }

    /** Accepts every utterance without synthesizing audio. */
    override fun speak(
        text: CharSequence?,
        queueMode: Int,
        params: Bundle?,
        utteranceId: String?,
    ): Int {
        callingThreads += Thread.currentThread()
        spokenIds += utteranceId
        events += utteranceId
        spokenRates += rate
        allSpoken.countDown()
        if (finishAtOnce) listener?.onDone(utteranceId)
        return TextToSpeech.SUCCESS
    }

    /** Opened when a framework stop holds the instance. */
    val stopStarted = CountDownLatch(1)

    /** When set, holds each framework stop, and with it the instance, until a test opens it. */
    @Volatile
    var stopGate: CountDownLatch? = null

    /** Records the stop without a framework connection, once no voice read holds the instance. */
    override fun stop(): Int =
        synchronized(instanceLock) {
            stopStarted.countDown()
            stopGate?.await(5, TimeUnit.SECONDS)
            events += "stop"
            TextToSpeech.SUCCESS
        }
}

/** A catalogue connection whose reads a test can count, hold, and change. */
internal class FakeCatalogue(
    @Volatile var voices: List<Voice>,
    private val gate: CountDownLatch? = null,
) : TtsVoiceCatalogue {
    val reads = AtomicInteger()
    val started = CountDownLatch(1)

    @Volatile
    var finished = false
        private set

    /** False when Android could have bound another engine for this catalogue, so it cannot vouch for a voice. */
    @Volatile
    var engineVerified = true

    /** Counts the read, then holds it on [gate] before listing [voices], unless the engine is unverified. */
    override fun read(): TtsVoiceRead {
        reads.incrementAndGet()
        started.countDown()
        gate?.await(5, TimeUnit.SECONDS)
        finished = true
        return if (engineVerified) TtsVoiceRead.Listed(voices) else TtsVoiceRead.EngineUnverified
    }
}

/**
 * Returns once [thread] is parked inside [method], an explicit checkpoint for background work that has no hook of its
 * own: it then waits there until another thread wakes it.
 */
internal fun awaitParkedIn(
    thread: Thread,
    method: String,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!(thread.state == Thread.State.WAITING && thread.stackTrace.any { it.methodName == method })) {
        check(System.nanoTime() < deadline) { "${thread.name} never parked in $method" }
        Thread.yield()
    }
}
