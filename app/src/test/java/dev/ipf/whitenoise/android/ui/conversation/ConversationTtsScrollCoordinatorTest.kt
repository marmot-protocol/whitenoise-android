package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsSpokenTextSpan
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsSentenceProjectionSegment
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** Verifies [ConversationTtsFollowEffects]'s live `scrollCoordinator.mode` collector in Compose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationTtsScrollCoordinatorTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Explicit navigation jumps suspend automatic follow across sentence advances, pause, error, and Retry
     * until the user explicitly presses Resume follow.
     */
    @Test
    fun scrollCoordinatorExplicitJumpsSuspendFollowUntilResumeFollowPressed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val groupId = "a".repeat(64)
        val harness = mountFollowEffectsHarness(context, groupId)
        val resumeLabel = context.getString(R.string.tts_resume_follow)

        try {
            assertTrue(harness.handle.policy.isFollowEnabled)
            composeRule.onNodeWithContentDescription(resumeLabel).assertDoesNotExist()
            val reasons =
                listOf(
                    ConversationScrollReason.Search,
                    ConversationScrollReason.Reply,
                    ConversationScrollReason.Mention,
                    ConversationScrollReason.UnreadStart,
                    ConversationScrollReason.JumpToNewest,
                )
            reasons.forEachIndexed { index, reason ->
                harness.scope.launch {
                    harness.coordinator.programmaticJump(targetMessageId = "target-$index", reason = reason) {
                        withFrameNanos { }
                    }
                }
                composeRule.waitUntil(5_000) { !harness.handle.policy.isFollowEnabled }
                composeRule.onNodeWithContentDescription(resumeLabel).assertIsDisplayed()
                if (index == 0) {
                    assertManualOwnershipSurvivesPlaybackTransitions(
                        harness.appState,
                        harness.engine,
                        harness.handle,
                        resumeLabel,
                    )
                }
                composeRule.onNodeWithContentDescription(resumeLabel).performClick()
                composeRule.waitForIdle()
                assertTrue("Resume follow must restore follow after $reason", harness.handle.policy.isFollowEnabled)
                composeRule.onNodeWithContentDescription(resumeLabel).assertDoesNotExist()
            }
        } finally {
            harness.appState.stopSpeaking()
        }
    }

    private fun assertManualOwnershipSurvivesPlaybackTransitions(
        appState: WhiteNoiseAppState,
        engine: FakeSessionEngine,
        handle: ConversationTtsFollowHandle,
        resumeLabel: String,
    ) {
        composeRule.runOnIdle { engine.complete(0) }
        composeRule.waitForIdle()
        assertEquals(1, appState.ttsController.state.value.sentenceIndexWithinMessage)
        assertFalse(handle.policy.isFollowEnabled)
        composeRule.onNodeWithContentDescription(resumeLabel).assertIsDisplayed()

        composeRule.runOnIdle { appState.ttsController.pause() }
        composeRule.waitForIdle()
        assertTrue(appState.ttsController.state.value is TtsState.Paused)
        assertFalse(handle.policy.isFollowEnabled)

        val beforeResume = engine.spoken.size
        composeRule.runOnIdle { appState.ttsController.resume() }
        composeRule.waitForIdle()
        assertTrue(appState.ttsController.state.value is TtsState.Speaking)
        assertTrue(engine.spoken.size > beforeResume)
        assertFalse(handle.policy.isFollowEnabled)

        composeRule.runOnIdle { engine.fail(beforeResume, TextToSpeech.ERROR_SYNTHESIS) }
        composeRule.waitForIdle()
        val pausedError = appState.ttsController.state.value as? TtsState.Paused
        assertNotNull("recoverable synthesis failure must expose error state", pausedError?.error)
        assertFalse(handle.policy.isFollowEnabled)
        composeRule.onNodeWithContentDescription(resumeLabel).assertIsDisplayed()

        composeRule.runOnIdle { appState.ttsController.resume() }
        composeRule.waitForIdle()
        assertTrue("Retry must resume playback", appState.ttsController.state.value is TtsState.Speaking)
        assertFalse(handle.policy.isFollowEnabled)
        composeRule.onNodeWithContentDescription(resumeLabel).assertIsDisplayed()
    }

    private class FollowEffectsHarness(
        val appState: WhiteNoiseAppState,
        val engine: FakeSessionEngine,
        val coordinator: ConversationScrollCoordinator,
        val handle: ConversationTtsFollowHandle,
        val scope: CoroutineScope,
    )

    private fun mountFollowEffectsHarness(
        context: Context,
        groupId: String,
    ): FollowEffectsHarness {
        val appState = createAppState(context)
        val group = topBarTestGroup(groupId, adminId = "b".repeat(64))
        appState.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(snapshotPage = null)),
                group = group,
            ).subscriptions
        val engine = FakeSessionEngine()
        appState.publishTtsResolution(TtsResolutionResult(TextToSpeech.ERROR, emptyList(), null, null))
        appState.ttsController.attachEngine(engine)
        val controller = ConversationController(appState, group)
        val body = "First sentence. Second sentence. Third sentence. Fourth sentence."
        val entry =
            TtsSpeakableEntry(
                senderKey = "alice",
                senderDisplayName = "Alice",
                text = body,
                messageIdHex = "message-1",
                projectionId = "projection-message-1",
                timelineAt = 42uL,
                spokenTextSpans =
                    listOf(
                        TtsSpokenTextSpan(
                            spoken = TtsTextRange(0, body.length),
                            visible = TtsVisibleTextSpan("plain", 0, body.length),
                        ),
                    ),
                visibleLeaves = mapOf("plain" to body),
                sourceText = body,
                conversationMemberCount = 2,
            )
        assertTrue(appState.speakAloudAutoRead(groupId, listOf(entry), Locale.US))
        lateinit var coordinator: ConversationScrollCoordinator
        lateinit var handle: ConversationTtsFollowHandle
        lateinit var scope: CoroutineScope
        composeRule.setContent {
            WhiteNoiseTheme {
                FollowEffectsTestHost(
                    appState = appState,
                    controller = controller,
                    groupId = groupId,
                    onReady = { liveCoordinator, liveHandle, liveScope ->
                        coordinator = liveCoordinator
                        handle = liveHandle
                        scope = liveScope
                    },
                )
            }
        }
        composeRule.waitForIdle()
        return FollowEffectsHarness(appState, engine, coordinator, handle, scope)
    }

    @Composable
    private fun FollowEffectsTestHost(
        appState: WhiteNoiseAppState,
        controller: ConversationController,
        groupId: String,
        onReady: (ConversationScrollCoordinator, ConversationTtsFollowHandle, CoroutineScope) -> Unit,
    ) {
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val coordinator =
            remember(listState) {
                ConversationScrollCoordinator(
                    writer = LazyListConversationScrollWriter(listState),
                    initialMode = ConversationScrollMode.ReadingHistory(null, 0),
                )
            }
        val handle = rememberConversationTtsFollowHandle(groupId)
        val rowInstance = remember { Any() }
        val coverage = remember { setOf(TtsSentenceProjectionSegment("plain", 0, 16)) }
        onReady(coordinator, handle, scope)
        val ttsState by appState.ttsController.state.collectAsState()
        val activeTarget = ttsState.conversationFollowTargetOrNull()
        LaunchedEffect(activeTarget) {
            handle.sentenceLayouts.updateViewportBounds(VIEWPORT_BOUNDS)
            if (activeTarget != null) {
                handle.sentenceLayouts.mountRow(activeTarget.messageIdHex, rowInstance)
                handle.sentenceLayouts.report(
                    ConversationTtsSentenceLayoutReport(
                        target = activeTarget,
                        rowInstance = rowInstance,
                        renderedLeafId = "plain",
                        boundsInWindow = VISIBLE_SENTENCE_BOUNDS,
                        coverage = coverage,
                        expectedCoverage = coverage,
                    ),
                )
            }
        }
        ConversationTtsFollowEffects(
            appState = appState,
            controller = controller,
            listState = listState,
            scrollCoordinator = coordinator,
            handle = handle,
            initialTimelineAnchored = true,
            renderedTimeline = emptyList(),
            timelineItemHeightsPx = emptyMap(),
            currentTimelineListIndex = { null },
            currentScrollAnchor = {
                ConversationScrollAnchor(
                    listIndex = listState.firstVisibleItemIndex,
                    pixelOffset = listState.firstVisibleItemScrollOffset,
                    itemId = null,
                    messageId = null,
                )
            },
        )
        if (handle.showResumeAction) {
            TtsResumeFollowButton(onClick = handle::resumeFollow)
        }
    }

    private fun createAppState(context: Context): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ConversationMsgMediaFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(ConversationMsgMediaFixtures.runningLocalAccount("account", "id")),
            activeAccountRef = "account",
            preferences = context.getSharedPreferences("ConversationTtsScrollCoordinatorTest", Context.MODE_PRIVATE),
        )

    private companion object {
        val VIEWPORT_BOUNDS = Rect(0f, 100f, 300f, 600f)
        val VISIBLE_SENTENCE_BOUNDS = Rect(0f, 140f, 300f, 190f)
    }
}
