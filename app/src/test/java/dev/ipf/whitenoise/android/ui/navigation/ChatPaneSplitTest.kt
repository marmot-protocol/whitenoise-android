package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.WindowFold
import dev.ipf.whitenoise.android.ui.common.WindowFolds
import dev.ipf.whitenoise.android.ui.common.WindowLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the window is shared between the chat list and the conversation (#3685). Pixels are dp at density 1. */
class ChatPaneSplitTest {
    private val density = Density(1f)

    /** When both minimum panes fit, the list stays beside the chat; a half-open fold splits narrower windows too. */
    @Test fun listBesideConversationFollowsRoomAndHinges() {
        fun layout(width: Int) = WindowLayout.fromSize(DpSize(width.dp, 800.dp))
        val halfOpen = WindowFolds(upright = listOf(WindowFold(320.dp, 320.dp, separating = true)))
        val flat = WindowFolds(upright = listOf(WindowFold(320.dp, 320.dp, separating = false)))
        assertFalse(listBesideConversation(layout(412), WindowFolds.None))
        assertFalse(listBesideConversation(layout(640), flat))
        assertTrue(listBesideConversation(layout(640), halfOpen))
        assertTrue(listBesideConversation(layout(661), WindowFolds.None))
    }

    /** Regular-height windows give the list 45%, between 300dp and 420dp, and keep the chat at least 360dp. */
    @Test fun regularWindowsShareTheWidth() {
        assertEquals(ChatPaneSplit(300, 301), split(661))
        assertEquals(ChatPaneSplit(302, 303), split(673))
        assertEquals(ChatPaneSplit(378, 379), split(841))
        assertEquals(ChatPaneSplit(420, 421), split(1280))
        assertEquals(ChatPaneSplit(420, 421), split(1920))
    }

    /**
     * Short windows such as a phone held horizontally give the list 55%, up to 480dp of content, and keep
     * the chat at least 360dp (#3866).
     */
    @Test fun shortWindowsFavorTheList() {
        assertEquals(ChatPaneSplit(339, 340), split(700, short = true))
        assertEquals(ChatPaneSplit(461, 462), split(840, short = true))
        // Galaxy S-class, Pixel Pro-class and Pixel 9 Pro XL-class phones held horizontally.
        assertEquals(ChatPaneSplit(480, 481), split(915, short = true))
        assertEquals(ChatPaneSplit(480, 481), split(932, short = true))
        assertEquals(ChatPaneSplit(480, 481), split(960, short = true))
        assertEquals(ChatPaneSplit(480, 481), split(1280, short = true))
    }

    /** The inset each pane keeps on its outer edge comes out of the width before the list takes its share. */
    @Test fun shortWindowsLeaveRoomForEdgeInsets() {
        // A 59dp camera cutout beside the list: the list still shows 470dp of rows, the chat keeps 385dp.
        assertEquals(ChatPaneSplit(529, 530), split(915, short = true, listInset = 59))
        assertEquals(ChatPaneSplit(539, 540), split(960, short = true, listInset = 59))
        // A navigation bar beside the conversation leaves the list a smaller share.
        assertEquals(ChatPaneSplit(441, 442), split(851, short = true, conversationInset = 48))
        // The chat's 360dp minimum still wins over the list's inset.
        assertEquals(ChatPaneSplit(339, 340), split(700, short = true, listInset = 59))
        // Regular windows cap the list's content, not its inset.
        assertEquals(ChatPaneSplit(444, 445), split(1280, listInset = 24))
    }

    /** A half-open hinge sets the split even where the proportional list would be narrower. */
    @Test fun halfOpenHingeSetsTheSplit() {
        assertEquals(ChatPaneSplit(400, 401), split(800, fold(400, 400, separating = true)))
        assertEquals(ChatPaneSplit(390, 410), split(800, fold(390, 410, separating = true)))
    }

    /** Right to left, the list fills the right side of the fold. */
    @Test fun rightToLeftMeasuresFromTheRightEdge() {
        val rtl = split(800, fold(340, 340, separating = true), direction = LayoutDirection.Rtl)
        assertEquals(ChatPaneSplit(460, 461), rtl)
    }

    /** A flat crease lines up the divider only while it leaves both panes a good width. */
    @Test fun flatCreaseAlignsWhenItFits() {
        assertEquals(ChatPaneSplit(420, 421), split(841, fold(420, 420, separating = false)))
        // The crease would leave the chat 345dp, under its 360dp minimum, so the proportional 45% wins.
        assertEquals(ChatPaneSplit(310, 311), split(690, fold(345, 345, separating = false)))
        // Counting the divider, a crease at 301dp in a 661dp window would leave the chat 359dp.
        assertEquals(ChatPaneSplit(300, 301), split(661, fold(301, 301, separating = false)))
    }

    /** Of a tri-fold's two flat creases, the divider follows the one that leaves the narrowest good list. */
    @Test fun triFoldCreasesPreferTheNarrowerList() {
        val creases = listOf(WindowFold(325.dp, 325.dp, false), WindowFold(650.dp, 650.dp, false))
        assertEquals(ChatPaneSplit(325, 326), split(975, *creases.toTypedArray()))
        assertEquals(ChatPaneSplit(325, 326), split(975, *creases.toTypedArray(), direction = LayoutDirection.Rtl))
    }

    /** The divider rests off screen at both ends and on the split between them (#6449). */
    @Test fun theDividerHasThreeStops() {
        val track = ChatPaneTrack(960, split(960, short = true))
        assertEquals(960, track.listEnd(ChatPaneStop.ListOnly))
        assertEquals(480, track.listEnd(ChatPaneStop.Both))
        assertEquals(-1, track.listEnd(ChatPaneStop.ConversationOnly))
        // The conversation then starts past the end, after the divider, and exactly at the start.
        assertEquals(listOf(961, 481, 0), ChatPaneStop.entries.map { track.conversationStart(track.listEnd(it)) })
    }

    /** The middle stop is wherever the split is: beside a cutout, on a crease, and right to left. */
    @Test fun theMiddleStopFollowsTheSplit() {
        fun middle(split: ChatPaneSplit) = ChatPaneTrack(WIDTH, split).listEnd(ChatPaneStop.Both)
        assertEquals(529, middle(split(WIDTH, short = true, listInset = 59)))
        assertEquals(400, middle(split(WIDTH, fold(400, 400, separating = false))))
        val rtl = split(WIDTH, fold(400, 400, separating = false), direction = LayoutDirection.Rtl)
        // The crease leaves a 515dp list on the right, too wide for a flat fold, so the 45% share wins.
        assertEquals(411, middle(rtl))
        // A hinge with a gap keeps the gap between the panes at every stop.
        val hinge = ChatPaneTrack(800, split(800, fold(390, 410, separating = true)))
        assertEquals(-20, hinge.listEnd(ChatPaneStop.ConversationOnly))
        assertEquals(0, hinge.conversationStart(-20))
    }

    /** Letting go settles on the nearest stop, and never on one that is not offered. */
    @Test fun releaseSettlesOnTheNearestOfferedStop() {
        val track = ChatPaneTrack(960, split(960, short = true))
        val all = ChatPaneStop.entries
        assertEquals(ChatPaneStop.ConversationOnly, track.nearest(200f, all))
        assertEquals(ChatPaneStop.Both, track.nearest(300f, all))
        assertEquals(ChatPaneStop.Both, track.nearest(700f, all))
        assertEquals(ChatPaneStop.ListOnly, track.nearest(740f, all))
        assertEquals(ChatPaneStop.Both, track.nearest(0f, listOf(ChatPaneStop.ListOnly, ChatPaneStop.Both)))
    }

    /** The handle is centred on the divider, and whole inside the cutout and the navigation bar at both ends. */
    @Test fun theHandleStaysInsideTheSafeWindow() {
        val track = ChatPaneTrack(960, split(960, short = true))

        fun start(stop: ChatPaneStop) = track.controlStart(track.listEnd(stop), 48, startInset = 59, endInset = 24)
        assertEquals(59, start(ChatPaneStop.ConversationOnly))
        assertEquals(457, start(ChatPaneStop.Both))
        assertEquals(960 - 24 - 48, start(ChatPaneStop.ListOnly))
        // The mark keeps a further margin from the edge.
        assertEquals(960 - 24 - 8 - 4, track.controlStart(960, 4, startInset = 59, endInset = 24, margin = 8))
    }

    private fun fold(
        start: Int,
        end: Int,
        separating: Boolean,
    ) = WindowFold(start.dp, end.dp, separating)

    /** Runs [chatPaneSplit] for a [width]dp window with the given folds, direction, height class and insets. */
    private fun split(
        width: Int,
        vararg folds: WindowFold,
        direction: LayoutDirection = LayoutDirection.Ltr,
        short: Boolean = false,
        listInset: Int = 0,
        conversationInset: Int = 0,
    ): ChatPaneSplit =
        density.chatPaneSplit(
            width = width,
            dividerWidth = 1,
            proportion = PaneProportion(short, listInset, conversationInset),
            folds = folds.toList(),
            layoutDirection = direction,
        )

    private companion object {
        /** A phone held horizontally, in dp. */
        const val WIDTH = 915
    }
}
