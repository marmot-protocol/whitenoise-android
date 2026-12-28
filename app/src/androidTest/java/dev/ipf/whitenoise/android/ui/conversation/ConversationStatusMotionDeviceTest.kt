package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ForwardFailureStage
import dev.ipf.whitenoise.android.state.ForwardOperationPhase
import dev.ipf.whitenoise.android.state.ForwardOperationSnapshot
import dev.ipf.whitenoise.android.state.ForwardTargetPhase
import dev.ipf.whitenoise.android.state.ForwardTargetProgress
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_OPERATION_STATUS_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardOperationStatus
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real conversation status surfaces with locally supplied group and operation updates. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationStatusMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Preserve one chat header while its timer rolls between nonzero durations in both directions. */
    @Test
    fun timerRollsAcrossEnabledDurations() {
        val store = "timer-recording-${System.nanoTime()}"
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
                preferences = context.getSharedPreferences(store, Context.MODE_PRIVATE),
                marmotRuntimeFactory = { error("Offline header") },
                profileRefreshRequest = {},
            )
        app.markDisappearingTooltipShown()
        val group = conversationTimelineTestGroup().copy(disappearingMessageSecs = 300uL)
        val controller = ConversationController(app, group, startOnConstruction = false)
        try {
            val scene = SettingsRecording(scenario) { TimerHeader(controller) }
            val short = By.textContains(scene.string(R.string.disappearing_5_minutes))
            val long = By.textContains(scene.string(R.string.disappearing_1_day))
            scene.hold(short)
            scenario.scenario.traceMotionFrames("header_timer") { mark ->
                mark("day")
                scenario.scenario.onActivity { controller.group = group.copy(disappearingMessageSecs = 86_400uL) }
                scene.hold(long)
                scene.absent(short)
                mark("minutes")
                scenario.scenario.onActivity { controller.group = group }
                scene.hold(short)
                scene.absent(long)
            }
        } finally {
            scenario.scenario.onActivity {
                controller.onCleared()
                app.profileScope.cancel()
                app.mutationsScope.cancel()
            }
            context.deleteSharedPreferences(store)
        }
    }

    /** Keep one transfer and details sheet mounted across progress changes and one failed upload. */
    @Test
    fun forwardingProgressDetailsFailureAndRetry() {
        val upload = ForwardTargetPhase.Uploading
        val transferring = forwardState(upload, 0)
        var snapshot by mutableStateOf(transferring)
        var retries = 0
        val scene =
            SettingsRecording(scenario) {
                Box(Modifier.fillMaxSize()) {
                    ForwardOperationStatus(
                        snapshot = snapshot,
                        targetTitles = mapOf("a1" to "Family", "b2" to "Team"),
                        onCancel = { error("Cannot cancel after publication") },
                        onRetry = {
                            retries++
                            snapshot = transferring
                        },
                        onDismiss = { error("Expected Retry") },
                    )
                }
            }
        val strip = By.res(FORWARD_OPERATION_STATUS_TEST_TAG)
        scene.hold(strip)
        scenario.scenario.traceMotionFrames("forward_status") { mark ->
            mark("upload")
            scenario.scenario.onActivity { snapshot = forwardState(upload, 1) }
            scene.hold(strip)
            mark("details")
            scene.tap(strip)
            scene.hold(By.textContains("Family"))
            scene.find(By.textContains("Team"))
            mark("progress")
            scenario.scenario.onActivity { snapshot = forwardState(upload, 2) }
            scene.hold(By.textContains(context.getString(R.string.forward_uploading_attachments, 2, 3)))
            mark("failure")
            scenario.scenario.onActivity { snapshot = forwardState(ForwardTargetPhase.Failed, 2) }
            scene.hold(By.textContains(scene.string(R.string.forward_failed_upload)))
            mark("close")
            scene.tap(scene.text(R.string.close))
            scene.absent(By.textContains("Family"))
            scene.hold(By.textContains(context.resources.getQuantityString(R.plurals.forward_partial_summary, 2, 1, 2)))
            mark("retry")
            scene.tap(scene.text(R.string.retry))
            scene.hold(By.textContains(scene.string(R.string.forward_progress_title)))
            scene.absent(scene.text(R.string.retry))
            scenario.scenario.onActivity { assertEquals(1, retries) }
        }
    }
}

/** Navigation is inert so the production header remains visible throughout. */
@Composable
@Suppress("FunctionNaming")
private fun TimerHeader(controller: ConversationController) {
    Box(Modifier.fillMaxSize()) {
        ConversationTopBar(
            selectionMode = false,
            selectedCount = 0,
            onCloseSelection = {},
            searchOpen = false,
            searchQuery = "",
            onSearchQueryChange = {},
            onClearSearch = {},
            onCloseSearch = {},
            onSearchAction = {},
            searchFocusRequester = remember { FocusRequester() },
            appState = controller.appState,
            controller = controller,
            groupTitleCopy = GroupTitleCopy.Default,
            openedAsDmHint = false,
            openDetailsDescription = "Details",
            onOpenDetails = {},
            onBack = {},
        )
    }
}

/** Only the second destination still has work. No message or attachment reaches a transport. */
private fun forwardState(
    phase: ForwardTargetPhase,
    uploaded: Int,
): ForwardOperationSnapshot {
    val failed = phase == ForwardTargetPhase.Failed
    val target = ForwardTargetProgress("b2", phase, uploaded, totalAttachments = 3, totalMessages = 1)
    val first =
        target.copy(
            groupIdHex = "a1",
            phase = ForwardTargetPhase.Completed,
            uploadedAttachments = 3,
            sentMessages = 1,
        )
    return ForwardOperationSnapshot(
        phase = if (failed) ForwardOperationPhase.PartialFailure else ForwardOperationPhase.Running,
        preparedAttachments = 3,
        totalAttachments = 3,
        targets = listOf(first, if (failed) target.copy(failureStage = ForwardFailureStage.Upload) else target),
        publishStarted = true,
    )
}
