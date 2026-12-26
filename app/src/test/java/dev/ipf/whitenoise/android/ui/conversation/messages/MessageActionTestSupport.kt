package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R

private const val MENU_WAIT_MS = 5_000L

/**
 * Waits until the open menu of the message shows. It stays hidden until its copy of a voice row is drawn, which a
 * capture of the row does here.
 */
internal fun ComposeTestRule.awaitMessageMenu(messageIdHex: String) {
    val row = onNodeWithTag(messageBubbleRowTestTag(messageIdHex))
    val more = ApplicationProvider.getApplicationContext<Context>().getString(R.string.more_message_actions)
    waitUntil(MENU_WAIT_MS) {
        row.captureToImage()
        onAllNodesWithText(more).fetchSemanticsNodes().isNotEmpty()
    }
}

/**
 * The open message menu's action labelled [label], opening More actions first when the action waits
 * behind it (#4077).
 */
internal fun ComposeTestRule.messageAction(
    label: String,
    substring: Boolean = false,
): SemanticsNodeInteraction {
    waitForIdle()
    if (onAllNodesWithText(label, substring = substring).fetchSemanticsNodes().isEmpty()) {
        val more = ApplicationProvider.getApplicationContext<Context>().getString(R.string.more_message_actions)
        onNodeWithText(more, substring = false).performScrollTo().performClick()
        waitForIdle()
    }
    return onNodeWithText(label, substring = substring)
}
