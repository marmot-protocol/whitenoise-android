package dev.ipf.whitenoise.android.ui.conversation

import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Observes the viewport on the real Android draw that first exposes a global search result. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ConversationSearchFirstFrameAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun olderSearchHitIsVisibleInFirstTranscriptDraw() = assertFirstDrawAtHit(pauseDuringPlacement = false)

    @Test
    fun olderSearchHitSurvivesPauseDuringFirstPlacement() = assertFirstDrawAtHit(pauseDuringPlacement = true)

    /** A roster profile jump shows the older message and consumes Back inside the conversation. */
    @Test
    fun profileJumpLandsOnOlderMessageAndBackReturnsToGroupDetails() {
        val fixture = composeRule.runOnUiThread { OlderSearchHitFixture() }
        val surface = ConversationSurfaceState(returnToGroupDetailsInitially = true)
        val leftConversation = AtomicBoolean()
        try {
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.latestWindowReady }
            composeRule.runOnUiThread { ConversationTranscriptDrawProbe.observer = fixture::recordFirstDraw }
            composeRule.setContent {
                fixture.RenderConversation(0.dp, routeInMotion = false, surfaceState = surface) {
                    leftConversation.set(true)
                }
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.jumpRequested.isCompleted }
            fixture.jumpReply.complete(Unit)
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.firstDraw.get() != null }
            val first = checkNotNull(fixture.firstDraw.get())
            assertTrue("older profile target must be visible", "msg:${fixture.targetId}" in first.visibleItemKeys)

            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            assertTrue("system Back was dispatched", device.pressBack())
            composeRule.onNodeWithTag("chat_info.list").assertIsDisplayed()
            composeRule.runOnIdle {
                assertFalse(surface.returnToGroupDetailsOnBack.value)
                assertFalse(leftConversation.get())
            }
        } finally {
            composeRule.runOnUiThread {
                ConversationTranscriptDrawProbe.observer = null
                fixture.controller.onCleared()
                fixture.jumpReply.cancel()
            }
        }
    }

    private fun assertFirstDrawAtHit(pauseDuringPlacement: Boolean) {
        val activity = composeRule.activity
        val fixture = composeRule.runOnUiThread { OlderSearchHitFixture() }
        val mounted = mutableStateOf(true)
        val routeInMotion = mutableStateOf(false)
        val searchChromeInset = mutableStateOf(240.dp)
        try {
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.latestWindowReady }
            composeRule.runOnUiThread { ConversationTranscriptDrawProbe.observer = fixture::recordFirstDraw }
            composeRule.setContent {
                if (mounted.value) {
                    fixture.RenderConversation(searchChromeInset.value, routeInMotion.value)
                }
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.jumpRequested.isCompleted }
            awaitRootDraw(activity, fixture)
            assertTrue("the pinned target window still hides the transcript", fixture.firstDraw.get() == null)

            composeRule.runOnUiThread {
                routeInMotion.value = true
                fixture.jumpReply.complete(Unit)
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.targetWindowReady }
            awaitRootDraw(activity, fixture)
            assertTrue("the transcript stays hidden while the destination is moving", fixture.firstDraw.get() == null)

            if (pauseDuringPlacement) {
                composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.placementActive.get() }
                composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { !fixture.placementActive.get() }
                composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.placementActive.get() }
                assertTrue("the transcript stays hidden during restoration", fixture.firstDraw.get() == null)
            }

            // Let the measured viewport grow after the older page arrives, as when the search keyboard closes.
            composeRule.runOnUiThread {
                searchChromeInset.value = 0.dp
                routeInMotion.value = false
            }
            composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) { fixture.firstDraw.get() != null }
            val first = checkNotNull(fixture.firstDraw.get())
            assertTrue(
                "the first painted viewport must contain the older search hit",
                "msg:${fixture.targetId}" in first.visibleItemKeys,
            )
        } finally {
            composeRule.runOnUiThread {
                mounted.value = false
                ConversationTranscriptDrawProbe.observer = null
                fixture.controller.onCleared()
                fixture.jumpReply.cancel()
            }
        }
    }

    private fun awaitRootDraw(
        activity: ComponentActivity,
        fixture: OlderSearchHitFixture,
    ) {
        val drawsBeforeCheckpoint =
            composeRule.runOnUiThread {
                activity.window.decorView.invalidate()
                fixture.startedRootDraws
            }
        composeRule.waitUntil(timeoutMillis = DRAW_TIMEOUT_MS) {
            fixture.completedRootDraws.get() > drawsBeforeCheckpoint
        }
    }
}

private const val DRAW_TIMEOUT_MS = 10_000L

/** The recent page excludes the hit and the exact jump returns enough newer rows to require scrolling. */
private class OlderSearchHitFixture : ConversationScrollEvidenceSink {
    private val group = conversationTimelineTestGroup()
    private val members = conversationTimelineMemberSnapshot()
    private val rows =
        (1..53).map { index ->
            timelineRecord(index.toString(16).padStart(64, '0'), index.toULong(), "Fixture message $index")
        }
    val targetId = rows.first().messageIdHex
    val jumpRequested = CompletableDeferred<Unit>()
    val jumpReply = CompletableDeferred<Unit>()
    private val olderPage = TimelinePageOutcome.Advanced(timelinePage(*rows.toTypedArray()))
    private val window =
        ScriptedConversationTimelineSubscription(
            snapshotPage = timelinePage(*rows.takeLast(50).toTypedArray()).copy(hasMoreBefore = true),
            backwardsOutcomes =
                mutableListOf(TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, null)),
            jumpOutcomes = mutableListOf(ConversationJumpOutcome.Window(olderPage)),
        ).apply {
            beforeJumpReply = {
                jumpRequested.complete(Unit)
                jumpReply.await()
            }
        }
    private val liveSubscriptions = ScriptedConversationLiveSubscriptions(listOf(window), group).subscriptions
    private val appState =
        conversationTimelineTestAppState(liveSubscriptions).also {
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(it, AppPhase.Ready)
        }
    private val chatRow =
        notificationChatListRow().copy(
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
        )
    private val chat = ChatListItem(group, null, null, 1, members, projection = chatRow)
    val controller =
        ConversationController(
            appState,
            group,
            initialMemberSnapshot = members,
            initialChatListRow = chatRow,
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
        )
    val latestWindowReady: Boolean
        get() =
            controller.hasPublishedAuthoritativeTimeline && !controller.isLoading && controller.timeline.isNotEmpty()
    val targetWindowReady: Boolean
        get() = controller.timeline.any { it.record.messageIdHex == targetId }

    var startedRootDraws = 0
        private set
    val completedRootDraws = AtomicInteger()
    val firstDraw = AtomicReference<ConversationTranscriptDraw?>()
    val placementActive = AtomicBoolean()

    override fun onViewport(snapshot: ConversationViewportEvidence) {
        val jump = snapshot.mode as? ConversationScrollMode.ProgrammaticJump
        placementActive.set(jump?.reason == ConversationScrollReason.FocusMessage && jump.targetMessageId == targetId)
    }

    override fun onWrite(write: ConversationScrollWriteEvidence) = Unit

    fun recordFirstDraw(frame: ConversationTranscriptDraw) {
        if (frame.controller === controller) firstDraw.compareAndSet(null, frame)
    }

    /** Mounts the real conversation surface with a seeded runtime and captures its first transcript draw. */
    @Composable
    fun RenderConversation(
        searchChromeInset: Dp,
        routeInMotion: Boolean,
        surfaceState: ConversationSurfaceState? = null,
        onBack: () -> Unit = {},
    ) {
        ObserveRootDraws()
        CompositionLocalProvider(LocalConversationScrollEvidenceSink provides this) {
            WhiteNoiseTheme {
                Box(Modifier.fillMaxSize().padding(bottom = searchChromeInset)) {
                    ConversationScreen(
                        appState = appState,
                        chat = chat,
                        controller = controller,
                        onBack = onBack,
                        surfaceState = surfaceState,
                        focusMessageId = targetId,
                        focusFromSearch = true,
                        chatListOpen = true,
                        routeTransitionInProgress = routeInMotion,
                    )
                }
            }
        }
    }

    @Composable
    private fun ObserveRootDraws() {
        val view = LocalView.current
        DisposableEffect(view) {
            val observer = view.viewTreeObserver
            val listener =
                ViewTreeObserver.OnDrawListener {
                    val drawNumber = ++startedRootDraws
                    val completed = ConversationTranscriptDrawProbe.beginRootDraw()
                    view.post {
                        completed?.invoke()
                        completedRootDraws.set(drawNumber)
                    }
                }
            observer.addOnDrawListener(listener)
            onDispose { if (observer.isAlive) observer.removeOnDrawListener(listener) }
        }
    }
}
