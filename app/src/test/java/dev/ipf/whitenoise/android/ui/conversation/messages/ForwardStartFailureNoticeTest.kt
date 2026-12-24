package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.SHARE_CHAT_PICKER_ACCOUNT_SHEET_TEST_TAG
import dev.ipf.whitenoise.android.ui.share.appStateWithDirectChats
import dev.ipf.whitenoise.android.ui.share.awaitTextDisplayed
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A refused forward names its real reason, and that notice leaves with the recipients or account it was about. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ForwardStartFailureNoticeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Another recipient clears the refusal and does not reveal the generic "couldn't start" text instead. */
    @Test
    fun changingRecipientsAfterARefusalShowsNoError() {
        showRefusedForward()
        composeRule.onNodeWithText("Person A2").performClick()
        composeRule.waitForIdle()
        assertNoFailureShown()
    }

    /** Another sending account clears the refusal in the same way. */
    @Test
    fun changingTheAccountAfterARefusalShowsNoError() {
        showRefusedForward()
        composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG).performClick()
        composeRule.onNodeWithTag(SHARE_CHAT_PICKER_ACCOUNT_SHEET_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(ACCOUNT_B_REF).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(SHARE_CHAT_PICKER_ACCOUNT_SHEET_TEST_TAG).assertDoesNotExist()
        assertNoFailureShown()
    }

    /** Opens the production sheet on a message holding a synthetic key and confirms one recipient. */
    private fun showRefusedForward() {
        val appState = twoAccountAppState()
        val payload =
            ForwardMessagePayload.Text(ORIGIN_GROUP, "01".repeat(32), "Synthetic key nsec1" + "q".repeat(58))
        composeRule.setThemed(darkTheme = true) {
            Surface {
                ForwardMessageSheet(
                    appState = appState,
                    payloads = listOf(payload),
                    sourceAccountRef = ACCOUNT_REF,
                    originGroupIdHex = ORIGIN_GROUP,
                    onDismiss = {},
                )
            }
        }
        composeRule.awaitTextDisplayed("Person A")
        composeRule.onNodeWithText("Person A").performClick()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.onNodeWithText(text(R.string.forward_private_key_blocked)).assertIsDisplayed()
    }

    /** Neither the refusal nor the picker's generic failure is on screen. */
    private fun assertNoFailureShown() {
        composeRule.onNodeWithText(text(R.string.forward_private_key_blocked)).assertDoesNotExist()
        composeRule.onNodeWithText(text(R.string.forward_start_failed)).assertDoesNotExist()
    }

    private fun text(
        @StringRes id: Int,
    ): String = context.getString(id)

    /** Two signed-in accounts, each with its own chats to pick from. */
    private fun twoAccountAppState(): WhiteNoiseAppState =
        appStateWithDirectChats(
            GROUP_A to PEER_A,
            GROUP_A_2 to PEER_A_2,
            profiles = mutableMapOf(PEER_A to profile("Person A"), PEER_A_2 to profile("Person A2")),
            accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(ACCOUNT_B_REF, "d0".repeat(32))),
            chatListSubscriptions =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, _ -> error("no live window in this test") },
                    openChats = { _, _ -> error("no live stream in this test") },
                    presentedChatList = { account, _ ->
                        if (account == ACCOUNT_REF) {
                            listOf(presentedRow(GROUP_A), presentedRow(GROUP_A_2))
                        } else {
                            listOf(presentedRow("21".repeat(32)))
                        }
                    },
                ),
        )

    private companion object {
        const val ACCOUNT_B_REF = "bob"
        val PEER_A = "40".repeat(32)
        val PEER_A_2 = "42".repeat(32)
        val GROUP_A = "20".repeat(32)
        val GROUP_A_2 = "22".repeat(32)
        val ORIGIN_GROUP = "ff".repeat(32)
    }
}
