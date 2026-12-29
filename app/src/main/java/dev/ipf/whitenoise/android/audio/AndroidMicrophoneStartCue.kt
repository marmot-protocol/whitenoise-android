package dev.ipf.whitenoise.android.audio

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityManager
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.media.sandbox.fallbackPresentationLatencyMs
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a cue's player is told: when it must have started by, and whether it was stopped meanwhile.
 *
 * The last decision to start and the start itself are one step that [stop] cannot fall into, and [stop] cuts a
 * sounding tone off before it returns. Whoever stops a cue can therefore hand the microphone on right after.
 */
internal class MicrophoneStartCueRun(
    private val startByMillis: Long,
    private val elapsedRealtime: () -> Long,
) {
    private var stopped = false
    private var cutOff: (() -> Unit)? = null

    /**
     * Ends the cue: one that has not started never does, and one that sounds is cut off before this returns.
     */
    @Synchronized
    fun stop() {
        stopped = true
        cutOff?.let { runCatching(it) }
        cutOff = null
    }

    /** Whether the cue was stopped, by its dictation ending or moving on. */
    @Synchronized
    fun stopped(): Boolean = stopped

    /** Whether the cue may still start: not stopped, and not later than the bound after listening began. */
    @Synchronized
    fun mayStart(): Boolean = !stopped && elapsedRealtime() <= startByMillis

    /**
     * Starts the tone with [play] if the cue may still start, and keeps [cutOff] for a later [stop].
     *
     * A [stop] that arrives meanwhile waits for this to return and then cuts the tone off, so no stop can fall
     * between the decision and the start. False means the cue was dropped and nothing was played.
     */
    @Synchronized
    fun startIfAllowed(
        play: () -> Unit,
        cutOff: () -> Unit,
    ): Boolean {
        if (!mayStart()) return false
        play()
        this.cutOff = cutOff
        return true
    }

    /** Says the player is done with its output, so a later [stop] has nothing left to cut off. */
    @Synchronized
    fun ended() {
        cutOff = null
    }
}

/** What an output said about a playing tone at one moment. A null [stampFrame] means it gave no timestamp. */
internal data class MicrophoneStartCueOutput(
    val headFrames: Long,
    val stampFrame: Long?,
    val stampNanos: Long,
    val nowNanos: Long,
    val playedForMillis: Long,
)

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
 *
 * With a screen reader turned on no cue plays at all: it announces the new status itself, and that speech can
 * begin at any moment after listening started.
 */
internal class AndroidMicrophoneStartCue(
    private val audioManager: AudioManager,
    private val spokenFeedbackOn: () -> Boolean = { false },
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
            spokenFeedbackOn() || screenReaderSpeaking() -> "screen_reader"
            else -> null
        }

    /** The system's own verdict on the cue's stream, which the ringer mode mutes in silent and vibrate mode. */
    private fun streamSilenced(): Boolean {
        val stream = attributes.volumeControlStream
        return audioManager.isStreamMute(stream) || audioManager.getStreamVolume(stream) == 0
    }

    /** Accessibility speech from a service that is not a screen reader must stay intelligible too. */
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
                val app = context.applicationContext
                shared ?: AndroidMicrophoneStartCue(
                    audioManager = app.getSystemService(AudioManager::class.java),
                    spokenFeedbackOn = app::spokenFeedbackServiceOn,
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
        private const val MILLIS_PER_SECOND = 1_000L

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
         * meanwhile stays silenced. A stopped run has cut the tone off already.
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
                if (!run.startIfAllowed(play = track::play, cutOff = track::pause)) return logDropped()
                val playingAt = SystemClock.elapsedRealtime()
                val giveUpAt = playingAt + PLAYBACK_LIMIT_MILLIS
                val routeLatency = fallbackPresentationLatencyMs(runCatching { track.routedDevice?.type }.getOrNull())
                while (!run.stopped() && SystemClock.elapsedRealtime() < giveUpAt) {
                    val output = track.output(SystemClock.elapsedRealtime() - playingAt)
                    if (presented(output, samples.size, track.sampleRate, routeLatency)) break
                    Thread.sleep(PLAYBACK_POLL_MILLIS)
                }
                val presentedAt = SystemClock.elapsedRealtime()
                if (!run.stopped()) Thread.sleep(OUTPUT_TAIL_MILLIS)
                if (BuildConfig.DEBUG) {
                    val timing = "setup_ms=${playingAt - askedAt} presented_ms=${presentedAt - playingAt}"
                    Log.d(LOG_TAG, "start cue $timing route_latency_ms=$routeLatency stopped=${run.stopped()}")
                }
            } finally {
                run.ended()
                track.release()
            }
        }

        /** Reads what the output says now about a tone that has played for [playedForMillis]. */
        private fun AudioTrack.output(playedForMillis: Long): MicrophoneStartCueOutput {
            val stamp = AudioTimestamp()
            val stamped = getTimestamp(stamp)
            return MicrophoneStartCueOutput(
                headFrames = playbackHeadPosition.toLong(),
                stampFrame = stamp.framePosition.takeIf { stamped },
                stampNanos = stamp.nanoTime,
                nowNanos = System.nanoTime(),
                playedForMillis = playedForMillis,
            )
        }

        /**
         * Whether the output has presented all [frames] frames of the tone.
         *
         * The mixer must have taken them all first. Then the output's own timestamp decides: it says which frame is
         * presented when, also when that moment is still ahead, and the frame presented now follows from it at the
         * sample rate. An output that gives no timestamp is given the tone's length plus [routeLatencyMillis],
         * the wait this app assumes for such a route.
         */
        internal fun presented(
            output: MicrophoneStartCueOutput,
            frames: Int,
            sampleRateHz: Int,
            routeLatencyMillis: Long,
        ): Boolean {
            if (output.headFrames < frames) return false
            val stampFrame =
                output.stampFrame
                    ?: return output.playedForMillis >= frames * MILLIS_PER_SECOND / sampleRateHz + routeLatencyMillis
            val sinceStampNanos = output.nowNanos - output.stampNanos
            return stampFrame + sinceStampNanos * sampleRateHz / NANOS_PER_SECOND >= frames
        }
    }
}

/** Whether a screen reader or another service that speaks the screen is turned on. */
internal fun Context.spokenFeedbackServiceOn(): Boolean =
    runCatching {
        getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
            .orEmpty()
            .isNotEmpty()
    }.getOrDefault(false)

/** A screen reader speaks with the accessibility usage. Its own short sounds are sonification and do not count. */
internal val AudioAttributes.isScreenReaderSpeech: Boolean
    get() =
        usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY &&
            contentType != AudioAttributes.CONTENT_TYPE_SONIFICATION
