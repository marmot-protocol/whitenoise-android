package dev.ipf.whitenoise.android.ui.group

import android.animation.ValueAnimator
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.AppRevision
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Measures Android frame deadlines while touch input moves the AMOLED overview of a synthetic 200-member group. */
@ManualDeviceFixture
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
@RunWith(AndroidJUnit4::class)
class GroupDetailsScrollTimingDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)

    /** Warms the screen and measures repeated scrolls with the same gesture and populated overview. */
    @Test
    fun measureAmoledGroupDetailsOverviewScroll() {
        val app = instrumentation.targetContext
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) {
            "Use the non-debuggable benchmarkRelease app for frame timing."
        }
        check(BuildConfig.BUILD_TYPE == "benchmarkRelease")
        withPopulatedGroup { window, bounds ->
            repeat(WARMUP_PAIRS) { scrollPair(bounds) }
            measureScroll(window, bounds)
        }
    }

    /** Exercise both directions visually on the isolated debug build without reporting benchmark numbers. */
    @Test
    fun scrollPopulatedGroupInBothDirections() {
        withPopulatedGroup { _, bounds -> scrollPair(bounds) }
    }

    /** Runs the gesture against the visible overview bounds once the group title appears. */
    private fun withPopulatedGroup(exercise: (Window, Rect) -> Unit) {
        val app = instrumentation.targetContext
        check(ValueAnimator.areAnimatorsEnabled()) { "AMOLED contour motion requires system animations." }
        prepareEmptyApp(app.applicationContext as WhiteNoiseApplication)
        val (state, controller) = loadGroup()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var window: Window
            scenario.onActivity { activity ->
                window = activity.window
                activity.setContent {
                    WhiteNoiseTheme(darkTheme = true, amoled = true) {
                        Box(Modifier.fillMaxSize().exposePerformanceTestTags(enabled = true)) {
                            GroupDetailsScreen(state, controller, onBack = {}, onLeft = {})
                        }
                    }
                }
            }
            try {
                val bounds = checkNotNull(device.wait(Until.findObject(By.res(OVERVIEW)), UI_TIMEOUT_MS)).visibleBounds
                checkNotNull(device.wait(Until.findObject(By.res(GROUP_TITLE)), UI_TIMEOUT_MS))
                exercise(window, bounds)
            } finally {
                scenario.onActivity { controller.onCleared() }
            }
        }
    }

    /** Captures the steady interaction window and waits for a following drawn frame before reading the sample. */
    private fun measureScroll(
        window: Window,
        bounds: Rect,
    ) {
        val probe = GroupDetailsFrameProbe(window, instrumentation)
        val started = System.nanoTime()
        val ended =
            probe.use {
                repeat(MEASURED_PAIRS) { scrollPair(bounds) }
                instrumentation.uiAutomation.waitForIdle(ACCESSIBILITY_IDLE_MS, UI_TIMEOUT_MS)
                probe.flush()
            }
        val frames = probe.framesBetween(started, ended)
        assertTrue("frame callbacks dropped: ${probe.dropped.get()}", probe.dropped.get() == 0)
        assertTrue("expected at least $MIN_FRAMES scroll frames, got ${frames.size}", frames.size >= MIN_FRAMES)
        report(frames)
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
                    "revision=${AppRevision.SHORT_SHA} build=${BuildConfig.BUILD_TYPE} minified=false " +
                        "accounts=0 members=$MEMBERS pairs=$MEASURED_PAIRS " +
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

    /** Settles native bootstrap before the measured Activity runs and rejects a populated dev install. */
    private fun prepareEmptyApp(app: WhiteNoiseApplication) {
        val state = app.appState
        runBlocking { state.bootstrap() }
        check(state.phase == AppPhase.Onboarding && state.accountListLoaded && state.accounts.isEmpty()) {
            "Run this measurement on a disposable device with an empty install."
        }
    }

    /** Supplies the offline roster at the existing native reader boundary. */
    private fun loadGroup(): Pair<WhiteNoiseAppState, ConversationController> {
        val group =
            conversationTimelineTestGroup().copy(
                name = "Large group",
                description = "Synthetic group for measuring the overview and member preview.",
            )
        val baseRoster = conversationTimelineGroupRoster()
        val self = baseRoster.members.single()
        val members =
            listOf(self) +
                (1 until MEMBERS).map { index ->
                    self.copy(
                        memberIdHex = index.toString(16).padStart(PUBLIC_KEY_HEX_LENGTH, '0'),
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
        check(state.allowChatScreenshotsInChats) { "Group Details must allow the AMOLED morph to record its page." }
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
        check(controller.memberCount == MEMBERS)
        return state to controller
    }

    /** Drives both directions through the Android input dispatcher at the activity's real frame cadence. */
    private fun scrollPair(bounds: Rect) {
        val centerX = bounds.centerX()
        val centerY = bounds.centerY()
        val halfTravel = (bounds.height() * SWIPE_HALF_FRACTION).roundToInt()
        swipe(centerX, centerY + halfTravel, centerY - halfTravel)
        swipe(centerX, centerY - halfTravel, centerY + halfTravel)
    }

    /** Checks that the production overview's group title moved in the direction of the finger. */
    private fun swipe(
        x: Int,
        start: Int,
        end: Int,
    ) {
        val automation = instrumentation.uiAutomation
        val before = titleY()
        check(device.swipe(x, start, x, end, SWIPE_STEPS)) { "Android rejected the scroll gesture" }
        automation.waitForIdle(ACCESSIBILITY_IDLE_MS, UI_TIMEOUT_MS)
        val after = titleY()
        val moved = if (end < start) after < before else after > before
        assertTrue("Group Details title stayed at $before or moved in the wrong direction to $after", moved)
    }

    /** An offscreen title has scrolled above the viewport. The fixed top bar uses a separate selector. */
    private fun titleY(): Int = device.findObject(By.res(GROUP_TITLE))?.visibleBounds?.centerY() ?: Int.MIN_VALUE

    private companion object {
        const val OVERVIEW = "chat_info.list"
        const val GROUP_TITLE = "chat_info.name"
        const val MEMBERS = 200
        const val PUBLIC_KEY_HEX_LENGTH = 64
        const val SWIPE_HALF_FRACTION = 0.12f
        const val ACCESSIBILITY_IDLE_MS = 150L
        const val UI_TIMEOUT_MS = 5_000L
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
    private val instrumentation: Instrumentation,
) : AutoCloseable {
    private val thread = HandlerThread("details-frame-metrics").apply { start() }
    private val frames = ConcurrentLinkedQueue<Frame>()
    val dropped = AtomicInteger()
    private val endMarker = AtomicLong(Long.MAX_VALUE)
    private val drained = CountDownLatch(1)
    private val listener =
        Window.OnFrameMetricsAvailableListener { _, metrics, missedCallbacks ->
            dropped.addAndGet(missedCallbacks)
            val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            if (vsync >= endMarker.get()) drained.countDown()
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
            if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L && duration > 0L && deadline > 0L) {
                frames.add(Frame(vsync, duration, deadline))
            }
        }

    init {
        instrumentation.runOnMainSync {
            window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        }
    }

    /** Returns draws whose intended vsync falls within the measurement window. */
    fun framesBetween(
        started: Long,
        ended: Long,
    ): List<Frame> = frames.filter { it.vsyncNs in started..<ended }

    /** Waits for a post-measurement draw, retrying invalidations that may merge into an older traversal. */
    fun flush(): Long {
        val ended = System.nanoTime()
        endMarker.set(ended)
        val timeout = TimeUnit.SECONDS.toNanos(DRAIN_TIMEOUT_SECONDS)
        val retryInterval = TimeUnit.MILLISECONDS.toNanos(DRAIN_RETRY_MILLIS)
        while (drained.count > 0L) {
            val remaining = timeout - (System.nanoTime() - ended)
            check(remaining > 0L) { "No frame callback after the scroll ended" }
            window.decorView.postInvalidateOnAnimation()
            drained.await(minOf(retryInterval, remaining), TimeUnit.NANOSECONDS)
        }
        return ended
    }

    /** Detaches the listener and drains its callback thread. */
    override fun close() {
        instrumentation.runOnMainSync { window.removeOnFrameMetricsAvailableListener(listener) }
        thread.quitSafely()
        thread.join()
    }

    private companion object {
        const val DRAIN_TIMEOUT_SECONDS = 5L
        const val DRAIN_RETRY_MILLIS = 100L
    }

    data class Frame(
        val vsyncNs: Long,
        val durationNs: Long,
        val deadlineNs: Long,
    )
}
