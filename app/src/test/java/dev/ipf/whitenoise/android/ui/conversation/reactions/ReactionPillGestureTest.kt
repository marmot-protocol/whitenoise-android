package dev.ipf.whitenoise.android.ui.conversation.reactions

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.AccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ReactionTally
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleSelectionTapTarget
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageReactionSummary
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One gesture model for every reaction pill: a tap shows who reacted and a hold offers reactions, never both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ReactionPillGestureTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val details = mutableListOf<String?>()
    private var holds = 0

    /** Own and other people's pills both open details on their emoji; neither tap reaches the reaction picker. */
    @Test fun tapOpensDetailsOnTheTappedEmojiForOwnAndOthersReactions() {
        renderFlow(listOf(ReactionTally("👍", 2, mine = true), ReactionTally("🔥", 1, mine = false)))

        pill(0).assertIsSelected().performTouchInput { click() }
        pill(1).assertIsNotSelected().performTouchInput { click() }

        composeRule.runOnIdle {
            assertEquals(listOf<String?>("👍", "🔥"), details)
            assertEquals(0, holds)
        }
    }

    /** A hold offers reactions once; releasing it cannot also open the reactor sheet. */
    @Test fun holdOffersReactionsWithoutOpeningDetails() {
        renderFlow(listOf(ReactionTally("👍", 1, mine = true), ReactionTally("🔥", 3, mine = false)))

        pill(0).performTouchInput { longClick() }
        pill(1).performTouchInput { longClick() }

        composeRule.runOnIdle {
            assertEquals(2, holds)
            assertEquals(emptyList<String?>(), details)
        }
    }

    /** Screen readers get both actions under their own labels, with the same outcomes as touch. */
    @Test fun accessibilityActionsMatchTouch() {
        renderFlow(listOf(ReactionTally("👍", 1, mine = false)))

        pill(0)
            .assert(actionLabel(SemanticsActions.OnClick, context.getString(R.string.view_reactors)))
            .assert(actionLabel(SemanticsActions.OnLongClick, context.getString(R.string.message_react)))
            .performClick()
        pill(0).performSemanticsAction(SemanticsActions.OnLongClick) { it() }

        composeRule.runOnIdle {
            assertEquals(listOf<String?>("👍"), details)
            assertEquals(1, holds)
        }
    }

    /** Read-only rows keep reactor details but expose no way to change reactions. */
    @Test fun readOnlyShowsDetailsWithoutAHoldAction() {
        renderFlow(listOf(ReactionTally("👍", 1, mine = true)), canReact = false)

        pill(0)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
            .performTouchInput { click() }

        composeRule.runOnIdle {
            assertEquals(listOf<String?>("👍"), details)
            assertEquals(0, holds)
        }
    }

    /** Four emoji pills each open their own filter; the "+N" overflow pill opens All; a hold there still reacts. */
    @Test fun multipleEmojiAndOverflowOpenTheMatchingFilter() {
        val tallies = listOf("👍", "🔥", "😂", "🎉", "😮", "😢").map { ReactionTally(it, 1, mine = it == "😢") }
        renderFlow(tallies)

        composeRule.onAllNodes(anyPill).fetchSemanticsNodes().let {
            assertEquals(MAX_VISIBLE_REACTIONS + 1, it.size)
        }
        (0 until MAX_VISIBLE_REACTIONS).forEach { pill(it).performTouchInput { click() } }
        pill(MAX_VISIBLE_REACTIONS).assertIsSelected().performTouchInput { click() }
        pill(MAX_VISIBLE_REACTIONS).performTouchInput { longClick() }

        composeRule.runOnIdle {
            assertEquals(listOf("👍", "🔥", "😂", "🎉", null), details)
            assertEquals(1, holds)
        }
    }

    /** A custom-emoji pill reports its shortcode to the reactor sheet like any other emoji. */
    @Test fun customEmojiOpensItsOwnFilter() {
        renderFlow(listOf(ReactionTally(":party:", 2, mine = false, reactionMessageIdHex = "aa".repeat(32))))

        pill(0).performTouchInput { click() }
        pill(0).performTouchInput { longClick() }

        composeRule.runOnIdle {
            assertEquals(listOf<String?>(":party:"), details)
            assertEquals(1, holds)
        }
    }

    /** A message without reactions draws no pills, leaving the message's own hold to offer reactions. */
    @Test fun noReactionsDrawNoPills() {
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    Flow(emptyList(), canReact = true)
                    ReactionPillRow(emptyList(), true, { details += it })
                }
            }
        }

        composeRule.onAllNodes(anyPill).fetchSemanticsNodes().let {
            assertEquals(0, it.size)
        }
    }

    /** A message bubble's pills leave holds to the enclosing message row, which offers its reaction menu. */
    @Test fun messageSummaryLeavesHoldsToTheMessageRow() {
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    MessageReactionSummary(
                        listOf(ReactionTally("👍", 1, mine = true)),
                        false,
                        onClick = { details += it },
                    )
                }
            }
        }

        pill(0)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
            .performTouchInput { click() }

        composeRule.runOnIdle { assertEquals(listOf<String?>("👍"), details) }
    }

    /** While batch selection is active, the row's selection target owns taps and holds on its reaction pills. */
    @Test fun selectionModeOwnsPillGestures() {
        var toggles = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxWidth()) {
                    Column {
                        Text("Message")
                        MessageReactionSummary(
                            listOf(ReactionTally("👍", 1, mine = true)),
                            false,
                            onClick = { details += it },
                        )
                    }
                    MessageBubbleSelectionTapTarget(
                        selected = false,
                        batchSelectable = true,
                        contentDescription = "Message",
                        onToggleSelection = { toggles++ },
                    )
                }
            }
        }

        pill(0).performTouchInput { click() }
        pill(0).performTouchInput { longClick() }

        composeRule.runOnIdle {
            assertEquals(emptyList<String?>(), details)
            assertEquals(2, toggles)
        }
    }

    private fun renderFlow(
        tallies: List<ReactionTally>,
        canReact: Boolean = true,
    ) {
        composeRule.setContent { WhiteNoiseTheme { Flow(tallies, canReact) } }
    }

    @Composable
    private fun Flow(
        tallies: List<ReactionTally>,
        canReact: Boolean,
    ) {
        ReactionPillFlow(tallies, { details += it }, onReact = { holds += 1 }.takeIf { canReact })
    }

    private fun pill(index: Int) = composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:$index")

    private val anyPill =
        SemanticsMatcher("any reaction pill") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(REACTION_PILL_TEST_TAG) == true
        }

    private fun actionLabel(
        key: SemanticsPropertyKey<AccessibilityAction<() -> Boolean>>,
        label: String,
    ) = SemanticsMatcher("${key.name} labelled $label") { it.config.getOrNull(key)?.label == label }
}
