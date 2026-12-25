package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView

/**
 * The [PlayerView] every video surface uses. It keeps the screen on only while its player is playing, so a video that
 * is paused, ended, buffering or failed lets the screen time out.
 *
 * The flag is this view's own. Android combines the flags of all visible views in a window, so this view cannot
 * release the screen for a voice recording or another player, and removing the view releases its own hold.
 */
@OptIn(UnstableApi::class)
internal class ScreenAwakePlayerView(
    context: Context,
) : PlayerView(context) {
    private val playingListener =
        object : Player.Listener {
            /** False once the video pauses, ends, buffers, fails or loses audio focus. */
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                keepScreenOn = isPlaying
            }
        }

    /** Follows [player] from its current state; null detaches the view and releases the screen. */
    override fun setPlayer(player: Player?) {
        getPlayer()?.removeListener(playingListener)
        super.setPlayer(player)
        player?.addListener(playingListener)
        keepScreenOn = player?.isPlaying == true
    }
}
