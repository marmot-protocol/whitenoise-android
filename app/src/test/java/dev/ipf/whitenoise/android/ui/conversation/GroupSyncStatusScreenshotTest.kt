package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.chats.ChatRowLayout
import dev.ipf.whitenoise.android.ui.chats.ChatRowSyncStatus
import dev.ipf.whitenoise.android.ui.chats.message
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Chat list sync icons and conversation notices, captured on their own surfaces. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupSyncStatusScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Every row state in the light theme, including a healthy chat. */
    @Test
    fun syncStatesLight() = captureChatList(Theme.LIGHT)

    /** Chat list glyphs are legible in the dark theme. */
    @Test
    fun syncStatesDark() = captureChatList(Theme.DARK)

    /** Chat list glyphs are legible on pure black. */
    @Test
    fun syncStatesAmoled() = captureChatList(Theme.AMOLED)

    /** The glyphs share the existing title line at 200% RTL text. */
    @Test
    @Config(qualifiers = "en-w600dp-h1600dp-mdpi")
    fun syncStatesLargeRtl() = captureChatList(Theme.LARGE_RTL)

    /** The delayed row and the conversation header identify the same chat. */
    @Test
    fun delayedConversation() =
        captureConversation(
            Theme.DARK,
            DELAYED_CHAT,
            ConversationSyncNotice(GroupSyncIndicator.Delayed.message, GroupSyncIndicator.Delayed),
            "src/test/snapshots/group_sync_conversation_delayed.png",
        )

    /** The recovery notice wraps, with Details visible inside the named conversation at 200% RTL text. */
    @Test
    fun parkedConversationLargeRtl() =
        captureConversation(
            Theme.LARGE_RTL,
            PARKED_CHAT,
            PARKED,
            "src/test/snapshots/group_sync_conversation_recovery_large_rtl.png",
        )

    /** An affected row keeps its height, exposes its status and opens the chat when the glyph is tapped. */
    @Test
    fun syncGlyphsStayOnTheTitleLineAndOpenTheChat() {
        var openedChat: String? = null
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme {
                Column { ROWS.forEach { row -> SyncRow(row) { openedChat = row.title } } }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        val healthyBounds = composeRule.onNode(hasText(HEALTHY_CHAT) and hasClickAction()).getUnclippedBoundsInRoot()
        val rowHeight = healthyBounds.bottom - healthyBounds.top
        ROWS.forEach { row ->
            val chat = hasText(row.title) and hasText(row.preview) and hasClickAction()
            val label = row.labelRes?.let(::text)
            val rowNode = composeRule.onNode(if (label == null) chat else chat and hasContentDescription(label))
            val rowBounds = rowNode.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(rowHeight, rowBounds.bottom - rowBounds.top)
            if (label != null) {
                val glyph = composeRule.onNodeWithContentDescription(label, useUnmergedTree = true)
                val glyphBounds = glyph.assertIsDisplayed().getUnclippedBoundsInRoot()
                val titleBounds =
                    composeRule.onNodeWithText(row.title, useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue(glyphBounds.top < titleBounds.bottom && glyphBounds.bottom > titleBounds.top)
                composeRule.onAllNodesWithText(label, useUnmergedTree = true).assertCountEquals(0)
            }
        }

        composeRule
            .onNodeWithContentDescription(text(R.string.chat_row_sync_delayed), useUnmergedTree = true)
            .performTouchInput { click() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { assertEquals(DELAYED_CHAT, openedChat) }
    }

    /** Details opens the recovery card. */
    @Test
    fun detailsOpensForTheRecoveryNotice() {
        var details = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationSyncStrip(PARKED, onDetails = { details++ })
            }
        }
        composeRule.onNodeWithTag("conversation.sync.details").performClick()
        composeRule.runOnIdle { assertEquals(1, details) }
    }

    /** A line without Details shows no button. */
    @Test
    fun activityLineHasNoDetails() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationSyncStrip(
                    ConversationSyncNotice(GroupSyncIndicator.Delayed.message, GroupSyncIndicator.Delayed),
                    onDetails = {},
                )
            }
        }

        composeRule.onNodeWithText(text(R.string.group_sync_delayed)).assertIsDisplayed()
        composeRule.onAllNodesWithTag("conversation.sync.details").assertCountEquals(0)
    }

    private fun captureChatList(theme: Theme) {
        val app = topBarTestAppState(context, ACCOUNT_REF, ACCOUNT_ID)
        capture(theme, "src/test/snapshots/group_sync_status_${theme.slug}.png") {
            ChatListTopBar(
                appState = app,
                searchOpen = false,
                searchQuery = "",
                searchFocusRequester = remember { FocusRequester() },
                onSearchQueryChange = {},
                onSearchOpen = {},
                onSearchClose = {},
                onMic = {},
                onOpenSettings = {},
                onSwitchAccount = {},
            )
            ROWS.forEach { SyncRow(it) }
        }
    }

    private fun captureConversation(
        theme: Theme,
        title: String,
        notice: ConversationSyncNotice,
        imagePath: String,
    ) {
        val app = topBarTestAppState(context, ACCOUNT_REF, ACCOUNT_ID)
        val group = topBarTestGroup("03".repeat(32), ACCOUNT_ID).copy(name = title)
        val controller = ConversationController(appState = app, initialGroup = group)
        capture(theme, imagePath) {
            TopBarUnderTest(app, controller, openDetailsDescription = text(R.string.details))
            ConversationSyncStrip(notice, onDetails = {})
        }
        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText(text(notice.message)).assertIsDisplayed()
    }

    private fun capture(
        theme: Theme,
        imagePath: String,
        content: @Composable () -> Unit,
    ) {
        val largeRtl = theme == Theme.LARGE_RTL
        // The ring is indeterminate; a fixed point in its cycle keeps the frame stable and the arc visible.
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(
                darkTheme = theme != Theme.LIGHT,
                amoled = theme == Theme.AMOLED,
                fontScale = if (largeRtl) 2f else 1f,
            ) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.fillMaxWidth().testTag(TAG)) { content() }
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(RING_FRAME_MS)
        composeRule.onNodeWithTag(TAG).captureRoboImage(imagePath)
    }

    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private fun text(id: Int) = context.getString(id)

    private enum class Theme(
        val slug: String,
    ) {
        LIGHT("light"),
        DARK("dark"),
        AMOLED("amoled"),
        LARGE_RTL("large_rtl"),
    }

    private companion object {
        const val TAG = "group-sync-status"
        const val RING_FRAME_MS = 400L
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "01".repeat(32)
        const val DELAYED_CHAT = "Neighbourhood watch"
        const val PARKED_CHAT = "Book club"
        const val HEALTHY_CHAT = "Family"
        val PARKED =
            ConversationSyncNotice(
                R.string.group_convergence_parked,
                GroupSyncIndicator.MayBeMissing,
                details = true,
            )
        val ROWS =
            listOf(
                SyncRowExample(
                    "Weekend hike",
                    "Meet at the trailhead at 9",
                    GroupSyncIndicator.CatchingUp,
                    R.string.chat_row_sync_catching_up,
                ),
                SyncRowExample(
                    DELAYED_CHAT,
                    "The gate is fixed",
                    GroupSyncIndicator.Delayed,
                    R.string.chat_row_sync_delayed,
                ),
                SyncRowExample(
                    "Conference 2026",
                    "I booked the room",
                    GroupSyncIndicator.Stalled,
                    R.string.chat_row_sync_stalled,
                ),
                SyncRowExample(
                    PARKED_CHAT,
                    "Shall we read chapter four?",
                    GroupSyncIndicator.MayBeMissing,
                    R.string.chat_row_sync_may_be_missing,
                ),
                SyncRowExample(HEALTHY_CHAT, "See you on Sunday", null, null),
            )
    }
}

private data class SyncRowExample(
    val title: String,
    val preview: String,
    val indicator: GroupSyncIndicator?,
    val labelRes: Int?,
)

@Suppress("FunctionNaming")
@Composable
private fun SyncRow(
    row: SyncRowExample,
    onClick: () -> Unit = {},
) {
    val timestampAt = remember { (System.currentTimeMillis() / 1_000L).toULong() }
    ChatRowLayout(
        title = row.title,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        timestampAt = timestampAt,
        rowHasUnread = false,
        selectionMode = false,
        selected = false,
        leadingContent = { Avatar(title = row.title, seed = row.title, size = 44.dp) },
        supportingContent = { Text(row.preview, maxLines = 1) },
        supportingMetadata = null,
        titleMetadata = { ChatRowSyncStatus(row.indicator) },
        onClick = onClick,
    )
}
