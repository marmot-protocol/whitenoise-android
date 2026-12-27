package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertTrue
import org.junit.Test

/** The folder slide moves the whole page, so rows must not run their own placement or fade inside it. */
class ChatListFolderSwitchRowMotionCoverageTest {
    private val chatsDir = "src/main/java/dev/ipf/whitenoise/android/ui/chats"
    private val screen = appModuleSource("$chatsDir/ChatsScreen.kt").functionBody("ChatsScreen")
    private val snapped = "rowPlacementDurationMillis.takeUnless { folderTransition.switching } ?: 0"

    /** One transition state drives both the slide and the row snap, and it syncs before rows read it. */
    @Test fun chatsScreenSnapsRowMotionForEveryRowSourceDuringAFolderSlide() {
        val stateAt = screen.indexOf("val folderTransition = rememberChatFolderTransitionState(")
        assertTrue("ChatsScreen must remember one folder transition state", stateAt >= 0)
        val editorAt = screen.indexOf("ChatFolderEditScreen(")
        val editorReturnAt = screen.indexOf("return", editorAt)
        assertTrue(
            "The same list branch must own the draw layers and their transition state",
            editorReturnAt in 1 until stateAt,
        )
        val motionAt = screen.indexOf("val rowMotionMillis = $snapped")
        assertTrue("rows must read the state after it syncs", motionAt > stateAt)
        assertTrue(
            "chat rows must snap during a folder slide",
            "ChatListPlacedRow(item, targetIndex, rowMotionMillis, " in screen,
        )
        val boundaryStart = screen.indexOf("chatListRowsWithPinnedBoundary(")
        assertTrue("missing chatListRowsWithPinnedBoundary call", boundaryStart >= 0)
        val boundary =
            screen.kotlinBlockFrom(
                openDelimiter = screen.indexOf('(', boundaryStart),
                description = "chatListRowsWithPinnedBoundary call",
                opening = '(',
                closing = ')',
            )
        assertTrue(
            "the pinned boundary must snap during a folder slide",
            "rowMotionMillis" in boundary,
        )
        assertTrue(
            "the slide must draw from the same state",
            "contentModifier = rememberChatFolderTransitionModifier(folderTransition)" in screen,
        )
    }
}
