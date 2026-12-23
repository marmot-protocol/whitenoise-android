package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.GiphySearchResult
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** A picker tile moves only while it is visible in a focused window, and otherwise keeps its picture (#5949). */
@Config(qualifiers = "w360dp-h650dp-mdpi")
class GiphyTilePlaybackTest : ShotsComposeTest() {
    private var focused by mutableStateOf(true)
    private var hidden by mutableStateOf(false)
    private var framesRead = 0

    /** Losing window focus stops a playing tile on its current frame, and focus starts it again. */
    @Test
    fun aPlayingTileStopsWithoutWindowFocus() = verifyPlaybackFollows { focused = it }

    /** Scrolling out of view stops a playing tile that the grid still keeps. */
    @Test
    fun aPlayingTileStopsOutOfView() = verifyPlaybackFollows { hidden = !it }

    /** Checks that the tile plays, stops once [allow] is told false, and plays again after true. */
    private fun verifyPlaybackFollows(allow: (Boolean) -> Unit) {
        composeRule.mainClock.autoAdvance = false
        mount()
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        assertEquals("Plays", true, changesFrame())
        change { allow(false) }
        assertEquals("Stops", false, changesFrame())
        change { allow(true) }
        assertEquals("Plays again", true, changesFrame())
    }

    /** Applies [block] and delivers it, which a tile at rest would not do by itself, then lets it settle. */
    private fun change(block: () -> Unit) {
        composeRule.runOnUiThread {
            block()
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
    }

    /** Whether the tile asks for another frame while several frame times pass. */
    private fun changesFrame(): Boolean {
        val before = framesRead
        composeRule.mainClock.advanceTimeBy(FRAME_MS * 5)
        return framesRead != before
    }

    /** Shows the production picker content with one tile that is ready to play. */
    private fun mount() {
        val window =
            object : WindowInfo {
                override val isWindowFocused: Boolean get() = focused
            }
        val state = GiphyPreviewState.Playable(GiphyPreview(CountedFrames()))
        val result = GiphySearchResult("Cat", RemoteGiphyMedia("https://media.giphy.com/media/cat/giphy.gif", null))
        composeRule.setContent {
            ShotsTheme {
                CompositionLocalProvider(LocalWindowInfo provides window) {
                    Box(Modifier.offset(x = if (hidden) OUT_OF_VIEW else 0.dp)) {
                        GiphySearchContent(
                            TextFieldState("cats"),
                            GiphySearchState.Results(listOf(result)),
                            onRetry = {},
                            onSend = {},
                            preview = { _, _ -> state },
                        )
                    }
                }
            }
        }
    }

    /** Two frames that count how often a tile asks for one. */
    private inner class CountedFrames : AbstractList<GiphyPreviewFrame>() {
        private val frames =
            listOf(Color.RED, Color.BLUE).map { color ->
                val pixels = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                pixels.eraseColor(color)
                GiphyPreviewFrame(pixels.asImageBitmap(), FRAME_MS)
            }
        override val size = frames.size

        /** Returns the frame and counts the request. */
        override fun get(index: Int): GiphyPreviewFrame {
            framesRead++
            return frames[index]
        }
    }

    private companion object {
        const val FRAME_MS = 80L

        /** Long enough for a visibility or focus change to reach the tile. */
        const val SETTLE_MS = 500L
        val OUT_OF_VIEW = 400.dp
    }
}
