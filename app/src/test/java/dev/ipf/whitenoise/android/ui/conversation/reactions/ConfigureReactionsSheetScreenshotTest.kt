package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.core.RecentEmojiList
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The quick-reaction editor keeps the six standard slots and lets users add or remove two optional ones (#3279). */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ConfigureReactionsSheetScreenshotTest : ShotsComposeV2Test() {
    /** With six choices the add slot asks the caller to fill the seventh slot from the current draft. */
    @Test fun addSlotPicksTheNextOptionalSlot() {
        val picks = mutableListOf<Pair<Int, List<String>>>()
        render(current = RecentEmojiList.DefaultQuickChoices, onPickSlot = { index, draft -> picks += index to draft })
        captureScreenRoboImage("src/test/snapshots/configure_reactions_six_light.png")
        composeRule.onNodeWithContentDescription("Add a reaction").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(6 to RecentEmojiList.DefaultQuickChoices), picks)
    }

    /** Eight choices fill every slot, so the add slot disappears and both optional slots offer removal. */
    @Test fun removingAnOptionalSlotAppliesTheRemainingChoicesInOrder() {
        val applied = mutableListOf<List<String>>()
        render(current = EIGHT_CHOICES, darkTheme = true, onApply = { applied += it })
        composeRule.onNodeWithTag(CONFIGURE_REACTIONS_ADD_SLOT_TAG).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Remove reaction 8, ✅").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/configure_reactions_eight_dark.png")
        composeRule.onNodeWithContentDescription("Remove reaction 7, 🚀").performClick()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(RecentEmojiList.DefaultQuickChoices + "✅"), applied)
    }

    /** The six standard slots are replace-only, so they never offer a remove button. */
    @Test fun standardSlotsCannotBeRemoved() {
        render(current = RecentEmojiList.DefaultQuickChoices)
        RecentEmojiList.DefaultQuickChoices.forEachIndexed { index, emoji ->
            composeRule.onNodeWithContentDescription("Remove reaction ${index + 1}, $emoji").assertDoesNotExist()
        }
    }

    /** An optional shortcode slot's remove button names the emoji readably, never as a raw `:shortcode:`. */
    @Test fun optionalShortcodeSlotRemoveButtonUsesItsReadableName() {
        render(current = RecentEmojiList.DefaultQuickChoices + listOf(":marmot:", ":party_parrot:"))
        composeRule.onNodeWithContentDescription("Remove reaction 7, Marmot").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Remove reaction 8, party parrot").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Remove reaction 7, :marmot:").assertDoesNotExist()
    }

    /** Reset drops the optional slots and returns to exactly the six defaults. */
    @Test fun resetReturnsToTheSixDefaults() {
        val applied = mutableListOf<List<String>>()
        render(current = EIGHT_CHOICES, onApply = { applied += it })
        composeRule.onNodeWithText("Reset").performClick()
        composeRule.onNodeWithTag(CONFIGURE_REACTIONS_ADD_SLOT_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Done").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(RecentEmojiList.DefaultQuickChoices), applied)
    }

    /** AMOLED keeps the optional slots and their remove buttons outlined against black. */
    @Test fun eightChoicesAmoled() {
        render(current = EIGHT_CHOICES, darkTheme = true, amoled = true)
        captureScreenRoboImage("src/test/snapshots/configure_reactions_eight_amoled.png")
    }

    /** RTL at a large font scale wraps every slot, the remove buttons and the add slot inside the sheet. */
    @Config(fontScale = LARGE_FONT_SCALE)
    @Test
    fun sevenChoicesRtlLargeFont() {
        render(
            current = EIGHT_CHOICES.take(7),
            fontScale = LARGE_FONT_SCALE,
            layoutDirection = LayoutDirection.Rtl,
        )
        composeRule.onNodeWithTag(CONFIGURE_REACTIONS_ADD_SLOT_TAG).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Remove reaction 7, 🚀").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/configure_reactions_seven_rtl_large_font.png")
    }

    /** Selecting the shortcut only changes the draft. Reset clears the selection. */
    @Test
    fun doubleTapChoiceRemainsADraftUntilDone() {
        val selected = mutableListOf<String?>()
        val applied = mutableListOf<List<String>>()
        render(
            current = RecentEmojiList.DefaultQuickChoices,
            onApply = { applied += it },
            onDoubleTapChange = { selected += it },
        )
        composeRule.onNodeWithText("Double-tap reaction").performClick()
        composeRule.onNodeWithText("😂").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("😂").assertIsDisplayed()
        assertEquals(listOf("😂"), selected)
        assertEquals(emptyList<List<String>>(), applied)
        composeRule.onNodeWithText("Reset").performClick()
        assertEquals(listOf("😂", null), selected)
    }

    /** Removing the chosen slot also clears the shortcut, even if the emoji is added again later. */
    @Test
    fun removingSelectedReactionClearsShortcut() {
        val changes = mutableListOf<String?>()
        render(current = EIGHT_CHOICES, initialReaction = "🚀", onDoubleTapChange = { changes += it })
        composeRule.onNodeWithContentDescription("Remove reaction 7, 🚀").performClick()
        composeRule.onNodeWithText("Off").assertIsDisplayed()
        assertEquals(listOf<String?>(null), changes)
    }

    private fun render(
        current: List<String>,
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        onApply: (List<String>) -> Unit = {},
        initialReaction: String? = null,
        onDoubleTapChange: (String?) -> Unit = {},
        onPickSlot: (Int, List<String>) -> Unit = { _, _ -> },
    ) {
        val reaction = mutableStateOf(initialReaction)
        composeRule.setContent {
            ShotsTheme(
                darkTheme = darkTheme,
                amoled = amoled,
                fontScale = fontScale,
                rtl = layoutDirection == LayoutDirection.Rtl,
            ) {
                ConfigureReactionsSheet(
                    current = current,
                    onDismiss = {},
                    onApply = onApply,
                    doubleTapReaction = reaction.value,
                    onDoubleTapChange = {
                        reaction.value = it
                        onDoubleTapChange(it)
                    },
                    onPickSlot = onPickSlot,
                )
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val LARGE_FONT_SCALE = 1.5f
        val EIGHT_CHOICES = RecentEmojiList.DefaultQuickChoices + listOf("🚀", "✅")
    }
}
