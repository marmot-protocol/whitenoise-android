package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.ui.settings.ChatFolderManageItem
import dev.ipf.whitenoise.android.ui.settings.ChatFoldersContent
import dev.ipf.whitenoise.android.ui.settings.chatFoldersState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Folders with the three defaults and one custom folder, every default present so Restore is disabled. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatFoldersScreenScreenshotTest : ShotsComposeTest() {
    @Test fun chatFoldersScreenLight() = capture("chat_folders_screen_light", dark = false, amoled = false)

    /** A held folder occupies the opened insertion gap after its siblings finish moving. */
    @Test fun draggingFolderLight() = capture("chat_folders_drag_light", dark = false, amoled = false, drag = true)

    /** Empty folders still show the exact create/restore recovery actions. */
    @Test fun emptyFoldersLight() =
        capture(
            "chat_folders_empty_light",
            dark = false,
            amoled = false,
            empty = true,
        )

    /** Native long-press anchors the move/edit/delete menu to the folder row. */
    @Test fun folderActionsDark() =
        capture(
            "chat_folders_actions_dark",
            dark = true,
            amoled = false,
            menu = true,
        )

    /** Large RTL labels preserve native row content, trailing actions and minimum targets. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h780dp-mdpi")
    fun foldersRtlLarge() =
        capture(
            "chat_folders_rtl_large",
            dark = false,
            amoled = false,
            largeRtl = true,
        )

    /** A people folder counted only over the loaded chats shows its count as a lower bound (#6387). */
    @Test fun partialCountLight() =
        capture(
            "chat_folders_partial_count_light",
            dark = false,
            amoled = false,
            partial = true,
        )

    /** The lower-bound count keeps the row's content and actions in large RTL text and dark theme. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h780dp-mdpi")
    fun partialCountRtlLargeDark() =
        capture(
            "chat_folders_partial_count_rtl_large_dark",
            dark = true,
            amoled = false,
            largeRtl = true,
            partial = true,
        )

    private fun capture(
        name: String,
        dark: Boolean,
        amoled: Boolean,
        empty: Boolean = false,
        menu: Boolean = false,
        largeRtl: Boolean = false,
        drag: Boolean = false,
        partial: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                ChatFoldersContent(
                    state =
                        when {
                            empty -> chatFoldersState(emptyList())
                            partial -> partialState()
                            else -> previewState()
                        },
                    onBack = {},
                    onCreate = {},
                    onMove = { _, _ -> },
                    onEdit = {},
                    onDelete = {},
                    onRestoreDefaults = {},
                )
            }
        }
        if (drag) {
            captureHeldInsertion(name)
        } else if (menu) {
            composeRule.onNodeWithTag("folder.row.work").performTouchInput { longClick() }
            composeRule.onNodeWithTag("folder.menu.work").captureRoboImage("src/test/snapshots/$name.png")
        } else {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        }
    }

    /** Pins a real held pointer at the target row's center and verifies the opened gap before recording it. */
    private fun captureHeldInsertion(name: String) {
        val root = composeRule.onRoot()
        val rootOrigin = root.fetchSemanticsNode().boundsInRoot.topLeft
        val source = composeRule.onNodeWithTag("folder.row.unread")
        val sibling = composeRule.onNodeWithTag("folder.row.archived")
        val original = source.fetchSemanticsNode().boundsInRoot
        val target = sibling.fetchSemanticsNode().boundsInRoot
        val handle =
            composeRule
                .onNodeWithTag("folder.drag.unread", useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
        composeRule.mainClock.autoAdvance = false
        try {
            root.performTouchInput {
                down(handle.center - rootOrigin)
                moveBy(Offset(0f, target.center.y - original.center.y))
            }
            composeRule.runOnUiThread { Snapshot.sendApplyNotifications() }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            val held = source.fetchSemanticsNode().boundsInRoot
            root.performTouchInput { moveBy(Offset(0f, target.center.y - held.center.y)) }
            composeRule.runOnUiThread { Snapshot.sendApplyNotifications() }
            composeRule.mainClock.advanceTimeBy(160)
            composeRule.waitForIdle()
            val positioned = source.fetchSemanticsNode().boundsInRoot
            val shifted = sibling.fetchSemanticsNode().boundsInRoot
            assertEquals(target.center.y, positioned.center.y, 1f)
            assertTrue(shifted.top < target.top && shifted.bottom <= positioned.top + 1f)
            root.captureRoboImage("src/test/snapshots/$name.png")
        } finally {
            root.performTouchInput { up() }
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun previewState() =
        chatFoldersState(
            folders =
                listOf(
                    folder("unread", "Unread", SystemFolderKind.UNREAD, 3, canMoveUp = false),
                    folder("archived", "Archived", SystemFolderKind.ARCHIVED, 1),
                    folder("groups", "Groups", SystemFolderKind.GROUPS, 5),
                    folder("work", "Work", null, 2, canMoveDown = false, description = "Team chats"),
                ),
            defaultsMissing = false,
        )

    /** A people folder with no loaded match and one with a loaded match, both counted as lower bounds. */
    private fun partialState() =
        chatFoldersState(
            folders =
                listOf(
                    folder("groups", "Groups", SystemFolderKind.GROUPS, 5, canMoveUp = false),
                    folder("family", "Family", null, 0, countPartial = true),
                    folder("work", "Work", null, 1, canMoveDown = false, description = "Team", countPartial = true),
                ),
            defaultsMissing = false,
        )

    private fun folder(
        id: String,
        name: String,
        systemKind: SystemFolderKind?,
        chatCount: Int,
        canMoveUp: Boolean = true,
        canMoveDown: Boolean = true,
        description: String = "",
        countPartial: Boolean = false,
    ) = ChatFolderManageItem(id, name, systemKind, chatCount, canMoveUp, canMoveDown, description, countPartial)
}
