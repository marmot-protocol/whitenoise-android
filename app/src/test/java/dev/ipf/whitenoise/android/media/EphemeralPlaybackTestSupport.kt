package dev.ipf.whitenoise.android.media

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.audio.RawVoicePlaybackPlayer
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackPlayer
import java.util.ArrayDeque
import java.util.concurrent.Executor

/** Builds a minimal encrypted attachment reference for ephemeral playback unit tests. */
internal fun ephemeralTestReference(
    mediaType: String,
    sourceEpoch: ULong = 1uL,
    ciphertextSha256: String = "",
): MediaAttachmentReferenceFfi =
    MediaAttachmentReferenceFfi(
        locators = emptyList(),
        ciphertextSha256 = ciphertextSha256,
        plaintextSha256 = "",
        nonceHex = "",
        fileName = "media",
        mediaType = mediaType,
        version = EncryptedMediaVersionFfi.V1,
        sourceEpoch = sourceEpoch,
        dim = null,
        thumbhash = null,
    )

/** Installs a test [VoicePlaybackPlayer.Factory] on [VoicePlaybackController]. */
internal fun installTestVoicePlayerFactory(factory: VoicePlaybackPlayer.Factory) {
    val field = VoicePlaybackController::class.java.getDeclaredField("playerFactory").apply { isAccessible = true }
    field.set(VoicePlaybackController, factory)
}

/** Restores [VoicePlaybackController]'s default production voice player factory. */
internal fun restoreDefaultTestVoicePlayerFactory() {
    val field = VoicePlaybackController::class.java.getDeclaredField("playerFactory").apply { isAccessible = true }
    field.set(VoicePlaybackController, RawVoicePlaybackPlayer.Factory)
}

/** Deterministic FIFO executor for controlling deferred purge-on-release timing in unit tests. */
internal class EphemeralTestQueuedExecutor : Executor {
    private val queue = ArrayDeque<Runnable>()

    /** Enqueues [command] without running it until [drain] is called. */
    override fun execute(command: Runnable) {
        synchronized(queue) { queue.addLast(command) }
    }

    /** Executes every queued deletion task in FIFO order. */
    fun drain() {
        while (true) {
            val next = synchronized(queue) { queue.pollFirst() } ?: break
            next.run()
        }
    }
}

/** Controllable [LifecycleOwner] for driving `ON_STOP`/`ON_START` transitions in Robolectric tests. */
internal class EphemeralTestLifecycleOwner(
    initial: Lifecycle.State,
) : LifecycleOwner {
    private val registry = LifecycleRegistry(this).apply { currentState = initial }
    override val lifecycle: Lifecycle get() = registry

    /** Moves this lifecycle owner to [state]. */
    fun moveTo(state: Lifecycle.State) {
        registry.currentState = state
    }
}

/** Minimal controllable [VoicePlaybackPlayer] double for ephemeral hold and expiry tests. */
internal class EphemeralTestFakeVoicePlayer : VoicePlaybackPlayer {
    private var playing = false
    private var onCompletion: ((VoicePlaybackPlayer) -> Unit)? = null

    override val isPlaying: Boolean get() = playing
    override val duration: Int = 5_000
    override val currentPosition: Int = 0

    /** Marks the fake voice player as actively playing. */
    override fun start() {
        playing = true
    }

    /** Marks the fake voice player as paused. */
    override fun pause() {
        playing = false
    }

    /** Marks the fake voice player as stopped. */
    override fun stop() {
        playing = false
    }

    /** Marks the fake voice player as released. */
    override fun release() {
        playing = false
    }

    /** No-op seek stub for the fake voice player. */
    override fun seekTo(positionMs: Int) = Unit

    /** No-op playback speed stub for the fake voice player. */
    override fun setSpeed(speed: Float) = Unit

    /** No-op volume stub for the fake voice player. */
    override fun setVolume(
        left: Float,
        right: Float,
    ) = Unit

    /** Registers the completion callback fired by [complete]. */
    override fun setOnCompletionListener(listener: (VoicePlaybackPlayer) -> Unit) {
        onCompletion = listener
    }

    /** No-op seek-completion listener stub. */
    override fun setOnSeekCompleteListener(listener: (VoicePlaybackPlayer) -> Unit) = Unit

    /** No-op error listener stub. */
    override fun setOnErrorListener(listener: (VoicePlaybackPlayer, Int, Int) -> Boolean) = Unit

    /** Simulates natural playback completion on this fake voice player. */
    fun complete() {
        playing = false
        onCompletion?.invoke(this)
    }
}

/** Minimal Media3 [SimpleBasePlayer] double for viewer resume and post-end replay unit tests. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class EphemeralTestFakeMedia3Player(
    private var initialPositionMs: Long,
    private val durationMs: Long,
    private val state: Int = Player.STATE_READY,
) : SimpleBasePlayer(android.os.Looper.getMainLooper()) {
    var lastSeekMs: Long? = null

    /** Publishes the configured playback state, position, and duration. */
    override fun getState(): State {
        val commands =
            Player.Commands
                .Builder()
                .addAllCommands()
                .build()
        val item =
            MediaItemData
                .Builder("clip")
                .setDurationUs(durationMs * 1_000L)
                .build()
        return State
            .Builder()
            .setAvailableCommands(commands)
            .setPlaybackState(state)
            .setContentPositionMs(initialPositionMs)
            .setPlaylist(listOf(item))
            .build()
    }

    /** Records [positionMs] and updates the player's reported position. */
    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        lastSeekMs = positionMs
        initialPositionMs = positionMs
        return Futures.immediateVoidFuture()
    }

    /** Accepts play-when-ready updates immediately. */
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> = Futures.immediateVoidFuture()

    /** Accepts prepare calls immediately. */
    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    /** Accepts stop calls immediately. */
    override fun handleStop(): ListenableFuture<*> = Futures.immediateVoidFuture()

    /** Accepts release calls immediately. */
    override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()

    /** Accepts video surface attachment from `PlayerView`. */
    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> = Futures.immediateVoidFuture()

    /** Accepts video surface detachment from `PlayerView`. */
    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> = Futures.immediateVoidFuture()
}
