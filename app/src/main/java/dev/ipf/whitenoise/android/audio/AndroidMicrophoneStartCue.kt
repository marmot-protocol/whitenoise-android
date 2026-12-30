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
    private val onStart: () -> Unit = {},
) {
    private var stopped = false
    private var started = false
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

    /** Whether the tone was started, which is when the capture began to be silenced for it. */
    @Synchronized
    fun started(): Boolean = started

    /**
     * Starts the tone with [play] if the cue may still start, and keeps [cutOff] for a later [stop].
     *
     * The capture is silenced from this moment only, so a cue that is dropped has taken nothing from the
     * recording. A [stop] that arrives meanwhile waits for this to return and then cuts the tone off, so no stop
     * can fall between the decision and the start. False means the cue was dropped and nothing was played.
     */
    @Synchronized
    fun startIfAllowed(
        play: () -> Unit,
        cutOff: () -> Unit,
    ): Boolean {
        if (!mayStart()) return false
        onStart()
        started = true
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

/**
 * What an output said about a playing tone at one moment.
 *
 * A null [sinceMixerTookAllMillis] means the mixer has not taken the whole tone yet, and a null [stampFrame] means
 * the output gave no timestamp.
 */
internal data class MicrophoneStartCueOutput(
    val sinceMixerTookAllMillis: Long?,
    val stampFrame: Long?,
    val stampNanos: Long,
    val nowNanos: Long,
)

/**
 * Follows one started tone, [frames] long, until the output has presented what was played of it.
 *
 * The wait has two parts, and each has its own limit. The mixer gets
 * [AndroidMicrophoneStartCue.PLAYBACK_LIMIT_MILLIS] from [playingAtMillis] to take the whole tone, and a tone it has
 * not taken by then is cut off. What the mixer took is then waited for until the output has presented it, for at
 * most [AndroidMicrophoneStartCue.PRESENTATION_LIMIT_MILLIS]. A slow mixer therefore never shortens the time the
 * route needs, and the capture stays silenced and the cue stoppable until the tone has left the output.
 */
internal class MicrophoneStartCueWait(
    private val playingAtMillis: Long,
    private val frames: Int,
    private val sampleRateHz: Int,
    private val routeLatencyMillis: Long,
) {
    private var mixerDoneAtMillis: Long? = null

    /** Whether the mixer ran out of time, so that the rest of the tone must not be played any more. */
    var cutOff = false
        private set

    /**
     * Whether the tone has left the output at [nowMillis], given how many frames the mixer has taken by then.
     *
     * [output] reads what the output reports, for a tone whose last frame the mixer took the given time ago. A tone
     * that was cut off reports nothing more about its end, so its taken part is given the route's latency.
     */
    fun over(
        nowMillis: Long,
        framesTaken: Int,
        output: (sinceMixerTookAllMillis: Long) -> MicrophoneStartCueOutput,
    ): Boolean {
        if (mixerDoneAtMillis == null) {
            val late = nowMillis - playingAtMillis >= AndroidMicrophoneStartCue.PLAYBACK_LIMIT_MILLIS
            cutOff = framesTaken < frames && late
            if (cutOff || framesTaken >= frames) mixerDoneAtMillis = nowMillis
        }
        val sinceMixerDone = nowMillis - (mixerDoneAtMillis ?: return false)
        return when {
            cutOff -> sinceMixerDone >= routeLatencyMillis
            sinceMixerDone >= AndroidMicrophoneStartCue.PRESENTATION_LIMIT_MILLIS -> true
            else ->
                AndroidMicrophoneStartCue.presented(output(sinceMixerDone), frames, sampleRateHz, routeLatencyMillis)
        }
    }

    /**
     * How long the capture stays silenced after the wait, for a tone that was [stopped] or that played out.
     *
     * A stop before the mixer finishes leaves a full route delay. Once the last frame has reached the mixer,
     * count only the remaining delay at [nowMillis], even if the track was paused during presentation.
     */
    fun tailMillis(
        stopped: Boolean,
        nowMillis: Long,
    ): Long {
        val tail = AndroidMicrophoneStartCue.OUTPUT_TAIL_MILLIS
        if (!stopped) return tail
        val elapsed = nowMillis - (mixerDoneAtMillis ?: nowMillis)
        return tail + (routeLatencyMillis - elapsed).coerceAtLeast(0L)
    }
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
     * Dictation that records for itself goes on capturing, so its samples are silenced from the moment the tone
     * is started until the cue is over. A cue that is dropped before that silences nothing.
     *
     * [startByMillis] is the last moment the tone may start. It is read before any check here, so slow checks drop
     * the cue instead of extending its window. A caller that knows when listening began passes that deadline.
     */
    fun start(startByMillis: Long = elapsedRealtime() + START_BOUND_MILLIS): (() -> Unit)? {
        if (elapsedRealtime() > startByMillis) {
            logDropped()
            return null
        }
        if (!claim()) return null
        val run = MicrophoneStartCueRun(startByMillis, elapsedRealtime) { window.open(elapsedRealtime()) }
        val queued =
            runCatching {
                background.execute {
                    try {
                        if (run.mayStart()) runCatching { tone(samples, run) } else logDropped()
                    } finally {
                        end(run)
                    }
                }
            }
        if (queued.isFailure) end(run)
        return run::stop.takeIf { queued.isSuccess }
    }

    /** Ends the capture stretch [run] opened before another cue may start, so no new stretch is cut short. */
    private fun end(run: MicrophoneStartCueRun) {
        if (run.started()) window.close(elapsedRealtime())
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

        /** How long the mixer may take to take a started tone. What it has not taken by then is cut off. */
        internal const val PLAYBACK_LIMIT_MILLIS = 500L

        /**
         * How long the output may take to present a tone the mixer has taken, longer than the latency this app
         * assumes for any route. An output whose timestamps never reach the tone's end is taken as done then.
         */
        internal const val PRESENTATION_LIMIT_MILLIS = 350L
        private const val PLAYBACK_POLL_MILLIS = 5L

        /** How long the cue is taken to sound after its last sample was presented: the room's short tail. */
        internal const val OUTPUT_TAIL_MILLIS = 120L

        private const val NANOS_PER_SECOND = 1_000_000_000L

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
         * meanwhile stays silenced. [MicrophoneStartCueWait] bounds it, and a tone the mixer does not take in time
         * is paused. A stopped run has cut the tone off already, and the capture stays silenced while what the
         * mixer took of it still plays. This waits on the cue's own thread, so a stop still returns at once.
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
                val routeLatency = fallbackPresentationLatencyMs(runCatching { track.routedDevice?.type }.getOrNull())
                val wait = MicrophoneStartCueWait(playingAt, samples.size, track.sampleRate, routeLatency)
                var cutOff = false
                var over = false
                while (!run.stopped()) {
                    over = wait.over(SystemClock.elapsedRealtime(), track.playbackHeadPosition) { track.output(it) }
                    // The mixer ran out of time. Nothing more of the tone may start once its wait is over.
                    if (wait.cutOff && !cutOff) cutOff = runCatching { track.pause() }.isSuccess
                    if (over) break
                    Thread.sleep(PLAYBACK_POLL_MILLIS)
                }
                val presentedAt = SystemClock.elapsedRealtime()
                Thread.sleep(wait.tailMillis(stopped = !over, nowMillis = presentedAt))
                if (BuildConfig.DEBUG) {
                    val timing = "setup_ms=${playingAt - askedAt} presented_ms=${presentedAt - playingAt}"
                    val end = "cut_off=${wait.cutOff} stopped=${run.stopped()}"
                    Log.d(LOG_TAG, "start cue $timing route_latency_ms=$routeLatency $end")
                }
            } finally {
                run.ended()
                track.release()
            }
        }

        /** Reads what the output says now about a tone the mixer took all of [sinceMixerTookAllMillis] ago. */
        private fun AudioTrack.output(sinceMixerTookAllMillis: Long): MicrophoneStartCueOutput {
            val stamp = AudioTimestamp()
            val stamped = getTimestamp(stamp)
            return MicrophoneStartCueOutput(
                sinceMixerTookAllMillis = sinceMixerTookAllMillis,
                stampFrame = stamp.framePosition.takeIf { stamped },
                stampNanos = stamp.nanoTime,
                nowNanos = System.nanoTime(),
            )
        }

        /**
         * Whether the output has presented all [frames] frames of the tone.
         *
         * The mixer must have taken them all first. Then the output's own timestamp decides: it says which frame is
         * presented when, also when that moment is still ahead, and the frame presented now follows from it at the
         * sample rate. An output that gives no timestamp is given [routeLatencyMillis] from the moment the mixer
         * took the last frame, the wait this app assumes for such a route.
         */
        internal fun presented(
            output: MicrophoneStartCueOutput,
            frames: Int,
            sampleRateHz: Int,
            routeLatencyMillis: Long,
        ): Boolean {
            val sinceMixerTookAll = output.sinceMixerTookAllMillis ?: return false
            val stampFrame = output.stampFrame ?: return sinceMixerTookAll >= routeLatencyMillis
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

/**
 * Starts [cue] for listening that began at [listeningAtElapsedMillis], if [access] grants the microphone.
 *
 * The cue's start deadline counts from that moment, so time spent on the access check, the cue's admission and
 * the track's startup all come out of the same 250 ms, and a cue that cannot start inside it neither sounds nor
 * silences the capture.
 */
internal fun startListeningCue(
    listeningAtElapsedMillis: Long,
    access: () -> ConversationDictationMicrophoneAccess,
    cue: AndroidMicrophoneStartCue,
): (() -> Unit)? {
    // One deadline from listening readiness covers this check, the cue's admission and its final start.
    val startBy = listeningAtElapsedMillis + AndroidMicrophoneStartCue.START_BOUND_MILLIS
    if (access() != ConversationDictationMicrophoneAccess.Granted) return null
    return cue.start(startBy)
}
