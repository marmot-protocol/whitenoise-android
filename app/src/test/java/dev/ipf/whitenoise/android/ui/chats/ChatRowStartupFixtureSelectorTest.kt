package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionCollection
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationActivity
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The populated startup benchmark accepts its fixture name only inside a `chat.row.<group id>` row
 * (`WhiteNoiseJourneys.requirePopulatedLocalList`), on the text node itself or one of its ancestors. The
 * empty-list heading must never satisfy it, even when the fixture group shares the heading's text, while a
 * real row with that name must, in both the merged and the unmerged semantics tree.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatRowStartupFixtureSelectorTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val emptyHeading get() = context.getString(R.string.chat_rows_no_chats_title)

    @Test fun emptyHeadingIsNotAPopulatedFixtureRow() {
        composeRule.setContent { WhiteNoiseTheme { EmptyChats(onCreate = {}) } }

        // A bare text match, as the benchmark used before, accepts the empty list.
        assertEquals(1, composeRule.onAllNodesWithText(emptyHeading, useUnmergedTree = true).fetchCount())
        for (unmerged in listOf(true, false)) {
            assertEquals(0, composeRule.fixtureRowTitles(emptyHeading, unmerged).fetchCount())
        }
    }

    @Test fun rowNamedLikeTheEmptyHeadingIsAPopulatedFixtureRow() {
        val state = ChatRowPortFixtures.state(context)
        // Production rows are tagged with the hex group id; the shared fixture's "g1" would not match.
        val item = ChatRowPortFixtures.item().let { it.copy(group = it.group.copy(groupIdHex = "a".repeat(64))) }
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    ChatRow(
                        item = item,
                        appState = state,
                        titleOverride = emptyHeading,
                        onClick = {},
                        onOpenProfile = {},
                        dictationActivity = ConversationDictationActivity.Listening,
                    )
                }
            }
        }

        for (unmerged in listOf(true, false)) {
            assertEquals(1, composeRule.fixtureRowTitles(emptyHeading, unmerged).fetchCount())
        }
        assertFalse("nested row status tags are not rows", CHAT_ROW_TAG.matches("chat.row.dictation.listening"))
    }

    private fun ComposeContentTestRule.fixtureRowTitles(
        name: String,
        useUnmergedTree: Boolean,
    ) = onAllNodes(hasText(name) and (chatRow or hasAnyAncestor(chatRow)), useUnmergedTree)

    private fun SemanticsNodeInteractionCollection.fetchCount() = fetchSemanticsNodes().size

    private companion object {
        /** Mirrors the benchmark's row selector. */
        val CHAT_ROW_TAG = Regex("chat\\.row\\.[0-9A-Fa-f]+")
        val chatRow =
            SemanticsMatcher("is a chat.row.<group id> row") { node ->
                node.config.getOrNull(SemanticsProperties.TestTag)?.let(CHAT_ROW_TAG::matches) == true
            }
    }
}
