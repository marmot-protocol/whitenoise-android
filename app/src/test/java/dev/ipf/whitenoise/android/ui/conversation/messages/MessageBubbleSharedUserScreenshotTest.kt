@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.share.SHARED_USER_FOOTER_ACTION_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Pins the real [MessageBubble] for a message whose whole body is one npub: the bubble hugs the profile card
 * and "View profile" shares the footer row with the time and delivery state.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h640dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class MessageBubbleSharedUserScreenshotTest : MessageBubbleFileAttachmentFixtures() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val appState = fileFooterAppState(context)
    private val controller = fixtureController(appState)

    @get:Rule val clock = ShotsClockRule(timeFormat = "12")

    @After fun releaseController() = controller.onCleared()

    /** Received and sent npub-only bubbles in the light theme. */
    @Test fun sharedUserRowsLight() = capture("light", AppThemeMode.Light)

    /** Dark theme keeps the card inside the bubble with the footer below it. */
    @Test fun sharedUserRowsDark() = capture("dark", AppThemeMode.Dark)

    /** Mirrored rows at 200% text wrap the footer row instead of clipping the action or the time. */
    @Test fun sharedUserRowsRtlLarge() = capture("rtl_large", AppThemeMode.Light, rtlLarge = true)

    /** Renders one received and one sent npub-only row, records [name], and checks one footer action per row. */
    private fun capture(
        name: String,
        mode: AppThemeMode,
        rtlLarge: Boolean = false,
    ) {
        val rows =
            listOf(
                fileTimelineMessage(240, "", mine = false, caption = "nostr:$SHARED_NPUB", attachments = emptyList()),
                fileTimelineMessage(241, "", mine = true, caption = SHARED_NPUB, attachments = emptyList()),
            )
        appState.updateThemeMode(mode)
        composeRule.setContent {
            val direction = if (rtlLarge) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(
                darkTheme = mode != AppThemeMode.Light,
                amoled = mode == AppThemeMode.Amoled,
                fontScale = if (rtlLarge) 2f else 1f,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rows.forEach { SharedUserMessage(it) }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/message_bubble_shared_user_rows_$name.png")
        // One action per card, and it lives in the footer row rather than under the identity.
        composeRule.onAllNodesWithText("View profile", useUnmergedTree = true).assertCountEquals(rows.size)
        composeRule
            .onAllNodesWithTag(SHARED_USER_FOOTER_ACTION_TAG, useUnmergedTree = true)
            .assertCountEquals(rows.size)
    }

    @Composable
    private fun SharedUserMessage(item: TimelineMessage) = InertMessageBubble(item, controller, appState)

    private companion object {
        const val SHARED_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
    }
}
