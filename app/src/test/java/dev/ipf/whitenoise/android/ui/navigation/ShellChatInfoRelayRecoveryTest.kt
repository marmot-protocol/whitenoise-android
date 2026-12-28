package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.group.CHAT_ENCRYPTION_STATUS_TAG
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w840dp-h800dp-mdpi")
class ShellChatInfoRelayRecoveryTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val shell = MountedContractShell(composeRule)

    /** The warning leaves the phone's conversation pane for account Relays and Back returns to Chats. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun recoveryOpensAccountRelaysOnPhone() = openRelays(360.dp)

    /** A full-width conversation on a large window also yields to account Relays. */
    @Test fun recoveryOpensAccountRelaysFromChatOnly() = openRelays(840.dp, chatOnly = true)

    /** Opens the warning in a real conversation, then exercises the complete Settings and Back route. */
    private fun openRelays(
        width: Dp,
        chatOnly: Boolean = false,
    ) {
        val message = timelineRecord("ef".repeat(32), 1uL).copy(plaintext = "Weekend trail plans")
        val fixture =
            ReturnFixture(
                rowCount = 1,
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(message))),
            )
        shell.withMountedShell(mutableStateOf(width), fixture) { mounted, holder ->
            shell.openTarget(mounted, holder)
            shell.awaitCondition {
                val controllers = mounted.appState.attachedConversationControllers()
                controllers.singleOrNull()?.hasPublishedAuthoritativeTimeline == true
            }
            composeRule.runOnIdle {
                if (chatOnly) holder.paneStops.chosen = ChatPaneStop.ConversationOnly
                val controller = mounted.appState.attachedConversationControllers().single()
                // Feed the existing group projection the missing-invitation state from the report.
                controller.group =
                    controller.group.copy(reinitialized = true, successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED)
            }
            shell.settle()
            val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            composeRule.onNode(hasClickAction() and heading).performClick()
            shell.awaitCondition {
                composeRule.onAllNodes(hasTestTag(CHAT_ENCRYPTION_STATUS_TAG)).fetchSemanticsNodes().isNotEmpty()
            }
            val activity = composeRule.activity
            val relays = activity.getString(R.string.relays)
            composeRule
                .onNodeWithContentDescription(activity.getString(R.string.chat_encryption_unavailable_title))
                .performScrollTo()
                .performClick()
            composeRule.onNodeWithText(relays).assertIsDisplayed().performClick()
            shell.settle()
            assertEquals(CHATS_ROOT + settingsChain(SettingsDetail.Relays), holder.shellNavigator.stack)
            composeRule.onNodeWithText(relays).assertIsDisplayed()
            Espresso.pressBack()
            shell.settle()
            assertEquals(CHATS_ROOT, holder.shellNavigator.stack)
            composeRule.onNodeWithTag("chats.list").assertIsDisplayed()
        }
    }
}
