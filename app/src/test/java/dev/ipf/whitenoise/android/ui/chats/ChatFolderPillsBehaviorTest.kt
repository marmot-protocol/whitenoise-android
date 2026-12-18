package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getAlignmentLinePosition
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Native folder IDs stay selected through scrolling/reorder; geometry never clears filters or edits membership. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatFolderPillsBehaviorTest {
    @get:Rule val composeRule = createComposeRule()

    /** The untouched Chats default shares the scroll strip and can be edited; removed defaults expose All chats. */
    @Test fun editableChatsHomeAndFallbackShareTheStrip() {
        val home = ChatFolderChipModel("home", SystemFolderKind.CHATS, "", 0, unfilteredHome = true)
        var chips by mutableStateOf(listOf(home) + folders())
        var edited: String? = null
        var selected by mutableStateOf<String?>(null)
        composeRule.setContent {
            WhiteNoiseTheme { Surface { ChatFolderPills(chips, selected, { selected = it }, { edited = it }, {}) } }
        }
        composeRule
            .onNodeWithTag(CHAT_LIST_FILTER_CHIP_ALL_TAG)
            .assertIsSelected()
            .performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals("home", edited)
        composeRule.onNodeWithTag(CHAT_LIST_FILTER_CHIP_ALL_TAG).performClick()
        assertEquals("home", selected)
        composeRule.runOnIdle {
            chips = chips.drop(1)
            selected = "folder-9"
        }
        composeRule.onNodeWithTag(chatListFilterChipTag("folder-9")).assertIsDisplayed()
        composeRule.runOnIdle { selected = null }
        composeRule.onNodeWithTag(CHAT_LIST_FILTER_CHIP_ALL_TAG).assertIsDisplayed().assertIsSelected()
    }

    /** Recreating the strip on Back keeps the home pill visible beside an early selection. */
    @Test fun returningToChatListKeepsEarlierFoldersVisible() {
        val homeChip = ChatFolderChipModel("home", SystemFolderKind.CHATS, "", 0, unfilteredHome = true)
        val chips = listOf(homeChip) + folders()
        var selected by mutableStateOf<String?>(null)
        var conversationOpen by mutableStateOf(false)
        composeRule.setUiOtherContent {
            Surface {
                if (!conversationOpen) {
                    ChatFolderPills(chips, selected, { selected = it }, {}, {})
                }
            }
        }
        val home = composeRule.onNodeWithTag(CHAT_LIST_FILTER_CHIP_ALL_TAG)
        val folder = composeRule.onNodeWithTag(chatListFilterChipTag("folder-0"))
        folder.performClick().assertIsSelected()
        val homeLeftBefore = home.assertIsDisplayed().getUnclippedBoundsInRoot().left
        val folderLeftBefore = folder.getUnclippedBoundsInRoot().left
        composeRule.runOnIdle { conversationOpen = true }
        home.assertDoesNotExist()
        composeRule.runOnIdle { conversationOpen = false }
        val strip = composeRule.onNodeWithTag("chats.folders").getUnclippedBoundsInRoot()
        val homeBounds = home.assertIsDisplayed().getUnclippedBoundsInRoot()
        val folderBounds = folder.assertIsDisplayed().assertIsSelected().getUnclippedBoundsInRoot()
        assertTrue("Earlier folder is fully visible", strip.left <= homeBounds.left)
        assertTrue("Selected folder is fully visible", folderBounds.right <= strip.right)
        assertEquals(homeLeftBefore.value, homeBounds.left.value, 1f)
        assertEquals(folderLeftBefore.value, folderBounds.left.value, 1f)
    }

    /** A long folder name at large text size leaves room for the capped count on its first baseline. */
    @Test fun cappedCountAlignsWithLongFolderName() {
        val label = "Long folder name ".repeat(5).trimEnd()
        composeRule.setUiOtherContent(fontScale = 2f) {
            Surface {
                ChatFolderPill(label, selected = true, tag = "counted-folder", onClick = {}, trailingCount = 125)
            }
        }
        val name = composeRule.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        val count = composeRule.onNodeWithText("99+", useUnmergedTree = true).assertIsDisplayed()
        val nameBaseline = name.getUnclippedBoundsInRoot().top + name.getAlignmentLinePosition(FirstBaseline)
        val countBaseline = count.getUnclippedBoundsInRoot().top + count.getAlignmentLinePosition(FirstBaseline)
        assertTrue(nameBaseline.value.isFinite() && countBaseline.value.isFinite())
        assertEquals(nameBaseline.value, countBaseline.value, 1f)
    }

    @Test fun distantFolderIsRevealedAndChatsResetsSelection() = checkDistantSelection(rtl = false)

    /** Selected folder is revealed at the logical trailing edge in RTL. */
    @Test
    @Config(qualifiers = "ar-ldrtl-w360dp-h780dp-mdpi")
    fun selectedFolderIsRevealedInRtl() = checkDistantSelection(rtl = true)

    /** Checks that opening at a distant selection leaves room for preceding folders. */
    private fun checkDistantSelection(rtl: Boolean) {
        var selected by mutableStateOf<String?>("folder-9")
        var selections = 0
        val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme {
                    Surface {
                        ChatFolderPills(folders(), selected, {
                            selected = it
                            selections++
                        }, {}, {})
                    }
                }
            }
        }
        val stripBounds = composeRule.onNodeWithTag("chats.folders").getUnclippedBoundsInRoot()
        val selectedBounds =
            composeRule
                .onNodeWithTag(chatListFilterChipTag("folder-9"))
                .assertIsDisplayed()
                .assertIsSelected()
                .getUnclippedBoundsInRoot()
        if (rtl) {
            assertEquals(stripBounds.left.value, selectedBounds.left.value, 1f)
        } else {
            assertEquals(stripBounds.right.value, selectedBounds.right.value, 1f)
        }
        composeRule.onNodeWithTag(chatListFilterChipTag("folder-8")).assertIsDisplayed()
        assertEquals(0, selections)
        composeRule.runOnIdle { selected = null }
        composeRule
            .onNodeWithTag(CHAT_LIST_FILTER_CHIP_ALL_TAG)
            .assertIsDisplayed()
            .assertIsSelected()
            .performClick()
        assertEquals(null, selected)
        assertEquals(1, selections)
    }

    @Test fun reorderedSelectedFolderRemainsVisibleAndRetapDoesNotToggleOff() {
        var chips by mutableStateOf(folders())
        var selected by mutableStateOf<String?>("folder-1")
        composeRule.setContent {
            WhiteNoiseTheme { Surface { ChatFolderPills(chips, selected, { selected = it }, {}, {}) } }
        }
        composeRule.runOnIdle { chips = chips.filterNot { it.folderId == "folder-1" } + chips[1] }
        composeRule
            .onNodeWithTag(chatListFilterChipTag("folder-1"))
            .assertIsDisplayed()
            .assertIsSelected()
            .performClick()
        assertEquals("folder-1", selected)
    }

    @Test fun currentEditAndManageCallbacksKeepExactFolderSelection() {
        var latest by mutableStateOf(false)
        var selected: String? = "folder-0"
        val edits = mutableListOf<String>()
        var managed = 0
        composeRule.setUiOtherContent {
            Surface {
                ChatFolderPills(
                    folders().take(1),
                    selected,
                    { selected = it },
                    onEditFolder = if (latest) ({ edits += "current:$it" }) else ({ edits += "old:$it" }),
                    onFolders = { managed++ },
                )
            }
        }
        composeRule.runOnIdle { latest = true }
        composeRule
            .onNodeWithTag(chatListFilterChipTag("folder-0"))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.onNodeWithTag("chats.folders").performScrollToIndex(2)
        composeRule
            .onNodeWithTag("chats.manageFolders")
            // The button itself is Material's 40 dp, not the 32 dp it was squeezed to, inside a 48 dp touch.
            .assertWidthIsAtLeast(40.dp)
            .assertHeightIsAtLeast(40.dp)
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)
            .performClick()
        assertEquals(listOf("current:folder-0"), edits)
        assertEquals(1, managed)
        assertEquals("folder-0", selected)
    }

    /** With exclusions the Chats folder is a separate pill; long-pressing All chats still opens its editor. */
    @Test fun allChatsPillOpensTheChatsFolderEditorWhenExclusionsSplitTheRow() {
        val edits = mutableListOf<String>()
        val chats = ChatFolderChipModel("chats", SystemFolderKind.CHATS, "", 0)
        composeRule.setUiOtherContent {
            Surface {
                ChatFolderPills(listOf(chats), null, {}, onEditFolder = { edits += it }, onFolders = null)
            }
        }
        composeRule
            .onNodeWithTag(CHAT_LIST_FILTER_CHIP_ALL_TAG)
            .performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals(listOf("chats"), edits)
    }

    /** Builds the folder fixtures. */
    private fun folders() = (0..9).map { ChatFolderChipModel("folder-$it", null, "Folder $it long label", it) }
}
