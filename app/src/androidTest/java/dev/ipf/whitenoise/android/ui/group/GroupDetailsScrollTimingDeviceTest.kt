package dev.ipf.whitenoise.android.ui.group

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.AppRevision
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Measures Android frame deadlines while touch input moves the AMOLED overview of a synthetic 200-member group. */
@ManualDeviceFixture
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
@RequiresApi(Build.VERSION_CODES.S)
@RunWith(AndroidJUnit4::class)
class GroupDetailsScrollTimingDeviceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** Warms the screen and measures repeated scrolls with the same gesture and populated overview. */
    @Test
    fun measureAmoledGroupDetailsOverviewScroll() {
        val controller = renderGroup()
        try {
            composeRule.onNodeWithTag(ALL_MEMBERS).assertExists()
            composeRule.onNodeWithTag(OVERVIEW).assertIsDisplayed()
            repeat(WARMUP_PAIRS) { scrollPair() }
            val probe = GroupDetailsFrameProbe(composeRule.activity.window)
            val started = System.nanoTime()
            val ended =
                probe.use {
                    repeat(MEASURED_PAIRS) { scrollPair() }
                    System.nanoTime()
                }
            val frames = probe.framesBetween(started, ended)
            assertTrue("frame callbacks dropped: ${probe.dropped.get()}", probe.dropped.get() == 0)
            assertTrue("expected at least $MIN_FRAMES scroll frames, got ${frames.size}", frames.size >= MIN_FRAMES)
            report(frames)
        } finally {
            composeRule.runOnIdle { controller.onCleared() }
        }
    }

    /** Reports frame counts and percentiles with the underlying display-deadline samples for comparison. */
    private fun report(frames: List<GroupDetailsFrameProbe.Frame>) {
        val missed = frames.count { it.durationNs > it.deadlineNs }
        val durations = frames.map { it.durationNs }.sorted()
        fun percentile(fraction: Double): Long = durations[ceil(durations.size * fraction).toInt() - 1]
        instrumentation.sendStatus(
            0,
            Bundle().apply {
                putString(
                    "group_details_timing",
                    "revision=${AppRevision.SHORT_SHA} members=$MEMBERS pairs=$MEASURED_PAIRS " +
                        "frames=${frames.size} missed_deadline=$missed " +
                        "p50_ns=${percentile(0.50)} p95_ns=${percentile(0.95)}",
                )
                frames.chunked(FRAMES_PER_STATUS).forEachIndexed { index, batch ->
                    putString(
                        "group_details_frame_samples_$index",
                        batch.joinToString(",") { "${it.vsyncNs}:${it.durationNs}:${it.deadlineNs}" },
                    )
                }
            },
        )
    }

    /** Supplies an offline roster at the native reader boundary and opens the production overview. */
    private fun renderGroup(): ConversationController {
        val group =
            conversationTimelineTestGroup().copy(
                name = "Large group",
                description = "Synthetic group for measuring the overview and member preview.",
            )
        val baseRoster = conversationTimelineGroupRoster()
        val self = baseRoster.members.single()
        val members =
            listOf(self) + (1 until MEMBERS).map { index ->
                self.copy(
                    memberIdHex = index.toString(16).padStart(64, '0'),
                    account = null,
                    local = false,
                    isAdmin = false,
                    isSelf = false,
                    npub = "npub-fixture-$index",
                    displayName = "Member $index",
                )
            }
        val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
        val state = conversationTimelineTestAppState(subscriptions)
        check(state.allowChatScreenshotsInChats) { "This fixture needs an unprotected window for AMOLED capture." }
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group,
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        members.map { AppGroupMemberRecordFfi(it.memberIdHex, it.account, it.local) },
                    ),
                groupRosterReader = { _, _ -> baseRoster.copy(members = members, memberCount = MEMBERS.toUInt()) },
            )
        runBlocking { controller.retryMembers() }
        composeRule.runOnUiThread { composeRule.activity.enableEdgeToEdge() }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                GroupDetailsScreen(state, controller, onBack = {}, onLeft = {})
            }
        }
        return controller
    }

    /** Scrolls in both directions and verifies that each gesture moved the overview. */
    private fun scrollPair() {
        val node = composeRule.onNodeWithTag(OVERVIEW).fetchSemanticsNode()
        val axis = node.config[SemanticsProperties.VerticalScrollAxisRange]
        val bounds = node.boundsInWindow
        val centerX = bounds.center.x.roundToInt()
        val centerY = bounds.center.y.roundToInt()
        val halfTravel = minOf(bounds.height * 0.30f, axis.maxValue() * 0.38f).roundToInt()
        assertTrue("overview has too little scroll travel", halfTravel >= MIN_TRAVEL_PX)
        swipe(axis, centerX, centerY + halfTravel, centerY - halfTravel)
        swipe(axis, centerX, centerY - halfTravel, centerY + halfTravel)
    }

    /** Injects a paced device swipe and waits for the resulting scroll to settle. */
    private fun swipe(
        axis: ScrollAxisRange,
        x: Int,
        start: Int,
        end: Int,
    ) {
        val before = axis.value()
        assertTrue("touch injection failed", UiDevice.getInstance(instrumentation).swipe(x, start, x, end, SWIPE_STEPS))
        composeRule.waitForIdle()
        assertTrue("overview did not move from $before", abs(axis.value() - before) >= MIN_TRAVEL_PX)
    }

    private companion object {
        const val OVERVIEW = "chat_info.list"
        const val ALL_MEMBERS = "chat_info.all_members"
        const val MEMBERS = 200
        const val PUBLIC_KEY_HEX_LENGTH = 64
        const val MIN_TRAVEL_PX = 32
        const val WARMUP_PAIRS = 2
        const val MEASURED_PAIRS = 8
        const val SWIPE_STEPS = 90
        const val MIN_FRAMES = 100
        const val FRAMES_PER_STATUS = 50
    }
}

/** Reads the framework-provided deadline for each rendered frame on a background handler. */
@RequiresApi(Build.VERSION_CODES.S)
private class GroupDetailsFrameProbe(
    private val window: Window,
) : AutoCloseable {
    private val thread = HandlerThread("details-frame-metrics").apply { start() }
    private val frames = ConcurrentLinkedQueue<Frame>()
    val dropped = AtomicInteger()
    private val listener =
        Window.OnFrameMetricsAvailableListener { _, metrics, missedCallbacks ->
            dropped.addAndGet(missedCallbacks)
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
            if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L && duration > 0L && deadline > 0L) {
                frames.add(Frame(metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP), duration, deadline))
            }
        }

    init {
        window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
    }

    /** Returns draws whose intended vsync falls within the measurement window. */
    fun framesBetween(started: Long, ended: Long): List<Frame> = frames.filter { it.vsyncNs in started..<ended }

    /** Detaches the listener and drains its callback thread. */
    override fun close() {
        window.removeOnFrameMetricsAvailableListener(listener)
        thread.quitSafely()
        thread.join()
    }

    data class Frame(
        val vsyncNs: Long,
        val durationNs: Long,
        val deadlineNs: Long,
    )
}
