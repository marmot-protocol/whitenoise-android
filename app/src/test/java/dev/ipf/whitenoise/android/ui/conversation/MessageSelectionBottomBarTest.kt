package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageSelectionBottomBarTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun string(res: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(res)

    private val clicks = mutableListOf<String>()

    private fun render(
        availability: BatchSelectionActionAvailability,
        modifier: Modifier = Modifier,
    ) = composeRule.setContent {
        WhiteNoiseTheme {
            MessageSelectionBottomBar(
                modifier = modifier,
                availability = availability,
                onCopy = { clicks += "copy" },
                onForward = { clicks += "forward" },
                onSave = { clicks += "save" },
                onReply = { clicks += "reply" },
                onInfo = { clicks += "info" },
                onDelete = { clicks += "delete" },
            )
        }
    }

    private fun availability(
        copy: Boolean = true,
        forward: Boolean = true,
        save: Boolean = false,
        reply: Boolean = false,
        info: Boolean = false,
    ) = BatchSelectionActionAvailability(copy, forward, save, reply, info, canDelete = true)

    @Test
    fun routesPrimaryActionsAndDelete() {
        render(availability())
        composeRule.onNodeWithContentDescription(string(R.string.copy)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.forward)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.message_selection_action_delete)).performClick()
        assertEquals(1, clicks.count { it == "copy" })
        assertEquals(1, clicks.count { it == "forward" })
        assertEquals(1, clicks.count { it == "delete" })
    }

    @Test
    fun disablesUnavailableActions() {
        render(availability(copy = false, forward = false))
        composeRule.onNodeWithContentDescription(string(R.string.copy)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(string(R.string.forward)).assertIsNotEnabled()
        composeRule.onNodeWithContentDescription(string(R.string.message_selection_action_delete)).assertIsDisplayed()
    }

    @Test
    fun copyActionShowsItsLabelOnLongPress() {
        render(availability(forward = false, info = true))
        composeRule
            .onNodeWithContentDescription(string(R.string.copy))
            .performTouchInput { longClick() }
        composeRule.onNodeWithText(string(R.string.copy)).assertIsDisplayed()
    }

    @Test
    fun narrowWidthShowsEveryActionDirectlyWithoutOverflowMenu() {
        render(availability(save = true, reply = true, info = true), Modifier.width(240.dp))
        composeRule.onNodeWithContentDescription(string(R.string.copy)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.forward)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.reply)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.info)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.shared_media_save)).performClick()
        composeRule.onNodeWithContentDescription(string(R.string.message_selection_action_delete)).assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription(string(R.string.actions)).assertCountEquals(0)
        assertEquals(1, clicks.count { it == "save" })
    }
}
