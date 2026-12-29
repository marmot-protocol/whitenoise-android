package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** What a cue's player is told: when it must have started by, and whether it was stopped meanwhile. */
internal class MicrophoneStartCueRun(
    private val startByMillis: Long,
    private val elapsedRealtime: () -> Long,
) {
    private val stopped = AtomicBoolean(false)

    /** Ends the cue: one that has not started never does, and one that sounds is cut off. */
    fun stop() = stopped.set(true)

    /** Whether the cue was stopped, by its dictation ending or moving on. */
    fun stopped(): Boolean = stopped.get()

    /** Whether the cue may still start: not stopped, and not later than the bound after listening began. */
    fun mayStart(): Boolean = !stopped() && elapsedRealtime() <= startByMillis
}

/**
 * Plays [MicrophoneStartCueTone] as a system sound when a dictation starts to listen.
 *
 * The usage is [AudioAttributes.USAGE_ASSISTANCE_SONIFICATION]. Android plays it on the system stream, which the
 * ringer mode silences in silent and vibrate mode and which Do Not Disturb silences unless the person allowed touch
 * sounds, so nothing here reads the ringer mode. It asks for no audio focus, so it never ducks or stops a screen
 * reader or the dictation itself.
 *
 * A cue belongs to the moment listening began. One that cannot start within [START_BOUND_MILLIS] of it is dropped,
 * and one whose dictation ends is stopped, so a late cue never sounds into whatever uses the microphone next.
 */
internal class AndroidMicrophoneStartCue(
    private val audioManager: AudioManager,
    private val window: MicrophoneStartCueWindow = microphoneStartCueWindow,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val background: Executor = cueThread(),
    private val tone: (ShortArray, MicrophoneStartCueRun) -> Unit = ::playToTheEnd,
) {
    private val sounding = AtomicBoolean(false)
    private val samples by lazy(MicrophoneStartCueTone::pcm16)

    /**
     * Starts the cue for a caller on Main and returns at once with the way to stop it. Null means nothing will be
     * played.
     *
     * Dictation that records for itself goes on capturing, so its samples are silenced from this moment until the
     * cue is over.
     */
    fun start(): (() -> Unit)? {
        if (!claim()) return null
        val askedAt = elapsedRealtime()
        val run = MicrophoneStartCueRun(askedAt + START_BOUND_MILLIS, elapsedRealtime)
        window.open(askedAt)
        val queued =
            runCatching {
                background.execute {
                    try {
                        if (run.mayStart()) runCatching { tone(samples, run) } else logDropped()
                    } finally {
                        end()
                    }
                }
            }
        if (queued.isFailure) end()
        return run::stop.takeIf { queued.isSuccess }
    }

    /** Ends the capture stretch before another cue may start, so a new stretch is never cut short by this one. */
    private fun end() {
        window.close(elapsedRealtime())
        sounding.set(false)
    }

    /** Takes the one cue that may sound at a time. A cue asked for while another still sounds is dropped. */
    private fun claim(): Boolean {
        val heldBack = heldBack() ?: "already_sounding".takeUnless { sounding.compareAndSet(false, true) }
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "start cue held_back=${heldBack ?: "no"}")
        return heldBack == null
    }

    /** Why no cue should sound now, or null when one would be heard. */
    private fun heldBack(): String? =
        when {
            streamSilenced() -> "stream_silenced"
            // With microphone access turned off nothing is listening, so nothing says it is.
            audioManager.isMicrophoneMute -> "microphone_muted"
            screenReaderSpeaking() -> "screen_reader"
            else -> null
        }

    /** The system's own verdict on the cue's stream, which the ringer mode mutes in silent and vibrate mode. */
    private fun streamSilenced(): Boolean {
        val stream = attributes.volumeControlStream
        return audioManager.isStreamMute(stream) || audioManager.getStreamVolume(stream) == 0
    }

    /** Screen-reader speech says what the cue would, and must stay intelligible, so the cue yields to it. */
    private fun screenReaderSpeaking(): Boolean =
        runCatching { audioManager.activePlaybackConfigurations }
            .getOrDefault(emptyList())
            .any { it.audioAttributes.isScreenReaderSpeech }

    companion object {
        @Volatile
        private var shared: AndroidMicrophoneStartCue? = null

        /** The one player of this process, so two dictation platforms can never sound two cues at once. */
        fun shared(context: Context): AndroidMicrophoneStartCue =
            shared ?: synchronized(this) {
                shared ?: AndroidMicrophoneStartCue(
                    context.applicationContext.getSystemService(AudioManager::class.java),
                ).also { shared = it }
            }

        internal val attributes: AudioAttributes =
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

        private const val LOG_TAG = "WNMicCue"

        /** How long after listening began a cue may still start. A later one would no longer mark that moment. */
        internal const val START_BOUND_MILLIS = 250L

        /** How long a started tone may take to be presented before the wait for it is given up. */
        internal const val PLAYBACK_LIMIT_MILLIS = 500L
        private const val PLAYBACK_POLL_MILLIS = 5L

        /** How long the cue is taken to sound after its last sample was presented: the room's short tail. */
        internal const val OUTPUT_TAIL_MILLIS = 120L

        private const val NANOS_PER_SECOND = 1_000_000_000L

        /**
         * The frame the output presents at [nowNanos], from its last timestamp ([stampFrame] at [stampNanos]) and
         * the sample rate. A timestamp from the future counts as taken now.
         */
        internal fun presentedFrame(
            stampFrame: Long,
            stampNanos: Long,
            nowNanos: Long,
            sampleRateHz: Int,
        ): Long = stampFrame + (nowNanos - stampNanos).coerceAtLeast(0L) * sampleRateHz / NANOS_PER_SECOND

        /** One daemon thread, so a dictation's cue never builds or waits for a track on Main. */
        private fun cueThread(): Executor =
            Executors.newSingleThreadExecutor { work ->
                Thread(work, "microphone-start-cue").apply { isDaemon = true }
            }

        /** Says in debug builds that a cue was dropped because it could not start in time or was stopped. */
        private fun logDropped() {
            if (BuildConfig.DEBUG) Log.d(LOG_TAG, "start cue dropped=late_or_stopped")
        }

        /**
         * Plays [samples] once through a static track and returns when the tone is over.
         *
         * The track is built first, and the tone starts only if [run] still allows it then. The wait follows what
         * the output reports as presented, so an output that plays late is waited for and the capture silenced
         * meanwhile stays silenced. A stopped run cuts the tone off at once.
         */
        private fun playToTheEnd(
            samples: ShortArray,
            run: MicrophoneStartCueRun,
        ) {
            val askedAt = SystemClock.elapsedRealtime()
            val track =
                AudioTrack
                    .Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(MicrophoneStartCueTone.SAMPLE_RATE_HZ)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    ).setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
                    .build()
            try {
                track.write(samples, 0, samples.size)
                if (!run.mayStart()) return logDropped()
                track.play()
                val playingAt = SystemClock.elapsedRealtime()
                val giveUpAt = playingAt + PLAYBACK_LIMIT_MILLIS
                while (!run.stopped() && !track.presented(samples.size) && SystemClock.elapsedRealtime() < giveUpAt) {
                    Thread.sleep(PLAYBACK_POLL_MILLIS)
                }
                val presentedAt = SystemClock.elapsedRealtime()
                if (run.stopped()) track.pause() else Thread.sleep(OUTPUT_TAIL_MILLIS)
                if (BuildConfig.DEBUG) {
                    val timing = "setup_ms=${playingAt - askedAt} presented_ms=${presentedAt - playingAt}"
                    Log.d(LOG_TAG, "start cue $timing stopped=${run.stopped()}")
                }
            } finally {
                track.release()
            }
        }

        /**
         * Whether the output has presented [frames] frames of this track.
         *
         * The output's own timestamp says which frame was presented when, and the position now follows from it at
         * the sample rate. An output that gives no timestamp is judged by what the mixer has taken.
         */
        private fun AudioTrack.presented(frames: Int): Boolean {
            if (playbackHeadPosition < frames) return false
            val stamp = AudioTimestamp()
            if (!getTimestamp(stamp)) return true
            return presentedFrame(stamp.framePosition, stamp.nanoTime, System.nanoTime(), sampleRate) >= frames
        }
    }
}

/** A screen reader speaks with the accessibility usage. Its own short sounds are sonification and do not count. */
internal val AudioAttributes.isScreenReaderSpeech: Boolean
    get() =
        usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY &&
            contentType != AudioAttributes.CONTENT_TYPE_SONIFICATION
