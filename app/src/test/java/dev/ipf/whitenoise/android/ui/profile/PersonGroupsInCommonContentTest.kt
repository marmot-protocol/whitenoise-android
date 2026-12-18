package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Presentation never turns unknown membership into a confirmed empty result or an implied add operation. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PersonGroupsInCommonContentTest {
    @get:Rule val composeRule = createComposeRule()

    /** Each row opens only the given native identity; Add is a separate explicit callback. */
    @Test fun openingAGroupDoesNotInvokeAdd() {
        val opened = mutableListOf<String>()
        var adds = 0
        composeRule.setUiOtherContent {
            PersonGroupsInCommonContent(
                listOf(PersonSharedGroupRow("native-group", "Friends")),
                false,
                {},
                opened::add,
                { adds++ },
                {},
            )
        }
        val row = composeRule.onNodeWithTag("groups_in_common.group.native-group", useUnmergedTree = false)
        // Besides the avatar's initial, a shared group row reads as its title alone, with no member count line.
        val texts = row.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
        assertEquals(listOf("F", "Friends"), texts)
        row.performClick()
        assertEquals(listOf("native-group"), opened)
        assertEquals(0, adds)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.onNodeWithText(context.getString(R.string.profile_add_to_another_group)).performClick()
        assertEquals(1, adds)
    }

    /** A shared group reads like the chat list: title, last message, timestamp and unread count, and opens on tap. */
    @Test fun sharedGroupUsesTheChatListRow() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val opened = mutableListOf<String>()
        composeRule.setUiOtherContent {
            PersonGroupsInCommonContent(
                rows =
                    listOf(sharedGroupRow(sharedGroupChat("book-club", "Book club", "Chapter six tonight", true))),
                unresolved = false,
                onBack = {},
                onOpen = opened::add,
                onAdd = {},
                onRetry = {},
                appState = ChatRowPortFixtures.state(context),
            )
        }
        composeRule.onNodeWithText("Book club").assertIsDisplayed()
        composeRule.onNodeWithText("Chapter six tonight", substring = true).assertIsDisplayed()
        val unread = context.resources.getQuantityString(R.plurals.unread_messages_count, 3, 3)
        composeRule.onAllNodesWithContentDescription(unread, useUnmergedTree = true).onFirst().assertExists()
        composeRule.onNodeWithTag("groups_in_common.group.book-club").performClick()
        assertEquals(listOf("book-club"), opened)
    }

    /** Failed or pending roster evidence has Retry and cannot claim there are no shared groups. */
    @Test fun unresolvedRosterRetainsRetryWithoutClaimingEmpty() {
        var retries = 0
        composeRule.setUiOtherContent { PersonGroupsInCommonContent(emptyList(), true, {}, {}, {}, { retries++ }) }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        composeRule.onNodeWithText(context.getString(R.string.person_no_groups_in_common)).assertDoesNotExist()
        composeRule.onNodeWithTag("groups_in_common.retry").performClick()
        assertEquals(1, retries)
    }

    @Test fun removalOverflowNeverNavigatesOrAddsAndNamesItsExactTarget() {
        var opens = 0
        var adds = 0
        val removals = mutableListOf<String>()
        composeRule.setUiOtherContent {
            PersonGroupsInCommonContent(
                rows = listOf(sharedGroupRow(sharedGroupChat("friends", "Friends", "See you at eight"))),
                unresolved = false,
                onBack = {},
                onOpen = { opens++ },
                onAdd = { adds++ },
                onRetry = {},
                removeLabel = { "Remove River from ${it.title}" },
                onRemove = removals::add,
                canRemove = { true },
                appState = ChatRowPortFixtures.state(ApplicationProvider.getApplicationContext()),
            )
        }
        composeRule.onNodeWithTag("groups_in_common.menu.friends").performClick()
        composeRule.onNodeWithText("Remove River from Friends").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("friends"), removals)
            assertEquals(0, opens)
            assertEquals(0, adds)
        }
    }

    @Test fun unauthorizedGroupKeepsSafeNavigationWithoutRemovalMenu() {
        var opens = 0
        composeRule.setUiOtherContent {
            PersonGroupsInCommonContent(
                rows = listOf(sharedGroupRow(sharedGroupChat("friends", "Friends", "See you at eight"))),
                unresolved = false,
                onBack = {},
                onOpen = { opens++ },
                onAdd = {},
                onRetry = {},
                removeLabel = { "Remove River from ${it.title}" },
                onRemove = {},
                canRemove = { false },
                appState = ChatRowPortFixtures.state(ApplicationProvider.getApplicationContext()),
            )
        }
        composeRule.onNodeWithTag("groups_in_common.menu.friends").assertDoesNotExist()
        composeRule.onNodeWithTag("groups_in_common.group.friends").performClick()
        assertEquals(1, opens)
    }

    /** In AMOLED, both empty ("Add to group") and populated ("Add to another group") footers invoke Add (#5200). */
    @Test fun amoledGroupsInCommonFootersInvokeAddForBothLabels() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var adds = 0
        var populated by mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                PersonGroupsInCommonContent(
                    rows =
                        if (populated) {
                            listOf(sharedGroupRow(sharedGroupChat("friends", "Friends", "See you at eight")))
                        } else {
                            emptyList()
                        },
                    unresolved = false,
                    onBack = {},
                    onOpen = {},
                    onAdd = { adds += 1 },
                    onRetry = {},
                    appState = ChatRowPortFixtures.state(context),
                )
            }
        }
        composeRule.onNodeWithText(context.getString(R.string.person_add_to_group)).assertIsDisplayed().performClick()
        assertEquals(1, adds)

        populated = true
        composeRule.waitForIdle()
        composeRule
            .onNodeWithText(context.getString(R.string.profile_add_to_another_group))
            .assertIsDisplayed()
            .performClick()
        assertEquals(2, adds)
    }
}
