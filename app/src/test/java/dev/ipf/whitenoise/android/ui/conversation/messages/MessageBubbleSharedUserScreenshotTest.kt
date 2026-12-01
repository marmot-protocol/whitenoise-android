@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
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
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.share.SHARED_USER_FOOTER_ACTION_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

/**
 * Pins the real [MessageBubble] for a message whose whole body is one npub: the bubble hugs the profile card
 * and "View profile" shares the footer row with the time and delivery state.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h640dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class MessageBubbleSharedUserScreenshotTest : MessageBubbleFileAttachmentFixtures() {
    @get:Rule
    val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val appState = fileFooterAppState(context)
    private val controller =
        ConversationController(
            appState = appState,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            groupRosterReader = { _, _ -> authoritativeRoster() },
        )
    private val originalTimeZone = TimeZone.getDefault()
    private var originalTimeFormat: String? = null

    /** Uses the same UTC and 12-hour inputs as the shared native-message fixtures. */
    @Before
    fun pinClock() {
        originalTimeFormat = Settings.System.getString(context.contentResolver, Settings.System.TIME_12_24)
        Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, "12")
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    /** Releases the controller and restores all process-level clock inputs. */
    @After
    fun releaseFixture() {
        try {
            controller.onCleared()
        } finally {
            try {
                Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, originalTimeFormat)
            } finally {
                TimeZone.setDefault(originalTimeZone)
            }
        }
    }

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
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(
                    darkTheme = mode != AppThemeMode.Light,
                    amoled = mode == AppThemeMode.Amoled,
                    fontScale = if (rtlLarge) 2f else 1f,
                ) {
                    Column(
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rows.forEach { SharedUserMessage(it) }
                    }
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

    /** The production bubble with selection, reactions and menus inert. */
    @Composable
    private fun SharedUserMessage(item: TimelineMessage) {
        MessageBubble(
            item = item,
            controller = controller,
            appState = appState,
            highlighted = false,
            selectionMode = false,
            textSelectionMode = false,
            onTextSelectionModeChange = {},
            onTextSelectionBoundsChange = {},
            batchSelectable = true,
            selected = false,
            onToggleSelection = {},
            rangeDragActive = false,
            onDragSelectionStart = {},
            onDragSelection = { false },
            onDragSelectionEnd = {},
            onDragSelectionCancel = {},
            quickReactionEmojis = emptyList(),
            recentEmojis = emptyList(),
            onEmojiUsed = {},
            isActionMenuOpen = false,
            onActionMenuOpenChange = {},
            onQuickReactionsSave = {},
            onReplyPreviewClick = {},
            showSenderAvatar = false,
            parseMarkdown = ::markdown,
        )
    }

    private companion object {
        const val SHARED_NPUB = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
    }
}
