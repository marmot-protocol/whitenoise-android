package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalCursorBlinkEnabled
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.installedEmojiFixture
import dev.ipf.whitenoise.android.ui.BuiltinEmojiSet
import dev.ipf.whitenoise.android.ui.ComposerEmojiLibrary
import dev.ipf.whitenoise.android.ui.CustomEmoji
import dev.ipf.whitenoise.android.ui.CustomEmojiSet
import dev.ipf.whitenoise.android.ui.EmojiArt
import dev.ipf.whitenoise.android.ui.EmojiCategory
import dev.ipf.whitenoise.android.ui.InstalledEmojiPicker
import dev.ipf.whitenoise.android.ui.InstalledEmojiSetTab
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.RecentEmojiRecentsOwner
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class EmojiPickerRecentsBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private fun string(resId: Int): String = context.getString(resId)

    @Test
    fun browsePickUpdatesDisplayedRecentsImmediately() {
        val owner =
            RecentEmojiRecentsOwner(
                scope = scope,
                loadFromDisk = { listOf("👍", "😂", "🎉") },
                saveToDisk = {},
            )
        runBlocking { owner.hydrateFromDisk() }
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerEmojiPickerPane(
                    height = { ComposerEmojiPickerFallbackHeight },
                    alpha = 1f,
                    recentEmojis = owner.recents,
                    onEmojiUsed = owner::onEmojiUsed,
                    onEmojiPicked = {},
                    onBackspace = {},
                    onSearchActiveChange = {},
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        waitForBrowseGrid()
        showSmileys()
        composeRule.onNodeWithText("😀").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("😀", "👍", "😂", "🎉"), owner.recents)
        // The category rail follows Smileys, so scroll the grid back to Recent at its top.
        composeRule.onNodeWithTag(EMOJI_PICKER_GRID_TEST_TAG).performScrollToIndex(0)
        composeRule.onNodeWithText(string(R.string.emoji_category_recent)).assertIsDisplayed()
    }

    /** Each category toggle on the composer's emoji bar keeps a 48 dp target around its 36 dp selection disc. */
    @Test
    fun railTogglesHave48DpTargets() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerEmojiPickerPane(
                    height = { ComposerEmojiPickerFallbackHeight },
                    alpha = 1f,
                    recentEmojis = emptyList(),
                    onEmojiUsed = {},
                    onEmojiPicked = {},
                    onBackspace = {},
                    onSearchActiveChange = {},
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        waitForBrowseGrid()
        composeRule
            .onNodeWithTag(emojiPickerCategoryTestTag(EmojiCategory.SmileysAndPeople))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    /** Search pick updates displayed recents immediately. */
    @Test
    fun searchPickUpdatesDisplayedRecentsImmediately() {
        val owner =
            RecentEmojiRecentsOwner(
                scope = scope,
                loadFromDisk = { listOf("👍", "😂") },
                saveToDisk = {},
            )
        runBlocking { owner.hydrateFromDisk() }
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerEmojiPickerPane(
                    height = { ComposerEmojiPickerFallbackHeight },
                    alpha = 1f,
                    recentEmojis = owner.recents,
                    onEmojiUsed = owner::onEmojiUsed,
                    onEmojiPicked = {},
                    onBackspace = {},
                    onSearchActiveChange = {},
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        waitForBrowseGrid()
        openComposerSearch()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).performTextInput("happy")
        composeRule.waitForIdle()
        composeRule.waitUntil(5_000) { isDisplayed("😀") }
        composeRule.onNodeWithText("😀").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("😀", "👍", "😂"), owner.recents)
    }

    /**
     * The composer's search row keeps the query and focus after a pick, so several emoji can be
     * added in a row, and each one is recorded as used (#3613).
     */
    @Test
    fun composerSearchRowPickKeepsQueryAndRecordsRecent() {
        val owner =
            RecentEmojiRecentsOwner(
                scope = scope,
                loadFromDisk = { listOf("👍") },
                saveToDisk = {},
            )
        runBlocking { owner.hydrateFromDisk() }
        val picked = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerEmojiPickerPane(
                    height = { ComposerEmojiPickerFallbackHeight },
                    alpha = 1f,
                    recentEmojis = owner.recents,
                    onEmojiUsed = owner::onEmojiUsed,
                    onEmojiPicked = { picked += it },
                    onBackspace = {},
                    onSearchActiveChange = {},
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        waitForBrowseGrid()
        openComposerSearch()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).performTextInput("happy")
        composeRule.waitUntil(5_000) { isDisplayed("😀") }
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_ROW_TEST_TAG).assertIsDisplayed()
        composeRule
            .onAllNodesWithTag(emojiPickerHeaderTestTag(EmojiCategory.SmileysAndPeople), useUnmergedTree = true)
            .assertCountEquals(0)

        composeRule.onNodeWithText("😀").performClick()
        composeRule.onNodeWithText("😀").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf("😀", "😀"), picked)
        assertEquals(listOf("😀", "👍"), owner.recents)
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).assertIsFocused()
        composeRule.onNodeWithText("happy").assertIsDisplayed()
    }

    /**
     * The open search reports the height of its field and row, not the pane's, so the composer
     * lifts by exactly that strip above the keyboard.
     */
    @Test
    fun composerSearchReportsItsContentHeightNotThePanes() {
        var reported = 0.dp
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerEmojiPickerPane(
                    height = { 600.dp },
                    alpha = 1f,
                    recentEmojis = emptyList(),
                    onEmojiUsed = {},
                    onEmojiPicked = {},
                    onBackspace = {},
                    onSearchActiveChange = {},
                    onSearchContentHeightChange = { reported = it },
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        waitForBrowseGrid()
        openComposerSearch()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_ROW_TEST_TAG).assertIsDisplayed()

        assertTrue("reported $reported", reported > 0.dp && reported < 200.dp)
    }

    /**
     * The composer pane opens on the full grid; its search icon opens a focused search field, and
     * closing that field returns to browsing with the query cleared (#3613).
     */
    @Test
    fun composerSearchOpensFromIconAndClosesBackToBrowsing() {
        val searchActive = mutableListOf<Boolean>()
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerEmojiPickerPane(
                    height = { ComposerEmojiPickerFallbackHeight },
                    alpha = 1f,
                    recentEmojis = emptyList(),
                    onEmojiUsed = {},
                    onEmojiPicked = {},
                    onBackspace = {},
                    onSearchActiveChange = { searchActive += it },
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        waitForBrowseGrid()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).assertDoesNotExist()

        openComposerSearch()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).assertIsFocused()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_OPEN_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).performTextInput("happy")
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_CLOSE_TEST_TAG, useUnmergedTree = true).performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("happy").assertDoesNotExist()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_OPEN_TEST_TAG).assertIsDisplayed()
        assertEquals(false, searchActive.last())

        openComposerSearch()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).assertIsFocused()
        composeRule.onNodeWithText("happy").assertDoesNotExist()
    }

    /** Choosing an emoji while configuring quick reactions does not count as using it. */
    @Test
    fun configureQuickReactionPurposeDoesNotRecordUsage() {
        var usedCount = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                EmojiPickerSheet(
                    onDismissRequest = {},
                    purpose = EmojiPickerPurpose.CONFIGURE_QUICK_REACTION,
                    recentEmojis = listOf("👍", "😂"),
                    onEmojiUsed = { usedCount++ },
                    onEmojiPicked = {},
                )
            }
        }
        waitForBrowseGrid()
        composeRule.onNodeWithText(string(R.string.emoji_category_recent)).assertIsDisplayed()
        composeRule.onNodeWithText("😀").performClick()
        composeRule.waitForIdle()

        assertEquals(0, usedCount)
    }

    /** Built-in recents draw artwork under their readable names and still deliver the literal shortcode. */
    @Test
    fun builtInRecentsRenderArtworkAndDeliverLiteralShortcodes() {
        val picked = mutableListOf<String>()
        val used = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                EmojiPickerContent(
                    onEmojiPicked = picked::add,
                    onEmojiUsed = used::add,
                    recentEmojis = listOf(":marmot:", ":wn:", "👍"),
                    modifier = Modifier.width(360.dp).height(400.dp).testTag("builtin.picker"),
                )
            }
        }
        waitForBrowseGrid()
        // Set tabs and set sections share these names, so pick from the Recent section by position.
        composeRule.onNodeWithTag(emojiPickerItemTestTag(EmojiCategory.Recent, 0)).performClick()
        composeRule.onNodeWithTag(emojiPickerItemTestTag(EmojiCategory.Recent, 1)).performClick()
        assertEquals(listOf(":marmot:", ":wn:"), picked)
        assertEquals(picked, used)
        composeRule
            .onNodeWithTag("builtin.picker")
            .captureRoboImage("src/test/snapshots/emoji_picker_builtin_recents.png")
    }

    /** Keeps the focused search cursor visible while verifying the literal choice and no recents mutation. */
    @Test
    fun builtInSearchConfiguresLiteralQuickReactionWithoutRecordingUsage() {
        var picked = ""
        val used = mutableListOf<String>()
        composeRule.setContent {
            // Only the screenshot fixture pins the caret phase; normal text editing still blinks.
            CompositionLocalProvider(LocalCursorBlinkEnabled provides false) {
                WhiteNoiseTheme {
                    EmojiPickerContent(
                        onEmojiPicked = { picked = it },
                        onEmojiUsed = used::add,
                        purpose = EmojiPickerPurpose.CONFIGURE_QUICK_REACTION,
                        modifier = Modifier.width(360.dp).height(400.dp).testTag("builtin.search"),
                    )
                }
            }
        }
        waitForBrowseGrid()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).performTextInput(":marmot:")
        val marmot = emojiPickerItemTestTag(BuiltinEmojiSet.Marmot, 0)
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithTag(marmot).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag(marmot).performClick()
        assertEquals(":marmot:", picked)
        assertEquals(emptyList<String>(), used)
        composeRule
            .onNodeWithTag("builtin.search")
            .captureRoboImage("src/test/snapshots/emoji_picker_builtin_search.png")
    }

    /** The group-image picker shows no shortcode artwork, under any name, in recents or search. */
    @Test
    fun groupImagePickerExcludesArtworkFromRecentsAndSearch() {
        composeRule.setContent {
            CompositionLocalProvider(LocalCustomEmoji provides customParty()) {
                WhiteNoiseTheme {
                    EmojiPickerContent(
                        onEmojiPicked = {},
                        purpose = EmojiPickerPurpose.GROUP_IMAGE,
                        recentEmojis = listOf(":marmot:", ":wn:", ":party:", "👍"),
                        modifier = Modifier.width(360.dp).height(400.dp),
                    )
                }
            }
        }
        waitForBrowseGrid()
        composeRule.onNodeWithText("👍").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription(string(R.string.emoji_name_marmot)).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(string(R.string.white_noise)).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("party").assertCountEquals(0)
        composeRule.onNodeWithTag(emojiPickerHeaderTestTag(EmojiCategory.Custom)).assertDoesNotExist()
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).performTextInput(":marmot:")
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(string(R.string.emoji_search_no_results)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(string(R.string.emoji_search_no_results)).assertIsDisplayed()
    }

    @Test
    fun customEmojiLeadBrowseAndSearchAndDeliverLiteralShortcodes() {
        val picked = mutableListOf<String>()
        composeRule.setContent {
            CompositionLocalProvider(LocalCustomEmoji provides customParty()) {
                WhiteNoiseTheme {
                    EmojiPickerContent(
                        onEmojiPicked = picked::add,
                        recentEmojis = listOf("👍"),
                        modifier = Modifier.width(360.dp).height(400.dp),
                    )
                }
            }
        }
        waitForBrowseGrid()
        composeRule.onNodeWithTag(emojiPickerItemTestTag(EmojiCategory.Custom, 0)).performClick()
        assertEquals(listOf(":party:"), picked)
        val customTop = composeRule.onNodeWithTag(emojiPickerHeaderTestTag(EmojiCategory.Custom)).getBoundsInRoot().top
        val recentTop = composeRule.onNodeWithTag(emojiPickerHeaderTestTag(EmojiCategory.Recent)).getBoundsInRoot().top
        assertTrue(customTop < recentTop)

        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_TEST_TAG).performTextInput("ART")
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodesWithTag(emojiPickerItemTestTag(EmojiCategory.Custom, 0))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag(emojiPickerItemTestTag(EmojiCategory.Custom, 0)).performClick()
        assertEquals(listOf(":party:", ":party:"), picked)
    }

    /** An installed pick uses its sendable artwork and disappears when the active library changes. */
    @Test
    fun installedEmojiCannotLeakThroughDeviceRecentsOrRenderOnlyFiles() {
        val code = ":forest-fox:"
        val legacy = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImageBitmap()
        val local = CustomEmojiSet(listOf(CustomEmoji(code, File("forest-fox.img"), legacy)))
        val art = EmojiArt.Decoded(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImageBitmap())
        val reads = mutableListOf<String>()
        val picked = mutableListOf<String>()
        val used = mutableListOf<String>()
        val installed =
            mutableStateOf<InstalledEmojiPicker?>(
                InstalledEmojiPicker(mapOf(code to installedEmojiFixture("forest-fox", "forest"))) {
                    reads.add(it.shortcode)
                    art
                },
            )
        val recents = mutableStateOf(emptyList<String>())
        composeRule.setContent {
            CompositionLocalProvider(LocalCustomEmoji provides local) {
                WhiteNoiseTheme {
                    ComposerEmojiLibrary(installed.value) {
                        EmojiPickerContent(
                            onEmojiPicked = picked::add,
                            onEmojiUsed = used::add,
                            recentEmojis = recents.value,
                            modifier = Modifier.width(360.dp).height(400.dp),
                        )
                    }
                }
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithContentDescription("forest fox").fetchSemanticsNodes().isNotEmpty()
        }
        val forest = InstalledEmojiSetTab("forest", "Forest friends", code)
        composeRule.onNodeWithTag(emojiPickerItemTestTag(forest, 0)).performClick()
        assertEquals(listOf(code), picked)
        assertTrue(reads.isNotEmpty())
        assertTrue(used.isEmpty())

        composeRule.runOnIdle {
            installed.value = null
            recents.value = listOf(code)
        }
        composeRule.onNodeWithTag(emojiPickerHeaderTestTag(forest)).assertDoesNotExist()
        composeRule.onNodeWithTag(emojiPickerHeaderTestTag(EmojiCategory.Custom)).assertDoesNotExist()
        composeRule.onNodeWithTag(emojiPickerHeaderTestTag(EmojiCategory.Recent)).assertDoesNotExist()
    }

    private fun customParty(): CustomEmojiSet {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        return CustomEmojiSet(listOf(CustomEmoji(":party:", File("party.png"), bitmap.asImageBitmap())))
    }

    /** Opens the composer pane's search from its category bar icon. */
    private fun openComposerSearch() {
        composeRule.onNodeWithTag(EMOJI_PICKER_SEARCH_OPEN_TEST_TAG).performClick()
        composeRule.waitForIdle()
    }

    /** Waits until the catalog has loaded; set sections sit above Smileys, so its header may be off-screen. */
    private fun waitForBrowseGrid() {
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodesWithTag(emojiPickerCategoryTestTag(EmojiCategory.SmileysAndPeople))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    /** Scrolls the browse grid to Smileys through its category tab. */
    private fun showSmileys() {
        composeRule.onNodeWithTag(emojiPickerCategoryTestTag(EmojiCategory.SmileysAndPeople)).performClick()
        composeRule.waitUntil(5_000) { isDisplayed("😀") }
    }

    private fun isDisplayed(text: String): Boolean {
        val node = composeRule.onNodeWithText(text)
        return runCatching { node.assertIsDisplayed() }.isSuccess
    }
}
