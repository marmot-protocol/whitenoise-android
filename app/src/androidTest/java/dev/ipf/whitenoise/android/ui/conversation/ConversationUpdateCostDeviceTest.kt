package dev.ipf.whitenoise.android.ui.conversation

import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Measures what the production conversation costs the main thread when a message arrives and while the transcript
 * scrolls, on a real device.
 *
 * Both cases mount the real [ConversationScreen] over the real controller, fed a deterministic window of
 * `update_cost_messages` rich Markdown messages parsed by the real core. The arrival case publishes one new message
 * at a time while the reader is at the tail, and charges each arrival the main-thread CPU it adds over an equal idle
 * window. The scroll case injects identical finger swipes through the transcript and reports main-thread CPU per
 * rendered frame together with the window's FrameMetrics. Run sizes interleaved (for example 50, 200, 200, 50) so
 * drift and heat land on both.
 *
 * ```
 * adb shell am instrument -w -r -e class dev.ipf.whitenoise.android.ui.conversation.ConversationUpdateCostDeviceTest \
 *   -e update_cost_messages 200 -e update_cost_arrivals 20 RUNNER
 * ```
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationUpdateCostDeviceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val messageCount = arguments.getString("update_cost_messages")?.toInt() ?: DEFAULT_MESSAGES
    private val arrivals = arguments.getString("update_cost_arrivals")?.toInt() ?: DEFAULT_ARRIVALS
    private val swipes = arguments.getString("update_cost_swipes")?.toInt() ?: DEFAULT_SWIPES

    /** Each arrival costs the main thread the CPU it adds over an idle window of the same length. */
    @Test
    fun arrivalCost() =
        withConversation { fixture ->
            var published = emptyList<TimelineMessageRecordFfi>()
            val idle = mutableListOf<Long>()
            val busy = mutableListOf<Long>()
            repeat(arrivals) { arrival ->
                SystemClock.sleep(SETTLE_MS)
                idle += mainCpuOver { SystemClock.sleep(WINDOW_MS) }
                val index = fixture.records.size + arrival
                val text = richText(index)
                val record = instrumentedTimelineRecord(index, fixture.idOffset, text, null, tokens(text))
                published = published + record
                busy +=
                    mainCpuOver {
                        val started = SystemClock.uptimeMillis()
                        fixture.subscription.emit(
                            TimelinePageFfi(
                                messages = fixture.records + published,
                                hasMoreBefore = false,
                                hasMoreAfter = false,
                            ),
                        )
                        awaitTimelineSize(fixture, fixture.records.size + published.size)
                        SystemClock.sleep((started + WINDOW_MS - SystemClock.uptimeMillis()).coerceAtLeast(0))
                    }
            }
            val idleMedian = idle.median()
            val added = busy.map { it - idleMedian }
            report(
                "arrival",
                "messages=$messageCount arrivals=$arrivals window_ms=$WINDOW_MS " +
                    "added_main_cpu_ms_median=${added.median().ms()} p25=${added.percentile(25).ms()} " +
                    "p75=${added.percentile(75).ms()} min=${added.min().ms()} idle_ms_median=${idleMedian.ms()} " +
                    "samples=${added.joinToString(",") { it.ms() }}",
            )
        }

    /** Identical swipes through the transcript; main-thread CPU per rendered frame and frame timing. */
    @Test
    fun scrollCost() =
        withConversation { fixture ->
            val bounds = transcriptScreenBounds()
            val idle = mainCpuOver { SystemClock.sleep(WINDOW_MS) }
            val probe = FrameProbe(composeRule.activity.window)
            val frames: List<FrameSample>
            val cpu: Long
            val started = SystemClock.uptimeMillis()
            probe.use {
                cpu =
                    mainCpuOver {
                        repeat(swipes) { swipe ->
                            // Down drags reveal older rows; the same number back up returns toward the tail.
                            val towardOlder = swipe < swipes / 2
                            swipeOnce(bounds, towardOlder)
                            SystemClock.sleep(SWIPE_SETTLE_MS)
                        }
                    }
                SystemClock.sleep(FRAME_FLUSH_MS)
                frames = it.drain()
            }
            val elapsed = SystemClock.uptimeMillis() - started
            assertTrue("expected rendered frames, got ${frames.size}", frames.size >= MIN_FRAMES)
            val idleShare = idle * (elapsed - FRAME_FLUSH_MS) / WINDOW_MS
            val ui = frames.map(FrameSample::uiNanos)
            val total = frames.map(FrameSample::totalNanos)
            report(
                "scroll",
                "messages=$messageCount swipes=$swipes frames=${frames.size} " +
                    "main_cpu_per_frame_ms=${((cpu - idleShare) / frames.size).ms()} " +
                    "ui_ms_median=${ui.median().ms()} ui_ms_p90=${ui.percentile(90).ms()} " +
                    "total_ms_median=${total.median().ms()} total_ms_p90=${total.percentile(90).ms()} " +
                    "jank_over_16ms=${frames.count { it.totalNanos > JANK_NANOS }} timeline=${fixture.records.size}",
            )
        }

    private fun withConversation(block: (InstrumentedConversationFixture) -> Unit) {
        val fixture =
            instrumentedConversationFixture(
                voiceIndices = emptySet(),
                idOffset = ID_OFFSET,
                messageCount = messageCount,
                textFor = ::richText,
                tokensFor = ::tokens,
            )
        try {
            fixture.awaitLoaded()
            composeRule.setContent {
                WhiteNoiseTheme {
                    ConversationScreen(
                        appState = fixture.appState,
                        chat = fixture.chat,
                        controller = fixture.controller,
                        onBack = {},
                    )
                }
            }
            composeRule.waitForIdle()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) {
                composeRule
                    .onAllNodes(hasTestTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            SystemClock.sleep(WARMUP_MS)
            block(fixture)
        } finally {
            fixture.controller.onCleared()
            parser?.close()
            parser = null
            parserRoot?.deleteRecursively()
        }
    }

    private fun awaitTimelineSize(
        fixture: InstrumentedConversationFixture,
        size: Int,
    ) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (fixture.controller.timeline.size != size && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(POLL_MS)
        }
        check(fixture.controller.timeline.size == size) { "arrival never reached the controller" }
    }

    /** Main-thread CPU spent while [block] runs on the test thread. */
    private fun mainCpuOver(block: () -> Unit): Long {
        val before = mainCpuNanos()
        block()
        return mainCpuNanos() - before
    }

    private fun mainCpuNanos(): Long {
        var nanos = 0L
        instrumentation.runOnMainSync { nanos = Debug.threadCpuTimeNanos() }
        return nanos
    }

    private fun transcriptScreenBounds(): IntArray {
        val node =
            composeRule
                .onAllNodes(hasTestTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE))
                .fetchSemanticsNodes()
                .single()
        val origin = IntArray(2)
        instrumentation.runOnMainSync { composeRule.activity.window.decorView.getLocationOnScreen(origin) }
        val box = node.boundsInWindow
        return intArrayOf(
            origin[0] + box.center.x.toInt(),
            origin[1] + (box.top + box.height * SWIPE_EDGE).toInt(),
            origin[1] + (box.bottom - box.height * SWIPE_EDGE).toInt(),
        )
    }

    /** One real-time finger drag across most of the transcript, released at speed so it flings. */
    private fun swipeOnce(
        bounds: IntArray,
        towardOlder: Boolean,
    ) {
        val (x, top, bottom) = bounds.toList()
        val fromY = if (towardOlder) top else bottom
        val toY = if (towardOlder) bottom else top
        val down = SystemClock.uptimeMillis()
        inject(down, down, MotionEvent.ACTION_DOWN, x, fromY)
        val steps = SWIPE_MS / SWIPE_STEP_MS
        for (step in 1..steps) {
            val y = (fromY + (toY - fromY) * step / steps).toInt()
            val due = down + step * SWIPE_STEP_MS
            SystemClock.sleep((due - SystemClock.uptimeMillis()).coerceAtLeast(0))
            inject(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y)
        }
        inject(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, toY)
    }

    private fun inject(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Int,
        y: Int,
    ) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x.toFloat(), y.toFloat(), 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "touch injection refused" }
        } finally {
            event.recycle()
        }
    }

    private var parserRoot: File? = null
    private var parser: Marmot? = null

    /** The core's own Markdown document for [text], as projected records carry it. */
    private fun tokens(text: String): MarkdownDocumentFfi {
        val marmot =
            parser ?: run {
                val context = instrumentation.targetContext
                MarmotAndroid.initialize(context)
                val root = File(context.cacheDir, "update-cost-${UUID.randomUUID()}").apply { mkdirs() }
                parserRoot = root
                Marmot(root.absolutePath, emptyList(), marmotDeploymentWhiteNoise()).also { parser = it }
            }
        return marmot.parseMarkdown(text)
    }

    private fun report(
        case: String,
        line: String,
    ) {
        Log.i(TAG, "$case $line")
        instrumentation.sendStatus(0, Bundle().apply { putString("update_cost_$case", line) })
    }

    /** Collects FrameMetrics for every frame the window renders while open. */
    private class FrameProbe(
        private val window: Window,
    ) : AutoCloseable {
        private val thread = HandlerThread("update-cost-frames").apply { start() }
        private val samples = ConcurrentLinkedQueue<FrameSample>()
        private val listener =
            Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                val ui =
                    metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION) +
                        metrics.getMetric(FrameMetrics.ANIMATION_DURATION) +
                        metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION) +
                        metrics.getMetric(FrameMetrics.DRAW_DURATION)
                samples += FrameSample(ui, metrics.getMetric(FrameMetrics.TOTAL_DURATION))
            }

        init {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
            }
        }

        fun drain(): List<FrameSample> = samples.toList()

        override fun close() {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                window.removeOnFrameMetricsAvailableListener(listener)
            }
            thread.quitSafely()
        }
    }

    private data class FrameSample(
        val uiNanos: Long,
        val totalNanos: Long,
    )
}

/** A repeating mix of the Markdown people send: short replies, lists, links, quotes, code and long paragraphs. */
private fun richText(index: Int): String =
    when (index % RICH_SHAPES) {
        0 -> "Sounds good, see you at 6 ($index)"
        1 ->
            "Here is the **plan** for tomorrow ($index):\n\n- pick up the _keys_\n" +
                "- check https://example.com/schedule/$index\n- call back after lunch"
        2 -> "> the earlier reply about the config\n\nAgreed, `config.toml` needs the new key before $index ships."
        3 -> "```\nfn main() {\n    let message = $index;\n    println!(\"{message}\");\n}\n```"
        4 ->
            "A longer paragraph that wraps across several lines in the bubble, with [a link](https://example.org/$index)" +
                " and some *emphasis* and **strong** words, so inline styles and link spans are part of every layout."
        else -> "👍 nice one $index"
    }

private fun List<Long>.median(): Long = percentile(50)

private fun List<Long>.percentile(percent: Int): Long {
    val sorted = sorted()
    return sorted[((sorted.size - 1) * percent / 100).coerceIn(0, sorted.size - 1)]
}

private fun Long.ms(): String = "%.3f".format(this / 1_000_000.0)

private const val TAG = "UpdateCost"
private const val ID_OFFSET = 9_000
private const val DEFAULT_MESSAGES = 200
private const val DEFAULT_ARRIVALS = 20
private const val DEFAULT_SWIPES = 12
private const val RICH_SHAPES = 6
private const val TIMEOUT_MS = 10_000L
private const val WARMUP_MS = 1_500L
private const val SETTLE_MS = 300L
private const val WINDOW_MS = 700L
private const val POLL_MS = 2L
private const val SWIPE_MS = 240L
private const val SWIPE_STEP_MS = 8L
private const val SWIPE_SETTLE_MS = 900L
private const val SWIPE_EDGE = 0.2f
private const val FRAME_FLUSH_MS = 300L
private const val MIN_FRAMES = 30
private const val JANK_NANOS = 16_666_667L
