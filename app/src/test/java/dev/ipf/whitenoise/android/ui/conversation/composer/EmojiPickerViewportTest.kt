package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.BuiltinEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiCategory
import dev.ipf.whitenoise.android.ui.EmojiPickerTab
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Covers the first catalog delivery and the taller search host during the return to browsing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w840dp-h900dp-mdpi")
class EmojiPickerViewportTest {
    @get:Rule val rule = createComposeRule()

    /** Loading the remaining categories must preserve visible narrow-screen tab positions. */
    @Test fun delayedCatalogKeepsScrollableTabsInPlace() = checkTabs(360.dp, LayoutDirection.Ltr)

    /** A wide right-to-left rail must reserve space for categories that arrive later. */
    @Test fun delayedCatalogKeepsDistributedTabsInPlaceInRtl() = checkTabs(760.dp, LayoutDirection.Rtl)

    /** Compare each existing tab on both sides of the catalog update. */
    private fun checkTabs(
        width: Dp,
        direction: LayoutDirection,
    ) {
        val initial = listOf<EmojiPickerTab>(EmojiCategory.Recent) + BuiltinEmojiSet.entries
        val tabs = mutableStateOf(initial)
        rule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Box(Modifier.width(width)) {
                        EmojiCategoryBar(
                            categories = tabs.value,
                            selected = EmojiCategory.Recent,
                            state = rememberLazyListState(),
                            onSearch = {},
                            onConfigure = null,
                            onBackspace = {},
                            onCategory = {},
                        )
                    }
                }
            }
        }
        val smileys = rule.onNodeWithTag(emojiPickerCategoryTestTag(EmojiCategory.SmileysAndPeople))
        smileys.assertDoesNotExist()
        val before = initial.map { bounds(emojiPickerCategoryTestTag(it)) }
        rule.runOnIdle { tabs.value = initial + EmojiCategory.entries.filter { it.datasetGroups.isNotEmpty() } }
        smileys.assertIsDisplayed()
        assertEquals(before, initial.map { bounds(emojiPickerCategoryTestTag(it)) })
    }

    /** The picker must keep its browse bounds while the keyboard releases excess height. */
    @Test fun closingSearchKeepsTheSameGridViewportAndRailEvenBeforeTheHostShrinks() {
        val height = mutableStateOf(320.dp)
        rule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ComposerEmojiPickerPane(
                        height = { height.value },
                        browseHeight = 320.dp,
                        recentEmojis = emptyList(),
                        onEmojiUsed = {},
                        onEmojiPicked = {},
                        onBackspace = {},
                        onSearchActiveChange = {},
                        modifier = Modifier.width(360.dp).testTag("pane"),
                    )
                }
            }
        }
        val grid = bounds(EMOJI_PICKER_GRID_TEST_TAG)
        val rail = bounds(EMOJI_PICKER_CATEGORIES_TEST_TAG)
        rule.onNodeWithTag(EMOJI_PICKER_SEARCH_OPEN_TEST_TAG).performClick()
        rule.runOnIdle { height.value = 436.dp }
        rule.onNodeWithTag(EMOJI_PICKER_SEARCH_CLOSE_TEST_TAG, useUnmergedTree = true).performClick()
        for (frame in listOf(436, 410, 366, 327, 320)) {
            rule.runOnIdle { height.value = frame.dp }
            assertEquals(frame.toFloat(), bounds("pane").height, 1f)
            assertEquals(grid, bounds(EMOJI_PICKER_GRID_TEST_TAG))
            assertEquals(rail, bounds(EMOJI_PICKER_CATEGORIES_TEST_TAG))
        }
    }

    /** Use visible root coordinates so a displaced or hidden control fails the comparison. */
    private fun bounds(tag: String) =
        rule
            .onNodeWithTag(tag)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
}
