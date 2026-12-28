package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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

    /** Captures the warning shown for a confirmed group sync stall. */
    @Test fun stalledConversation() =
        captureConversation(
            FeatureShotTheme.DARK,
            STALLED_CHAT,
            STALLED,
            "src/test/snapshots/group_sync_conversation_stalled.png",
        )

    /** The recovery notice wraps, with Details visible inside the named conversation at 200% RTL text. */
    @Test fun parkedConversationLargeRtl() =
        captureConversation(
            FeatureShotTheme.LARGE_RTL,
            PARKED_CHAT,
            PARKED,
            "src/test/snapshots/group_sync_conversation_recovery_large_rtl.png",
        )

    /** Checks that the recovery status can open its existing details. */
    @Test fun detailsOpensForTheRecoveryNotice() {
        var retries = 0
        composeRule.setFeatureShotContent {
            ConversationSyncNoticeHost(ACCOUNT_REF, GROUP_ID, PARKED) {
                GroupRecoveryCard(
                    status = null,
                    busy = false,
                    inviterName = { it },
                    inviterIdentity = { it },
                    onConfirm = {},
                    onDecline = {},
                    convergence = GroupConvergenceNotice(parked = true),
                    onRetryConvergence = { retries++ },
                )
            }
        }
        composeRule.onNodeWithTag("conversation.sync.details").performClick()
        composeRule.onNodeWithText(text(R.string.retry)).assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    /** Shows why messages are delayed without offering an unsupported retry. */
    @Test fun stalledDetailsExplainsRecoveryWithoutRetry() {
        composeRule.setFeatureShotContent(darkTheme = true, amoled = true) {
            ConversationSyncNoticeHost(ACCOUNT_REF, GROUP_ID, STALLED) {
                Text(text(R.string.retry))
            }
        }
        val stall = text(R.string.group_sync_stalled)
        composeRule.onNodeWithText(stall).assertIsDisplayed()
        composeRule
            .onNodeWithText(text(R.string.details))
            .assertHasClickAction()
            .performClick()
        composeRule.onNodeWithText(text(R.string.group_sync_details)).assertIsDisplayed()
        val explanation = text(R.string.group_sync_stalled_explanation)
        composeRule.onNode(hasText(explanation) and hasAnyAncestor(hasTestTag("sheet.surface"))).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.retry)).assertDoesNotExist()
        composeRule
            .onNodeWithTag("sheet.surface")
            .captureRoboImage("src/test/snapshots/group_sync_conversation_stalled_details.png")
    }

    /** Details opened for one conversation cannot stay open in another. */
    @Test fun changingConversationDismissesPreviouslyOpenedDetails() {
        val account = mutableStateOf(ACCOUNT_REF)
        val group = mutableStateOf(GROUP_ID)
        composeRule.setFeatureShotContent {
            ConversationSyncNoticeHost(account.value, group.value, STALLED) {}
        }
        val detailsTitle = composeRule.onNodeWithText(text(R.string.group_sync_details))
        val warning = composeRule.onNodeWithTag("conversation.sync.details")

        warning.performClick()
        detailsTitle.assertIsDisplayed()
        composeRule.runOnIdle { account.value = "bob" }
        detailsTitle.assertDoesNotExist()

        warning.performClick()
        detailsTitle.assertIsDisplayed()
        composeRule.runOnIdle { group.value = "04".repeat(32) }
        detailsTitle.assertDoesNotExist()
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

    /** Captures the conversation area with the requested sync and recovery state. */
    private fun captureConversation(
        theme: FeatureShotTheme,
        title: String,
        notice: ConversationSyncNotice,
        imagePath: String,
    ) {
        val app = topBarTestAppState(context, ACCOUNT_REF, ACCOUNT_ID)
        val group = topBarTestGroup(GROUP_ID, ACCOUNT_ID).copy(name = title)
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
        val GROUP_ID = "03".repeat(32)
        const val STALLED_CHAT = "Neighbourhood watch"
        const val PARKED_CHAT = "Book club"
        val STALLED =
            ConversationSyncNotice(
                R.string.group_sync_stalled,
                GroupSyncIndicator.Stalled,
                activity = GroupSyncIndicator.Stalled,
            )
        val PARKED =
            ConversationSyncNotice(
                R.string.group_convergence_parked,
                GroupSyncIndicator.MayBeMissing,
                showRecoveryCard = true,
            )
    }
}
