package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.AccountRecoveryStatusFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the conversation warning from native event projection through the actual Android details sheet. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationSyncNoticeAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Catch-up and refusals stay quiet. A native stall opens Details until the affected chat progresses. */
    @Test
    fun catchUpAndRefusalsStayQuietUntilStallThenProgressDismissesDetails() {
        val activity = composeRule.activity
        val preferencesName = "conversation-sync-${System.nanoTime()}"
        val controller =
            composeRule.runOnUiThread {
                val group = conversationTimelineTestGroup()
                val scripts = ScriptedConversationLiveSubscriptions(emptyList(), group)
                val preferences = activity.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
                val appState = conversationTimelineTestAppState(scripts.subscriptions, preferences = preferences)
                ConversationController(appState, group)
            }
        val appState = controller.appState
        val sync = appState.runtimeMirrors.groupSync
        val stall = activity.getString(R.string.group_sync_stalled)
        val detailsTitle = activity.getString(R.string.group_sync_details)
        val explanation = activity.getString(R.string.group_sync_stalled_explanation)
        try {
            val navigation = ConversationNavigationState(null, ConversationSurfaceState())
            composeRule.setContent {
                LaunchedEffect(sync) {
                    sync.runReads(ConversationTimelineTestIds.ACCOUNT_REF) {
                        AccountRecoveryStatusFfi(listOf(ConversationTimelineTestIds.GROUP_ID), false, emptyList())
                    }
                }
                WhiteNoiseTheme {
                    ChatTopNotices(controller, appState, navigation, emptyList())
                }
            }

            composeRule.waitUntil { sync.factsFor(ConversationTimelineTestIds.ACCOUNT_REF)?.catchingUp == true }
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()
            composeRule.runOnIdle { sync.onRuntimeEvent(refusal("transport_deferred_capacity")) }
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()
            composeRule.runOnIdle { sync.onRuntimeEvent(refusal("transport_deferred_retry_budget")) }
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()

            composeRule.runOnIdle { sync.onRuntimeEvent(stallEscalated()) }
            composeRule.onNodeWithText(stall).assertIsDisplayed()
            composeRule.onNodeWithTag("conversation.sync.details").performClick()
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            composeRule.onNode(hasText(explanation) and hasAnyAncestor(hasTestTag("sheet.surface"))).assertIsDisplayed()
            composeRule.onNodeWithText(activity.getString(R.string.retry)).assertDoesNotExist()

            val progress = GroupEventKindFfi.EpochChanged(7uL, 8uL)
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(progress, groupId = "dd".repeat(32))) }
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            val olderEpoch = GroupEventKindFfi.EpochChanged(5uL, 6uL)
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(olderEpoch)) }
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            val equalEpoch = GroupEventKindFfi.EpochChanged(6uL, 7uL)
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(equalEpoch)) }
            composeRule.onNodeWithText(detailsTitle).assertIsDisplayed()
            composeRule.runOnIdle { sync.onRuntimeEvent(groupEvent(progress)) }
            composeRule.onNodeWithText(detailsTitle).assertDoesNotExist()
            composeRule.onNodeWithTag("conversation.sync.notice").assertDoesNotExist()
        } finally {
            composeRule.runOnIdle {
                controller.onCleared()
                activity.deleteSharedPreferences(preferencesName)
            }
        }
    }

    /** Reports a confirmed stall at the fixture group's current epoch. */
    private fun stallEscalated() =
        MarmotEventFfi.EpochStallEscalated(
            ConversationTimelineTestIds.ACCOUNT_ID,
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
            7uL,
            3u,
        )

    /** Reports one delivery refusal using the reason supplied by the runtime. */
    private fun refusal(resource: String): MarmotEventFfi.GroupEvent {
        val kind = GroupEventKindFfi.TransportObjectResourceRefused("message", resource)
        return groupEvent(kind)
    }

    /** Targets the fixture account and defaults to the conversation shown on screen. */
    private fun groupEvent(
        kind: GroupEventKindFfi,
        groupId: String = ConversationTimelineTestIds.GROUP_ID,
    ) = MarmotEventFfi.GroupEvent(
        ConversationTimelineTestIds.ACCOUNT_ID,
        ConversationTimelineTestIds.ACCOUNT_REF,
        groupId,
        kind,
    )
}
