package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.ui.FeatureChatListTopBar
import dev.ipf.whitenoise.android.ui.FeatureShotTheme
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** A quiet chat list and in-chat sync warnings, captured on their own surfaces. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupSyncStatusScreenshotTest : ShotsComposeTest() {
    /** A stalled chat keeps its ordinary list row in the light theme. */
    @Test fun syncStatesLight() = captureChatList(FeatureShotTheme.LIGHT)

    /** The quiet list row is legible in the dark theme. */
    @Test fun syncStatesDark() = captureChatList(FeatureShotTheme.DARK)

    /** The quiet list row is legible on pure black. */
    @Test fun syncStatesAmoled() = captureChatList(FeatureShotTheme.AMOLED)

    /** The quiet list row wraps cleanly at 200% RTL text. */
    @Test
    @Config(qualifiers = "en-w600dp-h1600dp-mdpi")
    fun syncStatesLargeRtl() = captureChatList(FeatureShotTheme.LARGE_RTL)

    @Test fun delayedConversation() =
        captureConversation(
            FeatureShotTheme.DARK,
            DELAYED_CHAT,
            ConversationSyncNotice(R.string.group_sync_delayed, GroupSyncIndicator.Delayed),
            "src/test/snapshots/group_sync_conversation_delayed.png",
        )

    /** The recovery notice wraps, with Details visible inside the named conversation at 200% RTL text. */
    @Test fun parkedConversationLargeRtl() =
        captureConversation(
            FeatureShotTheme.LARGE_RTL,
            PARKED_CHAT,
            PARKED,
            "src/test/snapshots/group_sync_conversation_recovery_large_rtl.png",
        )

    @Test fun detailsOpensForTheRecoveryNotice() {
        var details = 0
        composeRule.setFeatureShotContent { ConversationSyncStrip(PARKED, onDetails = { details++ }) }
        composeRule.onNodeWithTag("conversation.sync.details").performClick()
        composeRule.runOnIdle { assertEquals(1, details) }
    }

    /** A line without Details shows no button. */
    @Test fun activityLineHasNoDetails() {
        composeRule.setFeatureShotContent {
            ConversationSyncStrip(
                ConversationSyncNotice(R.string.group_sync_delayed, GroupSyncIndicator.Delayed),
                onDetails = {},
            )
        }
        composeRule.onNodeWithText(text(R.string.group_sync_delayed)).assertIsDisplayed()
        composeRule.onAllNodesWithTag("conversation.sync.details").assertCountEquals(0)
    }

    private fun captureChatList(theme: FeatureShotTheme) {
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
            FeatureChatListTopBar(app)
            ChatRow(row, app, onClick = {}, onOpenProfile = {})
        }
        composeRule.onNodeWithText(ChatRowPortFixtures.TITLE).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Can’t catch up", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun captureConversation(
        theme: FeatureShotTheme,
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
        theme: FeatureShotTheme,
        imagePath: String,
        content: @Composable () -> Unit,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setFeatureShotSurface(
            darkTheme = theme.darkTheme,
            amoled = theme.amoled,
            fontScale = theme.fontScale,
            rtl = theme.rtl,
            useBackgroundColor = true,
        ) {
            Column(Modifier.fillMaxWidth().testTag(TAG)) { content() }
        }
        composeRule.mainClock.advanceTimeBy(CAPTURE_FRAME_MS)
        composeRule.onNodeWithTag(TAG).captureRoboImage(imagePath)
    }

    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private fun text(id: Int) = context.getString(id)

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
