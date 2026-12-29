package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Plays [MicrophoneStartCueTone] as a system sound.
 *
 * The usage is [AudioAttributes.USAGE_ASSISTANCE_SONIFICATION]. Android plays it on the system stream, which the
 * ringer mode silences in silent and vibrate mode and which Do Not Disturb silences unless the person allowed touch
 * sounds, so nothing here reads the ringer mode. It is routed like media, so a connected headset gets it and the
 * speaker does not. It asks for no audio focus, so it never ducks or stops a screen reader or the dictation itself.
 */
internal class AndroidMicrophoneStartCue(
    private val audioManager: AudioManager,
    private val window: MicrophoneStartCueWindow = microphoneStartCueWindow,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val background: Executor = cueThread(),
    private val tone: (ShortArray) -> Unit = ::playToTheEnd,
) : MicrophoneStartCue {
    private val sounding = AtomicBoolean(false)
    private val samples by lazy(MicrophoneStartCueTone::pcm16)

    override fun audibleNow(): Boolean = heldBack() == null

    override fun sound(): Boolean {
        if (!claim()) return false
        try {
            runCatching { tone(samples) }
        } finally {
            sounding.set(false)
        }
        return true
    }

    /**
     * Starts the cue for a caller on Main and returns at once. False means nothing will be played.
     *
     * Dictation that records for itself goes on capturing, so its samples are silenced from this moment until the
     * cue has left the speaker, however late the output starts.
     */
    fun soundWhileCaptureIsSilenced(): Boolean {
        if (!claim()) return false
        window.open(elapsedRealtime())
        val queued =
            runCatching {
                background.execute {
                    try {
                        runCatching { tone(samples) }
                    } finally {
                        endSilencedSound()
                    }
                }
            }
        if (queued.isFailure) endSilencedSound()
        return queued.isSuccess
    }

    /** Ends the capture stretch before another cue may start, so a new stretch is never cut short by this one. */
    private fun endSilencedSound() {
        window.close(elapsedRealtime())
        sounding.set(false)
    }

    /** Takes the one cue that may sound at a time. A cue asked for while another still sounds is dropped. */
    private fun claim(): Boolean {
        val heldBack = heldBack() ?: "already_sounding".takeUnless { sounding.compareAndSet(false, true) }
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "start cue held_back=${heldBack ?: "no"}")
        return heldBack == null
    }

    /** Why no cue should sound now, or null when one would be heard and would be true. */
    private fun heldBack(): String? =
        when {
            // Android hands a recorder silence while microphone access is off, so nothing is listening.
            audioManager.isMicrophoneMute -> "microphone_muted"
            streamSilenced() -> "stream_silenced"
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

        /** The one player of this process, so a recorder and a dictation can never sound two cues at once. */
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

        /** How long a tone may take to pass through the mixer before the wait for it is given up. */
        private const val PLAYBACK_LIMIT_MILLIS = 500L
        private const val PLAYBACK_POLL_MILLIS = 5L

        /**
         * How long the cue is taken to sound after its last sample went to the output: the output's own delay on
         * the way to the speaker, and the room's short tail.
         */
        private const val OUTPUT_TAIL_MILLIS = 120L

        /** One daemon thread, so a dictation's cue never builds or waits for a track on Main. */
        private fun cueThread(): Executor =
            Executors.newSingleThreadExecutor { work ->
                Thread(work, "microphone-start-cue").apply { isDaemon = true }
            }

        /**
         * Plays [samples] once through a static track and returns when the tone has left the speaker.
         *
         * The wait follows the track's own playback position, so an output that starts late is waited for and a
         * capture held meanwhile stays held.
         */
        private fun playToTheEnd(samples: ShortArray) {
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
                track.play()
                val playingAt = SystemClock.elapsedRealtime()
                val giveUpAt = playingAt + PLAYBACK_LIMIT_MILLIS
                while (track.playbackHeadPosition < samples.size && SystemClock.elapsedRealtime() < giveUpAt) {
                    Thread.sleep(PLAYBACK_POLL_MILLIS)
                }
                val mixedAt = SystemClock.elapsedRealtime()
                Thread.sleep(OUTPUT_TAIL_MILLIS)
                if (BuildConfig.DEBUG) {
                    Log.d(LOG_TAG, "start cue setup_ms=${playingAt - askedAt} mixed_ms=${mixedAt - playingAt}")
                }
            } finally {
                track.release()
            }
        }
    }
}

/** A screen reader speaks with the accessibility usage. Its own short sounds are sonification and do not count. */
internal val AudioAttributes.isScreenReaderSpeech: Boolean
    get() =
        usage == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY &&
            contentType != AudioAttributes.CONTENT_TYPE_SONIFICATION
