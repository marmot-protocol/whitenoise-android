package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.groupConversationSnapshotFixture
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GroupManagementSnapshotRefreshEffectTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun settledRosterTriggersOneNewSnapshotThenEqualNativeRecordsStopRefreshing() {
        var reads = 0
        val active = mutableStateOf(true)
        val state =
            UiOtherFixtures.appState(
                ApplicationProvider.getApplicationContext<Context>(),
                "alice",
                accounts = listOf(UiOtherFixtures.account("alice", ConversationTimelineTestIds.ACCOUNT_ID)),
                accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            )
        val controller =
            ConversationController(
                appState = state,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupSnapshotReader = { _, _ ->
                    reads++
                    // Fresh FFI objects have equal values, just as repeated native reads do.
                    groupConversationSnapshotFixture("Timeline group", admin = true)
                },
            )
        try {
            composeRule.setContent { if (active.value) GroupManagementSnapshotRefreshEffect(controller) }
            composeRule.waitForIdle()
            assertEquals(2, reads)
            composeRule.runOnIdle { active.value = false }
            composeRule.waitForIdle()
            assertEquals(2, reads)
        } finally {
            controller.onCleared()
        }
    }
}
