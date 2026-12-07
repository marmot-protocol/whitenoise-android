package dev.ipf.whitenoise.android.ui.conversation.reactions

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ReactionParticipant
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The reactor card is a popup window placed in real window coordinates beside the tapped reactions. Robolectric
 * does not place popup windows the way the window manager does, so this checks the card's on-screen bounds against
 * the composer and the reactions on a device.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ReactionDetailsPopupPlacementAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Reactions just above the composer open the card above them, so it covers neither. */
    @Test
    fun reactionsAboveTheComposerOpenTheCardAboveThem() {
        render(reactionsAlignment = Alignment.BottomCenter)
        val card = card()
        val cardBottom = card.positionOnScreen.y + card.size.height
        assertTrue("the card covers the composer", cardBottom <= top(COMPOSER) + 1f)
        assertTrue("the card covers the tapped reactions", cardBottom <= top(REACTIONS) + 1f)
    }

    /** Reactions near the top open the card below them, still clear of the composer. */
    @Test
    fun reactionsNearTheTopOpenTheCardBelowThem() {
        render(reactionsAlignment = Alignment.TopCenter)
        val card = card()
        val reactions = composeRule.onNodeWithTag(REACTIONS).fetchSemanticsNode()
        assertTrue(
            "the card covers the tapped reactions",
            card.positionOnScreen.y >= reactions.positionOnScreen.y + reactions.size.height - 1f,
        )
        assertTrue("the card covers the composer", card.positionOnScreen.y + card.size.height <= top(COMPOSER) + 1f)
    }

    /** A transcript over a composer, reporting the composer's top edge the way the conversation screen does. */
    private fun render(reactionsAlignment: Alignment) {
        val appState = appState()
        composeRule.setContent {
            val bottomEdge = remember { ReactionDetailsBottomEdge() }
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalReactionDetailsBottomEdge provides bottomEdge) {
                    Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        Box(
                            Modifier.weight(1f).fillMaxWidth().reactionDetailsBottomEdge(overlap = 0.dp),
                            contentAlignment = reactionsAlignment,
                        ) {
                            Column {
                                Text("👍 3", Modifier.height(REACTIONS_HEIGHT).testTag(REACTIONS))
                                ReactionDetailsSheet(participants(), appState, null, onDismissRequest = {})
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(COMPOSER_HEIGHT).testTag(COMPOSER))
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun card(): SemanticsNode =
        composeRule
            .onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, context.getString(R.string.reactions)))
            .fetchSemanticsNode()

    private fun top(tag: String): Float {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        return node.positionOnScreen.y
    }

    private fun participants(): List<ReactionParticipant> =
        listOf("👍", "🔥", "🎉").mapIndexed { index, emoji ->
            val sender = "%02x".format(index + 1).repeat(32)
            ReactionParticipant(sender = sender, emoji = emoji, reactedAt = index.toULong())
        }

    /** One local account with no engine behind it, which is all the reactor rows need. */
    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_LABEL,
                        accountIdHex = ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ACCOUNT_LABEL,
        )

    private companion object {
        const val REACTIONS = "reaction-details.reactions"
        const val COMPOSER = "reaction-details.composer"
        val REACTIONS_HEIGHT: Dp = 36.dp
        val COMPOSER_HEIGHT: Dp = 72.dp
        const val ACCOUNT_LABEL = "alice"
        val ACCOUNT_ID = "a0".repeat(32)
    }
}
