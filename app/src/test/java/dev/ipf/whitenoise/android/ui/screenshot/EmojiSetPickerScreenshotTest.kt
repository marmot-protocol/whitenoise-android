package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.BuiltinEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiCategory
import dev.ipf.whitenoise.android.ui.EmojiPickerTab
import dev.ipf.whitenoise.android.ui.LocalHiddenBuiltinEmojiSets
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerEmojiPaneHorizontalPadding
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerEmojiPickerFallbackHeight
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerEmojiPickerPane
import dev.ipf.whitenoise.android.ui.conversation.composer.EMOJI_PICKER_CATEGORIES_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.emojiPickerCategoryTestTag
import dev.ipf.whitenoise.android.ui.conversation.composer.emojiPickerHeaderTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** The composer pane gives each pre-installed set its own section and tab, after Recent and before Smileys. */
@Config(qualifiers = "w392dp-h780dp-mdpi")
class EmojiSetPickerScreenshotTest : ShotsComposeTest() {
    @Test fun setsLight() = capture("light")

    @Test fun setsLargeFontRtl() = capture("large_rtl", rtl = true)

    @Test fun setSectionsSitBetweenRecentAndSmileys() {
        render()
        waitForHeader(BuiltinEmojiSet.Marmot)
        val tops =
            listOf(EmojiCategory.Recent, BuiltinEmojiSet.WhiteNoise, BuiltinEmojiSet.Marmot)
                .map { headerTop(it) }
        assertTrue("Sections run Recent, White Noise, Marmot: $tops", tops == tops.sorted() && tops.distinct() == tops)
        BuiltinEmojiSet.entries.forEach { composeRule.onNodeWithTag(emojiPickerCategoryTestTag(it)).assertExists() }
    }

    /** Tapping a set's tab scrolls the pane to that set's section. */
    @Test fun setTabScrollsToItsSection() {
        render()
        waitForHeader(BuiltinEmojiSet.Marmot)
        composeRule.onNodeWithTag(emojiPickerCategoryTestTag(EmojiCategory.SmileysAndPeople)).performClick()
        composeRule.waitForIdle()
        // 48 dp toggles scroll when the set tabs do not all fit the bar.
        composeRule
            .onNode(hasScrollAction() and hasAnyAncestor(hasTestTag(EMOJI_PICKER_CATEGORIES_TEST_TAG)))
            .performScrollToNode(hasTestTag(emojiPickerCategoryTestTag(BuiltinEmojiSet.Marmot)))
        composeRule.onNodeWithTag(emojiPickerCategoryTestTag(BuiltinEmojiSet.Marmot)).performClick()
        waitForHeader(BuiltinEmojiSet.Marmot)
        val pane = composeRule.onNodeWithTag(PANE_TAG).getBoundsInRoot()
        assertTrue("The Marmot section scrolls to the pane's top", headerTop(BuiltinEmojiSet.Marmot) - pane.top < 48.dp)
    }

    /** A removed set loses its section and tab; the other set keeps both. */
    @Test fun removedSetLeavesThePicker() {
        render(hidden = setOf(BuiltinEmojiSet.Marmot))
        waitForHeader(BuiltinEmojiSet.WhiteNoise)
        composeRule.onNodeWithTag(emojiPickerHeaderTestTag(BuiltinEmojiSet.Marmot)).assertDoesNotExist()
        composeRule.onNodeWithTag(emojiPickerCategoryTestTag(BuiltinEmojiSet.Marmot)).assertDoesNotExist()
        composeRule.onNodeWithTag(emojiPickerCategoryTestTag(BuiltinEmojiSet.WhiteNoise)).assertExists()
    }

    /** Renders the picker, waits until its sets and built-in categories load, and records golden [name]. */
    private fun capture(
        name: String,
        rtl: Boolean = false,
    ) {
        render(rtl = rtl)
        waitForHeader(BuiltinEmojiSet.Marmot)
        // The built-in categories load after the sets; without them the bar holds only Recent and the sets.
        waitForTag(emojiPickerCategoryTestTag(EmojiCategory.SmileysAndPeople))
        composeRule.onNodeWithTag(PANE_TAG).captureRoboImage("src/test/snapshots/emoji_set_picker_$name.png")
    }

    private fun render(
        rtl: Boolean = false,
        hidden: Set<BuiltinEmojiSet> = emptySet(),
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                val base = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(base.density, fontScale = if (rtl) 2f else 1f),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalHiddenBuiltinEmojiSets provides hidden,
                ) {
                    ComposerEmojiPickerPane(
                        height = { ComposerEmojiPickerFallbackHeight },
                        alpha = 1f,
                        recentEmojis = listOf("👍", "❤️", "😂"),
                        onEmojiUsed = {},
                        onEmojiPicked = {},
                        onBackspace = {},
                        onSearchActiveChange = {},
                        modifier = Modifier.width(360.dp + ComposerEmojiPaneHorizontalPadding * 2).testTag(PANE_TAG),
                    )
                }
            }
        }
    }

    /** Waits until the section header for [tab] is composed. */
    private fun waitForHeader(tab: EmojiPickerTab) = waitForTag(emojiPickerHeaderTestTag(tab))

    /** Waits up to 5 s for a node tagged [tag]; the picker loads its sets and categories asynchronously. */
    private fun waitForTag(tag: String) {
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun headerTop(tab: EmojiPickerTab) =
        composeRule
            .onNodeWithTag(emojiPickerHeaderTestTag(tab), useUnmergedTree = true)
            .getBoundsInRoot()
            .top

    private companion object {
        const val PANE_TAG = "emoji-set-picker-pane"
    }
}
