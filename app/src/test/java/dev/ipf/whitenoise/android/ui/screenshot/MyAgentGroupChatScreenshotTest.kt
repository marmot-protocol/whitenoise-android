package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.ui.common.AGENT_ACCOUNT_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalMyAgents
import dev.ipf.whitenoise.android.ui.common.MY_AGENT_BADGE_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.TopBarUnderTest
import dev.ipf.whitenoise.android.ui.conversation.conversationTestGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderNameHeader
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** A group with the user's own agent and another one: the header names the own one, and each sender keeps its badge. */
@Config(sdk = [36], qualifiers = "en-w360dp-h480dp-mdpi")
class MyAgentGroupChatScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule()

    /** A marked agent, another agent and a person in one group chat. */
    @Test
    fun groupWithMyAgentAmoled() {
        val state = emptyAppState()
        val group = conversationTestGroup("0a".repeat(32), "Release checks", ACCOUNT_HEX)
        val members =
            listOf(OTHER_AGENT, MY_AGENT, PERSON).map { AppGroupMemberRecordFfi(it, null, false) } +
                AppGroupMemberRecordFfi(ACCOUNT_HEX, null, true)
        val controller = ConversationController(state, group, initialMemberSnapshot = GroupMemberSnapshot(members))
        composeRule.setThemedContent(ShotsLook.Amoled) {
            CompositionLocalProvider(
                LocalKnownAgentAccounts provides KnownAgentAccounts.of(listOf(OTHER_AGENT, MY_AGENT)),
                LocalMyAgents provides MyAgents(setOf(MY_AGENT)),
            ) {
                Scaffold(topBar = { TopBarUnderTest(state, controller, "Open details") }) { padding ->
                    Column(
                        Modifier.fillMaxSize().padding(padding).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Received("Claude", MY_AGENT, "Tests passed on the latest revision.")
                        Received("Codex", OTHER_AGENT, "I found one open question.")
                        Received("Ada Lovelace", PERSON, "Looks good, thanks!")
                    }
                }
            }
        }
        composeRule.onAllNodesWithTag(MY_AGENT_BADGE_TEST_TAG, useUnmergedTree = true).assertCountEquals(2)
        composeRule.onAllNodesWithTag(AGENT_ACCOUNT_BADGE_TEST_TAG, useUnmergedTree = true).assertCountEquals(1)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/my_agent_group_chat_amoled.png")
    }

    /** A received message under its production sender header. */
    @Composable
    private fun Received(
        name: String,
        sender: String,
        body: String,
    ) = Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            MessageSenderNameHeader(
                displayName = name,
                senderAccountIdHex = sender,
                insideBubble = true,
                bubbleContentColor = MaterialTheme.colorScheme.onSurface,
                rowMerged = false,
                clickableEnabled = false,
                onClick = {},
                onLongClick = {},
            )
            Text(body)
        }
    }

    private companion object {
        val MY_AGENT = "b1".repeat(32)
        val OTHER_AGENT = "d4".repeat(32)
        val PERSON = "f6".repeat(32)
    }
}
