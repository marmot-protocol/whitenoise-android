package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The mention box is a plain lazy list of matching names with no heading or secondary line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class MentionPickerLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Refining a scrolled result set reveals the first new match. */
    @Test
    fun changedMatchesStartAtTheFirstResult() {
        var matches by mutableStateOf((1..5).map(::candidate))
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.height(112.dp)) {
                    MentionPicker(candidates = matches, onPick = {})
                }
            }
        }
        composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).performScrollToNode(hasText("Member 5"))
        composeRule.onNodeWithText("Member 5").assertIsDisplayed()
        composeRule.runOnIdle { matches = (6..10).map(::candidate) }
        composeRule.onNodeWithText("Member 6").assertIsDisplayed()
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun candidate(index: Int) =
        MentionComposer.Candidate(
            accountIdHex = index.toString().repeat(64).take(64),
            npub = "npub1$index",
            displayName = "Member $index",
            nip05 = "member$index@example.com",
        )

    /** Matches beyond the fifth remain scrollable and selectable, and nip-05 subtitles stay hidden (#5201). */
    @Test
    fun allMatchesRemainScrollableAndSelectableWithoutSecondaryLines() {
        val candidates = (1..10).map(::candidate)
        val picked = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                MentionPicker(candidates = candidates, onPick = { picked += it.displayName })
            }
        }

        composeRule.onAllNodesWithText("member1@example.com").assertCountEquals(0)
        composeRule.onNodeWithTag(MENTION_PICKER_LIST_TAG).performScrollToNode(hasText("Member 8"))
        composeRule.onNodeWithText("Member 8").assertIsDisplayed().performClick()
        assertEquals(listOf("Member 8"), picked)
    }

    /** Picking a row reports that candidate through the row's accessible label. */
    @Test
    fun pickingARowReportsItsCandidate() {
        val picked = mutableListOf<String>()
        val candidates = (1..2).map(::candidate)
        composeRule.setContent {
            WhiteNoiseTheme {
                MentionPicker(candidates = candidates, onPick = { picked += it.displayName })
            }
        }

        composeRule
            .onNodeWithContentDescription(context.getString(R.string.mention_picker_member, "Member 2"))
            .performClick()
        assertEquals(listOf("Member 2"), picked)
    }
}
