package dev.ipf.whitenoise.android.audio

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Dictation hands a paused voice clip back only to the exact player it interrupted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoicePlaybackDictationResumeTest {
    /** Restores the shared controller so later fixtures start from an idle player and the default factory. */
    @After
    fun tearDown() {
        VoicePlaybackController.stop()
        setControllerField("playerFactory", RawVoicePlaybackPlayer.Factory)
    }

    /** Dictation restarts only its own paused clip on the retained player, and rejects every other interruption. */
    @Test
    fun dictationResumeRestartsOnlyTheSamePausedClipOnItsRetainedPlayer() {
        VoicePlaybackController.attach(RuntimeEnvironment.getApplication())
        val mediaPlayer = StartCountingPlayer()
        setControllerField("player", mediaPlayer)
        setControllerField("currentKey", VOICE_KEY)
        setPlaybackState(VoicePlaybackController.PlaybackState(key = VOICE_KEY, isPlaying = true))
        var preparations = 0
        setControllerField(
            "playerFactory",
            VoicePlaybackPlayer.Factory { _, _ ->
                preparations += 1
                StartCountingPlayer()
            },
        )
        val interruption = checkNotNull(VoicePlaybackController.pauseForInterruption())
        val paused = VoicePlaybackController.state.value

        val replacedPlayer = interruption.copy(playerToken = StartCountingPlayer())
        assertFalse("another player's token", VoicePlaybackController.resumeInterrupted(replacedPlayer))
        setPlaybackState(paused.copy(key = "other-key"))
        assertFalse("another clip in the paused state", VoicePlaybackController.resumeInterrupted(interruption))
        setPlaybackState(paused)
        setControllerField("currentKey", "other-key")
        assertFalse("another clip owns the player", VoicePlaybackController.resumeInterrupted(interruption))
        setControllerField("currentKey", VOICE_KEY)
        setPlaybackState(paused.copy(isPlaying = true))
        assertFalse("playback already resumed", VoicePlaybackController.resumeInterrupted(interruption))
        setPlaybackState(paused)
        assertEquals(0, mediaPlayer.startCount)

        assertTrue("its own interruption", VoicePlaybackController.resumeInterrupted(interruption))
        assertEquals(1, mediaPlayer.startCount)
        assertSame(mediaPlayer, controllerField("player"))
        assertEquals("resume must not prepare the clip again", 0, preparations)
        assertTrue(VoicePlaybackController.state.value.isPlaying)
    }

    private companion object {
        const val VOICE_KEY = "voice-key"
    }
}

/** A retained player that counts starts and follows pause and stop. */
private class StartCountingPlayer : VoicePlaybackPlayer {
    var startCount = 0
        private set
    private var playing = true

    override val isPlaying: Boolean get() = playing
    override val duration: Int get() = 0
    override val currentPosition: Int get() = 0

    override fun start() {
        startCount += 1
        playing = true
    }

    override fun pause() {
        playing = false
    }

    override fun stop() {
        playing = false
    }

    override fun release() = Unit

    override fun seekTo(positionMs: Int) = Unit

    override fun setSpeed(speed: Float) = Unit

    override fun setVolume(
        left: Float,
        right: Float,
    ) = Unit

    override fun setOnCompletionListener(listener: (VoicePlaybackPlayer) -> Unit) = Unit

    override fun setOnSeekCompleteListener(listener: (VoicePlaybackPlayer) -> Unit) = Unit

    override fun setOnErrorListener(listener: (VoicePlaybackPlayer, Int, Int) -> Boolean) = Unit
}

/** Reads private controller ownership for assertions. */
private fun controllerField(name: String): Any? {
    val field = VoicePlaybackController::class.java.getDeclaredField(name)
    field.isAccessible = true
    return field.get(VoicePlaybackController)
}

/** Sets a controller fixture field before exercising the production boundary. */
private fun setControllerField(
    name: String,
    value: Any?,
) {
    val field = VoicePlaybackController::class.java.getDeclaredField(name)
    field.isAccessible = true
    field.set(VoicePlaybackController, value)
}

/** Publishes a controlled session through the controller state flow. */
@Suppress("UNCHECKED_CAST")
private fun setPlaybackState(state: VoicePlaybackController.PlaybackState) {
    val field = VoicePlaybackController::class.java.getDeclaredField("_state")
    field.isAccessible = true
    (field.get(VoicePlaybackController) as MutableStateFlow<VoicePlaybackController.PlaybackState>).value = state
}
