package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.width
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_ACTION_DISCLOSURE_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_MENU_TEST_TAG
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-device verification of focused-message lift geometry and disclosure motion on AMOLED.
 * Runs in the real conversation window against hardware RenderNode layers so width preservation,
 * compacting rounded fade-through, and More/Fewer action disclosure can be inspected on hardware.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class FocusedMessageLiftMotionDeviceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<BackOptInFixtureActivity>()

    @Before
    @Suppress("DEPRECATION")
    fun configureWindow() {
        composeRule.runOnUiThread {
            composeRule.activity.enableEdgeToEdge()
            composeRule.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    @Test
    fun longPressPreservesTextWidthAndAnimatesDisclosureAndCompaction() {
        val controller = renderConversation()
        try {
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            pauseForInspection()

            val multilineNode =
                composeRule.onNodeWithText("width stays locked", substring = true, useUnmergedTree = true)
            val sourceWidth = multilineNode.getBoundsInRoot().width
            multilineNode.performTouchInput { longClick() }
            composeRule.waitUntil(TIMEOUT_MS) { menuNodes() == 1 }
            composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
            pauseForInspection()

            val previewWidth =
                composeRule
                    .onNodeWithTag("message-actions-preview", useUnmergedTree = true)
                    .getBoundsInRoot()
                    .width
            // sourceWidth measures the inner text node; the outer bubble adds 12.dp horizontal padding on each side.
            val maxBubbleWidthDp = sourceWidth.value + BUBBLE_HORIZONTAL_PADDING_DP + WIDTH_TOLERANCE_DP
            assertTrue(
                "lifted preview ($previewWidth) must preserve source bubble width (<= $maxBubbleWidthDp.dp)",
                previewWidth.value <= maxBubbleWidthDp,
            )

            composeRule.onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG, useUnmergedTree = true).performClick()
            pauseForInspection()
            composeRule.onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG, useUnmergedTree = true).performClick()
            pauseForInspection()

            device.pressBack()
            composeRule.waitUntil(TIMEOUT_MS) { menuNodes() == 0 }
            pauseForInspection()

            composeRule
                .onNodeWithText("Line one of a longer outgoing", substring = true, useUnmergedTree = true)
                .performTouchInput { longClick() }
            composeRule.waitUntil(TIMEOUT_MS) { menuNodes() == 1 }
            pauseForInspection()

            device.pressBack()
            composeRule.waitUntil(TIMEOUT_MS) { menuNodes() == 0 }
            pauseForInspection()
        } finally {
            composeRule.runOnUiThread { controller.onCleared() }
        }
    }

    private fun renderConversation(): ConversationController {
        val records = fixtureRecords()
        val group = conversationTimelineTestGroup()
        val members = conversationTimelineMemberSnapshot()
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = members,
                startOnConstruction = false,
            )
        composeRule.runOnUiThread {
            runBlocking {
                controller.applyTimelinePage(
                    page = timelinePage(*records.toTypedArray()),
                    replaceWindow = true,
                    updatePagination = true,
                )
            }
            controller.markAuthoritativeTimelinePublishedForTest()
        }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                ConversationScreen(
                    appState = appState,
                    chat = ChatListItem(group, null, null, 1, memberSnapshot = members),
                    controller = controller,
                    onBack = {},
                    surfaceState = ConversationSurfaceState(),
                    restoredScrollSnapshot =
                        ConversationScrollSnapshot(
                            firstVisibleItemIndex = 0,
                            firstVisibleItemScrollOffset = 0,
                            anchorItemId = "msg:${records.last().messageIdHex}",
                            anchorMessageIdHex = records.last().messageIdHex,
                        ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertIsDisplayed()
        return controller
    }

    private fun fixtureRecords() =
        listOf(
            timelineRecord("1".repeat(64), 100uL, "Hey! Checking the animation polish."),
            timelineRecord(
                "2".repeat(64),
                200uL,
                "When you long press a multi-line message, the width stays locked " +
                    "and every line settles cleanly without reflowing.",
            ),
            timelineRecord(
                "3".repeat(64),
                300uL,
                listOf(
                    "Line one of a longer outgoing update about the animation pass.",
                    "Line two confirms the bubble keeps its transcript width.",
                    "Line three checks rounded clipping as the preview compacts.",
                    "Line four verifies fade-through timing without a hard snap.",
                    "Line five keeps the border continuous across travel.",
                    "Line six tests smooth return to the original tall bubble.",
                    "Line seven makes sure height exceeds the five-line preview cap.",
                    "Line eight completes the compacting transition case.",
                ).joinToString("\n"),
            ).copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID),
            timelineRecord("4".repeat(64), 400uL, "Ready for the hardware recording.")
                .copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID),
        )

    private fun menuNodes(): Int =
        composeRule
            .onAllNodesWithTag(MESSAGE_ACTION_MENU_TEST_TAG, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .size

    private fun pauseForInspection() {
        SystemClock.sleep(INSPECTION_PAUSE_MS)
        composeRule.waitForIdle()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val INSPECTION_PAUSE_MS = 850L
        const val BUBBLE_HORIZONTAL_PADDING_DP = 24f
        const val WIDTH_TOLERANCE_DP = 4f
    }
}
