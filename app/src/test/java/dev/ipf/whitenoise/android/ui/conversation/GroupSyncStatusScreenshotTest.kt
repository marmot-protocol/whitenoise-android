package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A quiet chat list and in-chat sync warnings, captured on their own surfaces. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupSyncStatusScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A stalled chat keeps its ordinary list row in the light theme. */
    @Test
    fun syncStatesLight() = captureChatList(Theme.LIGHT)

    /** The quiet list row is legible in the dark theme. */
    @Test
    fun syncStatesDark() = captureChatList(Theme.DARK)

    /** The quiet list row is legible on pure black. */
    @Test
    fun syncStatesAmoled() = captureChatList(Theme.AMOLED)

    /** The quiet list row wraps cleanly at 200% RTL text. */
    @Test
    @Config(qualifiers = "en-w600dp-h1600dp-mdpi")
    fun syncStatesLargeRtl() = captureChatList(Theme.LARGE_RTL)

    /** A delay remains visible inside the affected chat. */
    @Test
    fun delayedConversation() =
        captureConversation(
            Theme.DARK,
            DELAYED_CHAT,
            ConversationSyncNotice(R.string.group_sync_delayed, GroupSyncIndicator.Delayed),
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
                    ConversationSyncNotice(R.string.group_sync_delayed, GroupSyncIndicator.Delayed),
                    onDetails = {},
                )
            }
        }

        composeRule.onNodeWithText(text(R.string.group_sync_delayed)).assertIsDisplayed()
        composeRule.onAllNodesWithTag("conversation.sync.details").assertCountEquals(0)
    }

    /** Records the real row for a chat that MDK marked as stalled. */
    private fun captureChatList(theme: Theme) {
        val app = ChatRowPortFixtures.state(context)
        val row = ChatRowPortFixtures.item()
        app.runtimeMirrors.groupSync.onRuntimeEvent(
            MarmotEventFfi.EpochStallEscalated(
                ChatRowPortFixtures.ACCOUNT_HEX,
                ChatRowPortFixtures.ACCOUNT_REF,
                row.group.groupIdHex,
                7uL,
                3u,
            ),
        )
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
            ChatRow(row, app, onClick = {}, onOpenProfile = {})
        }
        composeRule.onNodeWithText(ChatRowPortFixtures.TITLE).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Can’t catch up", useUnmergedTree = true).assertDoesNotExist()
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
        composeRule.mainClock.advanceTimeBy(CAPTURE_FRAME_MS)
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
        const val CAPTURE_FRAME_MS = 400L
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "01".repeat(32)
        const val DELAYED_CHAT = "Neighbourhood watch"
        const val PARKED_CHAT = "Book club"
        val PARKED =
            ConversationSyncNotice(
                R.string.group_convergence_parked,
                GroupSyncIndicator.MayBeMissing,
                details = true,
            )
    }
}
