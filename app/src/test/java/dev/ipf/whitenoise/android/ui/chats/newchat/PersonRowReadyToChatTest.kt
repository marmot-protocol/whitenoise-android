package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.READY_TO_CHAT_LABEL_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.ReadyPeople
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A person row shows Ready to chat only for a follow MDK reports ready, as visible text read with the row, and keeps it
 * apart from the followed badge's `You follow` state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersonRowReadyToChatTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun onlyTheReadyFollowCarriesTheLabelAndFollowedStaysSeparate() {
        val followedLabel = context.getString(R.string.user_search_you_follow)
        val readyLabel = context.getString(R.string.friends_on_marmot_ready_label)
        composeRule.setContent {
            WhiteNoiseTheme {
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
        }

        composeRule
            .onNodeWithTag(READY_ROW)
            .assert(hasText(readyLabel))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, followedLabel))
        composeRule
            .onNodeWithTag(UNAVAILABLE_ROW)
            .assert(!hasText(readyLabel))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, followedLabel))
        composeRule
            .onAllNodes(hasTestTag(READY_TO_CHAT_LABEL_TEST_TAG), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    @Test
    fun aReadyPersonTheAccountDoesNotFollowHasNoFollowedState() {
        val readyLabel = context.getString(R.string.friends_on_marmot_ready_label)
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    CompositionLocalProvider(LocalReadyPeople provides ReadyPeople.of(listOf(READY_HEX), null)) {
                        row("Alice", READY_HEX, READY_ROW)
                    }
                }
            }
        }

        composeRule
            .onNodeWithTag(READY_ROW)
            .assert(hasText(readyLabel))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
    }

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
    }
}
