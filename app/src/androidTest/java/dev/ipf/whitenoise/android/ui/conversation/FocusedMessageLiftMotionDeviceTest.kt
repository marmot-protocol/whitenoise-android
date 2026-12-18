package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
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
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Clockless real-device verification of focused-message lift, More/Fewer disclosure, and tall
 * message compaction on AMOLED. Uses ActivityScenarioRule + UiDevice (no ComposeTestRule clock)
 * so every transition runs at native 60 fps wall-clock timing on hardware.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class FocusedMessageLiftMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    @Test
    fun longPressPreservesTextWidthAndAnimatesDisclosureAndCompaction() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val (controller, density) = renderConversation()
        try {
            scenario.scenario.traceMotionFrames("lift") { mark ->
                val multiline =
                    checkNotNull(device.wait(Until.findObject(By.textContains("width stays locked")), TIMEOUT_MS))
                val sourceWidthDp = multiline.visibleBounds.width() / density
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                mark("lift_short")
                longPress(device, multiline.visibleBounds)
                val more = checkNotNull(device.wait(Until.findObject(By.text("More actions")), TIMEOUT_MS))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                val preview = device.wait(Until.findObject(By.descContains("width stays locked")), TIMEOUT_MS)
                assertNotNull("lifted preview should expose its content description", preview)
                val previewWidthDp = checkNotNull(preview).visibleBounds.width() / density
                val maxBubbleDp = sourceWidthDp + BUBBLE_HORIZONTAL_PADDING_DP + WIDTH_TOLERANCE_DP
                assertTrue(
                    "lifted preview ($previewWidthDp dp) must keep source bubble width (<= $maxBubbleDp dp)",
                    previewWidthDp <= maxBubbleDp,
                )

                mark("more")
                more.click()
                val fewer = checkNotNull(device.wait(Until.findObject(By.text("Fewer actions")), TIMEOUT_MS))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                mark("fewer")
                fewer.click()
                assertNotNull(device.wait(Until.findObject(By.text("More actions")), TIMEOUT_MS))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                mark("back_short")
                device.pressBack()
                assertTrue(device.wait(Until.gone(By.text("More actions")), TIMEOUT_MS))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                val tall =
                    checkNotNull(device.wait(Until.findObject(By.textContains("Line one of a longer")), TIMEOUT_MS))
                mark("lift_tall")
                longPress(device, tall.visibleBounds)
                assertNotNull(device.wait(Until.findObject(By.text("More actions")), TIMEOUT_MS))
                SystemClock.sleep(INSPECTION_PAUSE_MS)

                mark("back_tall")
                device.pressBack()
                assertTrue(device.wait(Until.gone(By.text("More actions")), TIMEOUT_MS))
                SystemClock.sleep(INSPECTION_PAUSE_MS)
            }
        } finally {
            scenario.scenario.onActivity { controller.onCleared() }
        }
    }

    private fun longPress(
        device: UiDevice,
        bounds: android.graphics.Rect,
    ) {
        device.swipe(bounds.centerX(), bounds.centerY(), bounds.centerX(), bounds.centerY(), LONG_PRESS_STEPS)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Suppress("DEPRECATION")
    private fun renderConversation(): Pair<ConversationController, Float> {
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
        var density = 1f
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            density = activity.resources.displayMetrics.density
            runBlocking {
                controller.applyTimelinePage(
                    page = timelinePage(*records.toTypedArray()),
                    replaceWindow = true,
                    updatePagination = true,
                )
            }
            controller.markAuthoritativeTimelinePublishedForTest()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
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
            }
        }
        return controller to density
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

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val INSPECTION_PAUSE_MS = 950L
        const val LONG_PRESS_STEPS = 80
        const val BUBBLE_HORIZONTAL_PADDING_DP = 24f
        const val WIDTH_TOLERANCE_DP = 4f
    }
}
