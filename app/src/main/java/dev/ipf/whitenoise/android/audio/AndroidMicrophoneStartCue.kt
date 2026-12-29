package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.ipf.whitenoise.android.BuildConfig
import java.util.concurrent.Executor
import java.util.concurrent.Executors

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
    private val output: Executor = cueThread(),
    private val sound: (ShortArray) -> Unit = ::soundOnce,
) : MicrophoneStartCue {
    private val providerSound = ProviderStartSoundWatch(audioManager)
    private val samples by lazy(MicrophoneStartCueTone::pcm16)

    override fun expectProviderSound() = providerSound.arm()

    override fun audibleNow(): Boolean = !streamSilenced() && !screenReaderSpeaking()

    /**
     * Opens the capture window before the sound is queued, so app-owned dictation is silent from the first sample
     * the cue could reach. A speech service that was heard making its own start sound keeps the only sound.
     */
    override fun play(afterProvider: Boolean): Boolean {
        val heldBack =
            when {
                afterProvider && providerSound.heard() -> "provider_sound"
                streamSilenced() -> "stream_silenced"
                screenReaderSpeaking() -> "screen_reader"
                else -> null
            }
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "start cue held_back=${heldBack ?: "no"} after_provider=$afterProvider")
        if (heldBack != null) return false
        window.open(elapsedRealtime())
        output.execute { runCatching { sound(samples) } }
        return true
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

        /** The one player of this process, so every recorder and dictation shares its thread and its window. */
        fun shared(context: Context): MicrophoneStartCue =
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

        /** How long the track is kept after the tone, for the output to finish playing it. */
        private const val RELEASE_AFTER_MILLIS = 300L

        /** One daemon thread, so building and releasing a track never runs on Main or a recorder thread. */
        private fun cueThread(): Executor =
            Executors.newSingleThreadExecutor { work ->
                Thread(work, "microphone-start-cue").apply { isDaemon = true }
            }

        /** Plays [samples] once through a static track and releases it when the tone has ended. */
        private fun soundOnce(samples: ShortArray) {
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
                Thread.sleep(MicrophoneStartCueTone.DURATION_MILLIS + RELEASE_AFTER_MILLIS)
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

/**
 * Notices a sound that starts while a speech service is getting ready.
 *
 * Some speech services play a start sound of their own. Android tells every app which players are active, without
 * saying whose they are, so a player that starts between the request and the service's ready signal is taken to be
 * that sound. Screen-reader speech is left out, and audio that was already playing is the baseline.
 */
internal class ProviderStartSoundWatch(
    private val audioManager: AudioManager,
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {
    private var callback: AudioManager.AudioPlaybackCallback? = null
    private var players = 0
    private var started = false
    private val expire = Runnable { disarm() }

    /** Starts a fresh watch from what is playing now. It ends by itself after [EXPIRE_MILLIS]. */
    @Synchronized
    fun arm() {
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, EXPIRE_MILLIS)
        started = false
        players = runCatching { audioManager.activePlaybackConfigurations }.getOrDefault(emptyList()).otherPlayers()
        if (callback != null) return
        val watching =
            object : AudioManager.AudioPlaybackCallback() {
                /** A player more than the last list had means something started to sound. */
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) = note(configs)
            }
        callback = watching
        runCatching { audioManager.registerAudioPlaybackCallback(watching, handler) }
    }

    /** Ends the watch and says whether a sound started during it. False when nothing was watching. */
    @Synchronized
    fun heard(): Boolean = started.also { disarm() }

    @Synchronized
    private fun note(configs: List<AudioPlaybackConfiguration>) {
        if (callback == null) return
        val now = configs.otherPlayers()
        if (now > players) started = true
        players = now
    }

    @Synchronized
    private fun disarm() {
        handler.removeCallbacks(expire)
        callback?.let { runCatching { audioManager.unregisterAudioPlaybackCallback(it) } }
        callback = null
        started = false
    }

    /** Players that are not a screen reader's, the only ones a speech service's start sound can be among. */
    private fun List<AudioPlaybackConfiguration>.otherPlayers(): Int =
        count {
            it.audioAttributes.usage != AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
        }

    private companion object {
        /** Longer than a speech service may take to become ready, so an abandoned start cannot watch for ever. */
        const val EXPIRE_MILLIS = 15_000L
    }
}
