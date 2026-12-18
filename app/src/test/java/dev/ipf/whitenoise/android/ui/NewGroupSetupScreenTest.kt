package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupSetupScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class NewGroupSetupScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun canonicalSuccessReadFailureRendersRetryOpenSurfaceWithLockedDetails() {
        composeRule.setUiOtherContent {
            NewGroupSetupScreen(
                appState = appState(),
                members = emptyList(),
                onBack = {},
                onCreateCompletedOpen = { _, _ -> },
                initialRetryGroupIdHex = "created-group",
            )
        }
        composeRule.onNodeWithText(string(R.string.error_chat_created_not_loaded)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.new_message_open_chat)).assertIsDisplayed()
        composeRule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
    }

    private fun string(res: Int): String = context.getString(res)

    private fun appState(): WhiteNoiseAppState =
        UiOtherFixtures.appState(
            ApplicationProvider.getApplicationContext(),
            ACCOUNT_REF,
            accounts = listOf(activeAccount()),
        )

    /** Builds the running local-signing active account summary. */
    private fun activeAccount() = UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX)

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val ACCOUNT_HEX = "alice"
    }
}
