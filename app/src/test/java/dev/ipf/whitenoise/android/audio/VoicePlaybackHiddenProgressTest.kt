package dev.ipf.whitenoise.android.audio

import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

private const val OWNER = "conversation"

/** A voice note plays on while the app is hidden, but its displayed position is read only while it is visible. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoicePlaybackHiddenProgressTest {
    private val players = mutableListOf<ClockedVoicePlayer>()

    /** Plays through fake players on an idle controller. */
    @Before
    fun attach() {
        VoicePlaybackController.stop()
        VoicePlaybackController.attach(RuntimeEnvironment.getApplication())
        VoicePlaybackController.noisyRoutes = NoisyAudioRouteRegistrar.None
        VoicePlaybackController.appVisible.value = true
        useFactory { _, _ -> ClockedVoicePlayer().also(players::add) }
    }

    /** Restores the shared controller for later fixtures. */
    @After
    fun restore() {
        VoicePlaybackController.stop()
        VoicePlaybackController.appVisible.value = true
        useFactory(RawVoicePlaybackPlayer.Factory)
    }

    /** Hiding the app stops the reads and leaves the sound alone; returning shows the exact place at once. */
    @Test
    fun hiddenAppStopsReadingThePositionUntilItReturns() {
        val player = play("first")
        pass(1_000)
        assertTrue("a visible app follows the position", player.positionReads > 10)

        VoicePlaybackController.appVisible.value = false
        pass(100)
        val reads = player.positionReads
        pass(60_000)
        assertEquals("a hidden app does not read the position", reads, player.positionReads)
        assertTrue(player.isPlaying)
        assertEquals("nothing touched the player", 1, player.starts)
        assertTrue(VoicePlaybackController.state.value.isPlaying)

        VoicePlaybackController.appVisible.value = true
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(player.positionMs, VoicePlaybackController.state.value.positionMs)
        pass(1_000)
        assertTrue("the position moves again", VoicePlaybackController.state.value.positionMs > 61_500)
    }

    /** Pausing while hidden publishes the exact place, and returning starts no new reads. */
    @Test
    fun pausingWhileHiddenKeepsTheExactPosition() {
        val player = play("first")
        VoicePlaybackController.appVisible.value = false
        pass(30_000)
        VoicePlaybackController.pause()
        assertEquals(player.positionMs, VoicePlaybackController.state.value.positionMs)
        assertFalse(VoicePlaybackController.state.value.isPlaying)

        val reads = player.positionReads
        VoicePlaybackController.appVisible.value = true
        pass(1_000)
        assertEquals(reads, player.positionReads)
        assertEquals(player.positionMs, VoicePlaybackController.state.value.positionMs)
    }

    /** A jump made while hidden starts from the place the note has really reached. */
    @Test
    fun seekingWhileHiddenStartsFromTheRealPosition() {
        val player = play("first")
        VoicePlaybackController.appVisible.value = false
        pass(30_000)
        val reached = player.positionMs
        assertTrue(VoicePlaybackController.seekSessionBy(VoicePlaybackController.state.value.sessionId, 5_000))
        assertEquals(reached + 5_000, player.positionMs)
        assertEquals(reached + 5_000, VoicePlaybackController.state.value.positionMs)
    }

    /** A note that ends while hidden still hands over to the next one, whose position shows on return. */
    @Test
    fun nextNoteStartsWhileHidden() {
        val ended = mutableListOf<String>()
        val unregister = VoicePlaybackController.registerCompletionCallback(OWNER) { ended += it }
        val first = play("first")
        VoicePlaybackController.appVisible.value = false
        pass(10_000)
        first.end()
        shadowOf(Looper.getMainLooper()).idle()
        unregister()
        assertEquals(listOf("first"), ended)
        assertNull(VoicePlaybackController.state.value.key)

        val second = play("second")
        pass(20_000)
        assertTrue(second.isPlaying)
        VoicePlaybackController.appVisible.value = true
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("second", VoicePlaybackController.state.value.key)
        assertEquals(second.positionMs, VoicePlaybackController.state.value.positionMs)
        assertTrue(second.positionMs >= 20_000)
    }

    /** Starts [key] and returns the player that plays it. */
    private fun play(key: String): ClockedVoicePlayer {
        val result = runBlocking { VoicePlaybackController.play(key, File("$key.amr"), ownerKey = OWNER) }
        assertEquals(VoicePlaybackController.PlaybackStartResult.Started, result)
        return players.last()
    }

    /** Lets [millis] of playback pass in steps shorter than one position update. */
    private fun pass(millis: Long) {
        repeat((millis / STEP_MS).toInt()) {
            players.forEach { it.advance(STEP_MS.toInt()) }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(STEP_MS))
        }
    }

    /** Replaces the process-wide player factory. */
    private fun useFactory(factory: VoicePlaybackPlayer.Factory) {
        val field = VoicePlaybackController::class.java.getDeclaredField("playerFactory")
        field.isAccessible = true
        field.set(VoicePlaybackController, factory)
    }

    private companion object {
        const val STEP_MS = 50L
    }
}

/** A player whose position advances only while it plays, counting how often the app reads it. */
private class ClockedVoicePlayer : VoicePlaybackPlayer {
    var positionMs = 0
        private set
    var positionReads = 0
        private set
    var starts = 0
        private set
    private var playing = false
    private var onCompletion: (VoicePlaybackPlayer) -> Unit = {}

    override val isPlaying: Boolean get() = playing
    override val duration: Int get() = 600_000
    override val currentPosition: Int
        get() {
            positionReads++
            return positionMs
        }

    /** Moves the clip forward by [millis] while it plays. */
    fun advance(millis: Int) {
        if (playing) positionMs += millis
    }

    /** Reports the end of the clip. */
    fun end() {
        playing = false
        onCompletion(this)
    }

    /** Counts the start and marks the clip as playing. */
    override fun start() {
        starts++
        playing = true
    }

    /** Marks the clip as not playing and keeps its position. */
    override fun pause() {
        playing = false
    }

    /** Marks the clip as not playing. */
    override fun stop() {
        playing = false
    }

    /** Has nothing to free. */
    override fun release() = Unit

    /** Moves the clip straight to [positionMs]. */
    override fun seekTo(positionMs: Int) {
        this.positionMs = positionMs
    }

    /** Ignores the speed, which these tests never read. */
    override fun setSpeed(speed: Float) = Unit

    override fun setVolume(
        left: Float,
        right: Float,
    ) = Unit

    /** Keeps [listener] so that [end] can call it. */
    override fun setOnCompletionListener(listener: (VoicePlaybackPlayer) -> Unit) {
        onCompletion = listener
    }

    override fun setOnSeekCompleteListener(listener: (VoicePlaybackPlayer) -> Unit) = Unit

    override fun setOnErrorListener(listener: (VoicePlaybackPlayer, Int, Int) -> Boolean) = Unit
}
