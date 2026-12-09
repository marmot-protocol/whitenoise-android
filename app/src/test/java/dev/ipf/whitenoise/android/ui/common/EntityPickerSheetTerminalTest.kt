package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class EntityPickerSheetTerminalTest {
    @get:Rule val rule = createComposeRule()

    @Test fun doneRejectsRetainedRowActionWhileTheSheetHides() = verifyTerminal("Done")

    @Test fun closeRejectsRetainedRowActionWhileTheSheetHides() = verifyTerminal("Close")

    /** Searching from Selected returns to All so unpicked chats can be found; choosing Selected clears the search. */
    @Test
    fun searchLeavesSelectedAndSelectedClearsSearch() {
        rule.setContent {
            WhiteNoiseTheme {
                WhiteNoiseEntityPickerSheet(
                    title = "Included chats",
                    items =
                        listOf(
                            WhiteNoisePickerItem("garden", "Garden planning"),
                            WhiteNoisePickerItem("book", "Book club"),
                        ),
                    selectedIds = setOf("garden"),
                    multiple = true,
                    onSelect = {},
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithTag("selection.filter.selected").performClick()
        rule.onNodeWithText("Book club").assertDoesNotExist()
        rule.onNodeWithTag("entity.search").performClick().performTextInput("Book")
        rule.onNodeWithText("Book club").assertExists()
        rule.onNodeWithTag("selection.filter.all").assertIsSelected()
        rule.onNodeWithTag("selection.filter.selected").performClick()
        rule.onNodeWithText("Garden planning").assertExists()
        rule.onNodeWithText("Book club").assertDoesNotExist()
    }

    @Test
    fun filteredRowsKeepTheirSelectionAndDisabledState() {
        val selected = mutableStateOf(setOf("garden"))
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                WhiteNoiseEntityPickerSheet(
                    title = "Included chats",
                    items =
                        listOf(
                            WhiteNoisePickerItem("garden", "Garden planning"),
                            WhiteNoisePickerItem("book", "Book club"),
                            WhiteNoisePickerItem("film", "Film club", enabled = false),
                        ),
                    selectedIds = selected.value,
                    multiple = true,
                    onSelect = { id ->
                        selected.value = if (id in selected.value) selected.value - id else selected.value + id
                    },
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithTag("entity.search").performClick().performTextInput("club")
        rule.onNodeWithTag("entity.choice.garden").assertDoesNotExist()
        val enabled = rule.onNodeWithTag("entity.choice.book").assertIsOff()
        enabled.performTouchInput { click(Offset(4f, center.y)) }
        enabled.assertIsOn()
        rule.onNodeWithTag("entity.choice.film").assertIsNotEnabled().performTouchInput { click() }
        rule.runOnIdle { assertEquals(setOf("garden", "book"), selected.value) }
        enabled.performTouchInput { click(Offset(4f, center.y)) }
        enabled.assertIsOff()
        rule.runOnIdle { assertEquals(setOf("garden"), selected.value) }
    }

    @Test
    fun singleChoiceSelectsAndClosesTheSheet() {
        val selection = mutableStateOf<String?>(null)
        rule.setContent {
            WhiteNoiseTheme {
                if (selection.value == null) {
                    WhiteNoiseEntityPickerSheet(
                        title = "Choose people",
                        items = listOf(WhiteNoisePickerItem("person", "Sample person")),
                        onSelect = { selection.value = it },
                        onDismiss = {},
                    )
                }
            }
        }
        rule.onNodeWithTag("entity.choice.person").performClick()
        rule.onNodeWithTag("sheet.surface").assertDoesNotExist()
        rule.runOnIdle { assertEquals("person", selection.value) }
    }

    /** Taps [action], then checks rows ignore input during the hide and the matching callback runs once. */
    @Suppress("LongMethod")
    private fun verifyTerminal(action: String) {
        val shown = mutableStateOf(true)
        val selected = mutableStateOf(emptySet<String>())
        var done = 0
        var dismissed = 0
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                if (shown.value) {
                    WhiteNoiseEntityPickerSheet(
                        title = "Choose people",
                        items = listOf(WhiteNoisePickerItem("person", "Sample person")),
                        selectedIds = selected.value,
                        multiple = true,
                        onSelect = { id -> selected.value = selected.value + id },
                        onDone = {
                            done++
                            shown.value = false
                        },
                        onDismiss = {
                            dismissed++
                            shown.value = false
                        },
                    )
                }
            }
        }
        rule.waitForIdle()
        val retainedRowAction =
            rule
                .onNode(hasText("Sample person") and hasClickAction())
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        rule.mainClock.autoAdvance = false
        if (action == "Done") {
            rule.onNodeWithText("Done", substring = true).performClick()
        } else {
            rule.onNodeWithTag("sheet.header").assertExists()
            rule
                .onNode(
                    androidx.compose.ui.test
                        .hasContentDescription("Close"),
                ).performClick()
        }
        rule.mainClock.advanceTimeBy(80)
        // The actual Material window remains present while its accepted hide is in flight.
        rule.onNodeWithTag("sheet.surface").assertExists()
        rule.onNode(hasText("Sample person") and hasClickAction()).assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(0, done)
            assertEquals(0, dismissed)
            assertTrue(retainedRowAction())
            assertEquals(emptySet<String>(), selected.value)
        }
        rule.mainClock.advanceTimeBy(800)
        rule.runOnIdle {
            assertEquals(if (action == "Done") 1 else 0, done)
            assertEquals(if (action == "Close") 1 else 0, dismissed)
        }
        rule.onNodeWithTag("sheet.surface").assertDoesNotExist()
        rule.mainClock.advanceTimeBy(800)
        rule.runOnIdle { assertEquals(1, done + dismissed) }
    }
}
