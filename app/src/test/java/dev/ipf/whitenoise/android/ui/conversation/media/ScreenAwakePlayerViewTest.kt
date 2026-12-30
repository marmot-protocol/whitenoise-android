@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.ipf.whitenoise.android.ui.conversation.media

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.ui.PlayerView
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A video view holds the screen on exactly while its own player is playing (#6190). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScreenAwakePlayerViewTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val player = FakePlayer()

    /** The hold starts with playback and ends with a pause. */
    @Test fun playingHoldsTheScreenAndPausingReleasesIt() {
        val view = awakeView(player)
        assertFalse(view.keepScreenOn)
        player.show(playWhenReady = true)
        assertTrue(view.keepScreenOn)
        player.show(playWhenReady = false)
        assertFalse(view.keepScreenOn)
    }

    /** Playback that stops without a pause releases the screen too. */
    @Test fun endingBufferingOrFailingReleasesTheScreen() {
        val view = awakeView(player)
        val failure = PlaybackException("Scripted failure", null, PlaybackException.ERROR_CODE_DECODING_FAILED)
        val stops =
            listOf<() -> Unit>(
                { player.show(playWhenReady = true, playbackState = Player.STATE_ENDED) },
                { player.show(playWhenReady = true, playbackState = Player.STATE_BUFFERING) },
                { player.show(playWhenReady = true, playbackState = Player.STATE_IDLE, error = failure) },
            )
        for (stop in stops) {
            player.show(playWhenReady = true)
            assertTrue(view.keepScreenOn)
            stop()
            assertFalse(view.keepScreenOn)
        }
    }

    /** A video silenced by another app, such as a call, releases the screen. */
    @Test fun losingAudioFocusReleasesTheScreen() {
        val view = awakeView(player)
        player.show(playWhenReady = true)
        player.show(
            playWhenReady = true,
            suppression = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS,
        )
        assertFalse(view.keepScreenOn)
    }

    /** A view follows the player it has now, including one that already plays, and none once it is null. */
    @Test fun onlyTheCurrentPlayerDecides() {
        player.show(playWhenReady = true)
        val view = awakeView(player)
        assertTrue("a player that already plays holds the screen", view.keepScreenOn)
        val next = FakePlayer()
        view.player = next
        assertFalse(view.keepScreenOn)
        player.show(playWhenReady = false)
        player.show(playWhenReady = true)
        assertFalse("a replaced player no longer counts", view.keepScreenOn)
        next.show(playWhenReady = true)
        assertTrue(view.keepScreenOn)
        view.player = null
        assertFalse(view.keepScreenOn)
    }

    /** Each view changes only its own flag, so another video or a voice recording keeps its hold. */
    @Test fun ownersInOneWindowDoNotReleaseEachOther() {
        val other = FakePlayer()
        val first = awakeView(player)
        val second = awakeView(other)
        val root = FrameLayout(composeRule.activity).apply { keepScreenOn = true }
        root.addView(first)
        root.addView(second)
        player.show(playWhenReady = true)
        other.show(playWhenReady = true)
        player.show(playWhenReady = false)
        first.player = null
        assertFalse(first.keepScreenOn)
        assertTrue("the other video still plays", second.keepScreenOn)
        assertTrue("a recording's own hold stays", root.keepScreenOn)
    }

    /** Closing the viewer while its video plays removes the view and its hold. */
    @Test fun theViewerReleasesTheScreenWhenItCloses() {
        var shown by mutableStateOf(true)
        composeRule.setContent {
            if (shown) VideoViewerSurface(player, controlsVisible = true, onControlsVisibleChange = {})
        }
        val view =
            composeRule.runOnIdle {
                composeRule.activity.window.decorView
                    .playerViews()
                    .single()
            }
        composeRule.runOnIdle { player.show(playWhenReady = true) }
        composeRule.runOnIdle { assertTrue(view.keepScreenOn) }
        shown = false
        composeRule.runOnIdle {
            assertFalse(view.keepScreenOn)
            assertTrue(
                composeRule.activity.window.decorView
                    .playerViews()
                    .isEmpty(),
            )
        }
    }

    /** A view under test that shows [player]. */
    private fun awakeView(player: Player) = ScreenAwakePlayerView(composeRule.activity).also { it.player = player }

    /** Every Media3 player view at or below this view. */
    private fun View.playerViews(): List<PlayerView> =
        when (this) {
            is PlayerView -> listOf(this)
            is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).playerViews() }
            else -> emptyList()
        }

    /** Publishes scripted playback states; [show] returns once every listener has seen the change. */
    private class FakePlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        private var state = playback(playWhenReady = false)

        /** The state last scripted by [show] or a play or pause call. */
        override fun getState(): State = state

        /** Play and pause take effect at once. */
        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            state = playback(playWhenReady)
            return Futures.immediateVoidFuture()
        }

        /** Accepts the surface of the view; nothing is drawn. */
        override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> = Futures.immediateVoidFuture()

        /** Accepts the removal of the surface. */
        override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> = Futures.immediateVoidFuture()

        /** Publishes one playback state to every listener. */
        fun show(
            playWhenReady: Boolean,
            playbackState: Int = Player.STATE_READY,
            suppression: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            error: PlaybackException? = null,
        ) {
            state = playback(playWhenReady, playbackState, suppression, error)
            invalidateState()
            shadowOf(Looper.getMainLooper()).idle()
        }

        /** A one-clip state with the given playback fields. */
        private fun playback(
            playWhenReady: Boolean,
            playbackState: Int = Player.STATE_READY,
            suppression: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            error: PlaybackException? = null,
        ): State =
            State
                .Builder()
                .setAvailableCommands(COMMANDS)
                .setPlaylist(listOf(MediaItemData.Builder("clip").build()))
                .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(playbackState)
                .setPlaybackSuppressionReason(suppression)
                .setPlayerError(error)
                .build()
    }

    private companion object {
        val COMMANDS: Player.Commands =
            Player.Commands
                .Builder()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_SET_VIDEO_SURFACE,
                    Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_GET_TIMELINE,
                ).build()
    }
}
