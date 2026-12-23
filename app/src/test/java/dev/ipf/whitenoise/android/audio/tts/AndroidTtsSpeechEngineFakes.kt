package dev.ipf.whitenoise.android.audio.tts

import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.audio.opensWithinHangGuard
import org.robolectric.RuntimeEnvironment
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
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

    /** Voice-list reads on this connection, which Android also makes to answer a current-voice call. */
    @Volatile
    var listReads = 0
        private set

    /** When set, what the voice list holds instead of the active voice alone. */
    @Volatile
    var listedVoices: Set<Voice>? = null

    /** Runs once, after the next voice list is taken, to act right after a check has read the voice. */
    @Volatile
    var afterNextListRead: (() -> Unit)? = null

    @Volatile
    var rateWrites = 0
        private set
    private var rate = 1f

    /** Held across a voice read and a stop, as Android runs one call at a time per instance. */
    private val instanceLock = Any()

    /** The queue's listener, so a test can end an utterance. */
    @Volatile
    var listener: UtteranceProgressListener? = null
        private set

    /** When true, each accepted utterance ends at once on a callback thread, as Android's binder callbacks do. */
    @Volatile
    var finishAtOnce = true

    /** Delivers fake utterance callbacks off [speak]'s thread, matching Android's oneway binder contract. */
    private val callbacks =
        ThreadPoolExecutor(0, 1, 5L, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "tts-fake-callback").apply { isDaemon = true }
        }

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
            lookupGate?.awaitSignal()
            lookupFinished = true
            activeVoice
        }

    /** Records the rate the next utterance uses, optionally blocking while a test acts. */
    override fun setSpeechRate(speechRate: Float): Int {
        rateWrites++
        rateStarted.countDown()
        rateGate?.awaitSignal()
        rate = speechRate
        return TextToSpeech.SUCCESS
    }

    /** Opened by the next language change, before it waits for the instance. */
    @Volatile
    var languageStarted = CountDownLatch(1)

    /** Answers a language change with [languageStatus], once no voice read holds the instance. */
    override fun setLanguage(locale: Locale?): Int {
        languageStarted.countDown()
        return synchronized(instanceLock) { languageStatus }
    }

    /**
     * Offers [listedVoices] or the active voice, holding the instance like Android, optionally on [voicesGate], then
     * runs [afterNextListRead] once.
     */
    override fun getVoices(): MutableSet<Voice> =
        synchronized(instanceLock) {
            listReads++
            voicesStarted.countDown()
            if (voicesGate?.opensWithinHangGuard() == false) voicesGateTimedOut = true
            val listed = listedVoices?.toMutableSet() ?: mutableSetOf(activeVoice)
            afterNextListRead?.also { afterNextListRead = null }?.invoke()
            listed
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
        if (finishAtOnce && listener != null) {
            callbacks.execute { listener?.onDone(utteranceId) }
        }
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
            stopGate?.awaitSignal()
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
    val warmUps = AtomicInteger()
    val started = CountDownLatch(1)

    @Volatile
    var finished = false
        private set

    /** False when Android could have bound another engine for this catalogue, so it cannot vouch for a voice. */
    @Volatile
    var engineVerified = true

    /** Counts pre-warm invocations without performing a voice catalogue read. */
    override fun warmUp() {
        warmUps.incrementAndGet()
    }

    /** Counts the read, then holds it on [gate] before listing [voices], unless the engine is unverified. */
    override fun read(): TtsVoiceRead {
        reads.incrementAndGet()
        started.countDown()
        gate?.awaitSignal()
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
    awaitCondition("${thread.name} never parked in $method") {
        thread.state == Thread.State.WAITING && thread.stackTrace.any { it.methodName == method }
    }
}
