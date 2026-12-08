package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.FOLLOWED_PERSON_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.IdentityName
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.NameWithReadyToChat
import dev.ipf.whitenoise.android.ui.common.READY_TO_CHAT_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.ReadyPeople
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * A person row shows the Ready to chat icon only for a follow MDK reports ready, read with the row, and keeps it apart
 * from the followed badge's `You follow` state. The icon sits at the end of the name line, so a row or a profile name
 * keeps its height with or without it, and a long row name is shortened to make room.
 */
@RunWith(RobolectricTestRunner::class)
class PersonRowReadyToChatTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The row announces readiness and following independently. */
    @Test fun onlyTheReadyFollowCarriesTheIconAndFollowedStaysSeparate() {
        val followedLabel = context.getString(R.string.user_search_you_follow)
        val readyLabel = context.getString(R.string.friends_on_marmot_ready_label)
        composeRule.setUiOtherContent {
            Surface {
                CompositionLocalProvider(
                    LocalFollowedPeople provides FollowedPeople.of(listOf(READY_HEX, UNAVAILABLE_HEX), null),
                    LocalReadyPeople provides ReadyPeople.of(listOf(READY_HEX), null),
                ) {
                    Column {
                        row("Alice", READY_HEX, READY_ROW)
                        row("Grace", UNAVAILABLE_HEX, UNAVAILABLE_ROW)
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag(READY_ROW)
            .assert(hasContentDescription(readyLabel))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, followedLabel))
        composeRule
            .onNodeWithTag(UNAVAILABLE_ROW)
            .assert(!hasContentDescription(readyLabel))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, followedLabel))
        composeRule.onAllNodes(hasTestTag(READY_TO_CHAT_TEST_TAG), useUnmergedTree = true).assertCountEquals(1)
    }

    /** Readiness text never announces that the viewer follows someone. */
    @Test fun aReadyPersonTheAccountDoesNotFollowHasNoFollowedState() {
        val readyLabel = context.getString(R.string.friends_on_marmot_ready_label)
        composeRule.setUiOtherContent {
            Surface {
                CompositionLocalProvider(LocalReadyPeople provides ReadyPeople.of(listOf(READY_HEX), null)) {
                    row("Alice", READY_HEX, READY_ROW)
                }
            }
        }
        composeRule
            .onNodeWithTag(READY_ROW)
            .assert(hasContentDescription(readyLabel))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
    }

    /** At large font scale on a narrow screen, the icon stays beside a long name. */
    @Test fun theIconKeepsTheRowHeight() {
        composeRule.setUiOtherContent(fontScale = LARGEST_FONT_SCALE) {
            Surface {
                CompositionLocalProvider(LocalReadyPeople provides ReadyPeople.of(listOf(READY_HEX), null)) {
                    Column(Modifier.width(288.dp)) {
                        row(LONG_NAME, READY_HEX, READY_ROW)
                        row(LONG_NAME, UNAVAILABLE_HEX, UNAVAILABLE_ROW)
                    }
                }
            }
        }
        val readyRow = composeRule.onNodeWithTag(READY_ROW).getBoundsInRoot()
        val plainRow = composeRule.onNodeWithTag(UNAVAILABLE_ROW).getBoundsInRoot()
        assertEquals(plainRow.bottom - plainRow.top, readyRow.bottom - readyRow.top)
        val icon = composeRule.onNodeWithTag(READY_TO_CHAT_TEST_TAG, useUnmergedTree = true).getBoundsInRoot()
        val readyName =
            composeRule
                .onNode(hasText(LONG_NAME) and hasAnyAncestor(hasTestTag(READY_ROW)), useUnmergedTree = true)
                .getBoundsInRoot()
        assertTrue("The icon follows the title", icon.left >= readyName.right && icon.right > icon.left)
        assertEquals((readyName.top + readyName.bottom).value, (icon.top + icon.bottom).value, 2f)
    }

    /** A wrapped profile name keeps its line count as readiness changes. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theIconKeepsTheProfileNameHeight() {
        composeRule.setUiOtherContent(fontScale = LARGEST_FONT_SCALE) {
            Surface {
                Column(Modifier.width(288.dp)) {
                    listOf(true, false).forEach { ready ->
                        NameWithReadyToChat(
                            ready,
                            MaterialTheme.typography.headlineSmall,
                            Modifier.testTag("profile-name-$ready"),
                            centered = true,
                        ) { IdentityName(PROFILE_NAME, it, maxLines = Int.MAX_VALUE) }
                    }
                }
            }
        }
        val ready = composeRule.onNodeWithTag("profile-name-true").getUnclippedBoundsInRoot()
        val plain = composeRule.onNodeWithTag("profile-name-false").getUnclippedBoundsInRoot()
        val icon = composeRule.onNodeWithTag(READY_TO_CHAT_TEST_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(plain.bottom - plain.top, ready.bottom - ready.top)
        val name =
            composeRule.onNode(
                hasText(PROFILE_NAME) and hasAnyAncestor(hasTestTag("profile-name-true")),
                useUnmergedTree = true,
            )
        val layouts = mutableListOf<TextLayoutResult>()
        name.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("The fixture has more than one line", layout.lineCount > 1)
        val firstLineTop = name.getUnclippedBoundsInRoot().top
        val firstLineBottom = firstLineTop + with(composeRule.density) { layout.getLineBottom(0).toDp() }
        val iconCenter = (icon.top + icon.bottom) / 2
        assertTrue("The icon aligns with the first line", iconCenter in firstLineTop..firstLineBottom)
    }

    /** Renders the production recipient row with neither a subtitle nor a trailing control. */
    @Composable
    private fun row(
        title: String,
        accountIdHex: String,
        tag: String,
    ) = PersonRow(
        title = title,
        subtitle = null,
        avatarSeed = accountIdHex,
        avatarUrl = null,
        followedAccount = accountIdHex,
        readyAccount = accountIdHex,
        onClick = {},
        modifier = Modifier.testTag(tag),
    )

    private companion object {
        const val READY_ROW = "ready-row"
        const val UNAVAILABLE_ROW = "unavailable-row"
        val READY_HEX = "aa".repeat(32)
        val UNAVAILABLE_HEX = "bb".repeat(32)
        const val LONG_NAME = "Alexandria Montgomery-Featherstonehaugh of the Northern Reaches"
        const val PROFILE_NAME = "Alexandria\nMontgomery"
        const val LARGEST_FONT_SCALE = 2f
        const val MEMBER_LIST_MARKER = "performance.member_list"
    }

    /** Followed and selected are announced separately while row actions remain available. */
    @Test fun followedAndSelectedStatesAreDistinctAndActionsRemainAvailable() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val followedLabel = context.getString(R.string.user_search_you_follow)
        composeRule.setUiOtherContent {
            Surface {
                PersonRow(
                    title = "Alice",
                    subtitle = followedLabel,
                    avatarSeed = "alice",
                    avatarUrl = null,
                    isFollowed = true,
                    selectionState = true,
                    onClick = {},
                    onLongClick = {},
                    modifier = Modifier.testTag(MEMBER_LIST_MARKER),
                )
            }
        }
        composeRule
            .onNodeWithTag(MEMBER_LIST_MARKER)
            .assertHasClickAction()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, followedLabel))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        composeRule.onNodeWithTag(FOLLOWED_PERSON_BADGE_TEST_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onAllNodes(hasStateDescription(followedLabel), useUnmergedTree = true).assertCountEquals(1)
        composeRule.onNodeWithText(followedLabel, useUnmergedTree = true).assertDoesNotExist()
    }

    /** Unfollowed rows retain their ordinary subtitle and do not leak followed semantics. */
    @Test fun unfollowedRowHasNoBadgeOrFollowedState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val followedLabel = context.getString(R.string.user_search_you_follow)
        val searchResultLabel = context.getString(R.string.user_search_result)
        composeRule.setUiOtherContent {
            Surface {
                PersonRow(
                    title = "Grace",
                    subtitle = searchResultLabel,
                    avatarSeed = "grace",
                    avatarUrl = null,
                    onClick = {},
                    modifier = Modifier.testTag(MEMBER_LIST_MARKER),
                )
            }
        }
        composeRule.onNodeWithText(searchResultLabel).assertIsDisplayed()
        composeRule.onNodeWithTag(FOLLOWED_PERSON_BADGE_TEST_TAG, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onAllNodes(hasStateDescription(followedLabel), useUnmergedTree = true).assertCountEquals(0)
    }
}
