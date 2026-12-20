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
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionEmojiFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.TimelinePublishMode
import dev.ipf.whitenoise.android.state.reservesTranscriptSenderAvatarSlot
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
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
    private lateinit var activity: ComponentActivity

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val messageCount = arguments.getString("update_cost_messages")?.toInt() ?: DEFAULT_MESSAGES
    private val arrivals = arguments.getString("update_cost_arrivals")?.toInt() ?: DEFAULT_ARRIVALS
    private val swipes = arguments.getString("update_cost_swipes")?.toInt() ?: DEFAULT_SWIPES

    // "true" samples the main thread and times composable bodies; "sampler" samples only, without the tracer's own
    // per-body cost skewing the stacks.
    private val profileMode = arguments.getString("update_cost_profile")
    private val profile = profileMode == "true" || profileMode == "sampler"

    /**
     * Runs [block] under the opt-in profilers and reports what they saw for [case]. The composition tracer is removed
     * on the main thread, so no body still being traced writes its tables while they are summarised.
     */
    private fun <T> profiled(
        case: String,
        block: () -> T,
    ): T {
        if (!profile) return block()
        return sampled(case, block)
    }

    /** Samples the main thread, and with "true" also times composable bodies. */
    private fun <T> sampled(
        case: String,
        block: () -> T,
    ): T {
        val sampler = MainThreadSampler()
        val compositions = if (profileMode == "true") CompositionProfile() else null
        val result =
            try {
                block()
            } finally {
                compositions?.let { profile -> instrumentation.runOnMainSync { profile.close() } }
                sampler.close()
            }
        sampler.summary().forEachIndexed { index, line -> report("${case}_profile$index", line) }
        compositions?.summary()?.forEachIndexed { index, line -> report("${case}_compose$index", line) }
        return result
    }

    /** Each arrival costs the main thread the CPU it adds over an idle window of the same length. */
    @Test
    fun arrivalCost() = measureArrivals(arrivals, "arrival")

    /** Leave time for a cold launch when recording the same arrivals in a bounded device session. */
    @Test
    fun arrivalMotionSample() = measureArrivals(8, "arrival_motion")

    /** The production conversation decodes and replaces only the changed agent row. */
    @Test
    fun agentStatusDecodeCost() {
        for (size in listOf(50, 200)) {
            withConversation(size) { fixture, _ ->
                val turn = fixture.records[size - 3].agentItem("turn", AgentItemStateFfi.RUNNING)
                val approval = fixture.records[size - 2].agentItem("approval", AgentItemStateFfi.WAITING)
                val decodes = ConcurrentLinkedQueue<String>()
                val fixtures = setOf(turn.messageIdHex, approval.messageIdHex)
                val previous = AgentItemReader.onDecodeForTest
                AgentItemReader.onDecodeForTest = { id -> if (id in fixtures) decodes.add(id) }
                try {
                    val seeded = fixture.records.dropLast(3) + listOf(turn, approval, fixture.records.last())
                    fixture.subscription.emit(TimelinePageFfi(seeded, false, false))
                    awaitDecode { decodes.containsAll(listOf(turn.messageIdHex, approval.messageIdHex)) }
                    instrumentation.waitForIdleSync()
                    decodes.clear()

                    val arrival = plainReply(fixture, 0, "Ordinary arrival")
                    val arrived = (seeded + arrival).takeLast(size)
                    fixture.subscription.emit(TimelinePageFfi(arrived, false, false))
                    awaitDecode {
                        val published = fixture.controller.timeline.lastOrNull()
                        published?.record?.messageIdHex == arrival.messageIdHex
                    }
                    SystemClock.sleep(SETTLE_MS)
                    instrumentation.waitForIdleSync()
                    val ordinaryCalls = decodes.size
                    assertEquals("ordinary arrival in a $size-row window", 0, ordinaryCalls)

                    val done = turn.agentItem?.copy(version = 2uL, state = AgentItemStateFfi.DONE)
                    val settled = turn.copy(agentItem = done)
                    val changed = arrived.map { if (it.messageIdHex == settled.messageIdHex) settled else it }
                    fixture.subscription.emit(TimelinePageFfi(changed, false, false))
                    awaitDecode { decodes.contains(turn.messageIdHex) }
                    instrumentation.waitForIdleSync()
                    assertEquals("changed item in a $size-row window", listOf(turn.messageIdHex), decodes.toList())
                    var publishMode: TimelinePublishMode? = null
                    instrumentation.runOnMainSync { publishMode = fixture.controller.lastTimelinePublishMode }
                    assertEquals(
                        "publication in a $size-row window",
                        TimelinePublishMode.ROWS_REPLACED_IN_PLACE,
                        publishMode,
                    )
                    report(
                        "agent_decode_$size",
                        "rows=$size ordinary=$ordinaryCalls changed=${decodes.size} mode=$publishMode",
                    )
                } finally {
                    AgentItemReader.onDecodeForTest = previous
                }
            }
        }
    }

    /** Creates a projected item so the production decoder and status surfaces run in this fixture. */
    private fun TimelineMessageRecordFfi.agentItem(
        type: String,
        state: AgentItemStateFfi,
    ): TimelineMessageRecordFfi =
        copy(
            kind = AgentItemReader.ITEM_KIND,
            agentItem =
                AgentItemFfi(
                    version = 1uL,
                    state = state,
                    title = type,
                    harness = "codex",
                    itemId = type,
                    seq = 1uL,
                    itemType = type,
                    fieldsJson = """{"type":"$type","body":{}}""",
                    session = "session-1",
                    turn = "turn-1",
                    startedByMessageIdHex = null,
                    settles = emptyList(),
                    alerts = false,
                ),
        )

    /** Waits for the fixture's live update to reach the transcript and its consumers. */
    private fun awaitDecode(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(POLL_MS)
        assertTrue("agent decode or timeline publication did not finish", condition())
    }

    /** Record a reacted tail, a plain reply and a second reply interrupting the first handoff. */
    @Test
    fun reactedTailAvatarMotionSample() =
        withConversation { fixture, scenario ->
            check(fixture.controller.reservesTranscriptSenderAvatarSlot(fixture.appState, mine = false))
            val reacted = plainReply(fixture, 0, "Which trail should we take?")
            val summary =
                TimelineReactionSummaryFfi(
                    byEmoji = listOf(TimelineReactionEmojiFfi("👍", 1u, listOf(reacted.sender))),
                    userReactions = emptyList(),
                )
            val messages =
                listOf(
                    reacted.copy(reactions = summary),
                    plainReply(fixture, 1, "Let's take the north trail."),
                    plainReply(fixture, 2, "Meet at the bridge."),
                )
            scenario.traceMotionFrames("tail_avatar") { mark ->
                messages.forEachIndexed { index, record ->
                    mark("append_$index")
                    val page = fixture.records + messages.take(index + 1)
                    fixture.subscription.emit(
                        TimelinePageFfi(messages = page, hasMoreBefore = false, hasMoreAfter = false),
                    )
                    awaitTimelineSize(fixture, page.size)
                    val latest = fixture.controller.timeline.last()
                    check(latest.record.messageIdHex == record.messageIdHex)
                    SystemClock.sleep(if (index == 1) INTERRUPT_MS else WINDOW_MS)
                    if (index == 0) check(!fixture.controller.reactions[record.messageIdHex].isNullOrEmpty())
                }
                mark("settled")
            }
        }

    /** Keep both replies in the original sender's run with distinct presentation IDs and rendered text. */
    private fun plainReply(
        fixture: InstrumentedConversationFixture,
        offset: Int,
        text: String,
    ): TimelineMessageRecordFfi {
        val index = fixture.records.size + offset
        val id = fixture.messageIdFor(index)
        return instrumentedTimelineRecord(index, fixture.idOffset, text, null, tokens(text), id)
    }

    /** Keep the recording sample and the longer benchmark on the same arrival path. */
    private fun measureArrivals(
        count: Int,
        case: String,
    ) = withConversation { fixture, _ ->
        var published = emptyList<TimelineMessageRecordFfi>()
        val idle = mutableListOf<Long>()
        val busy = mutableListOf<Pair<Long, Long>>()
        profiled(case) {
            repeat(count) { arrival ->
                SystemClock.sleep(SETTLE_MS)
                idle += mainCpuOver { SystemClock.sleep(WINDOW_MS) }
                val index = fixture.records.size + arrival
                val text = richText(index)
                val id = fixture.messageIdFor(index)
                val record = instrumentedTimelineRecord(index, fixture.idOffset, text, null, tokens(text), id)
                published = published + record
                var started = 0L
                val cpu =
                    mainCpuOver {
                        started = SystemClock.uptimeMillis()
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
                busy += cpu to (SystemClock.uptimeMillis() - started).coerceAtLeast(WINDOW_MS)
            }
        }
        val idleMedian = idle.median()
        // A slow arrival can overrun the window, so the idle baseline scales to the time each one took.
        val added = busy.map { (cpu, elapsed) -> cpu - idleMedian * elapsed / WINDOW_MS }
        report(
            case,
            "messages=$messageCount arrivals=$count window_ms=$WINDOW_MS " +
                "added_main_cpu_ms_median=${added.median().ms()} p25=${added.percentile(25).ms()} " +
                "p75=${added.percentile(75).ms()} min=${added.min().ms()} idle_ms_median=${idleMedian.ms()} " +
                "samples=${added.joinToString(",") { it.ms() }}",
        )
    }

    /** Identical swipes through the transcript; main-thread CPU per rendered frame and frame timing. */
    @Test
    fun scrollCost() =
        withConversation { fixture, _ ->
            val bounds = transcriptWindowBounds()
            val idle = mainCpuOver { SystemClock.sleep(WINDOW_MS) }
            val probe = FrameProbe(activity.window)
            val frames: List<FrameSample>
            var cpu = 0L
            var started = 0L
            var ended = 0L
            probe.use {
                // Profiler setup and teardown stay outside the CPU interval, which the frame window matches.
                profiled("scroll") {
                    val before = mainCpuNanos()
                    started = System.nanoTime()
                    repeat(swipes) { swipe ->
                        // Down drags reveal older rows; the same number back up returns toward the tail.
                        val towardOlder = swipe < swipes / 2
                        swipeOnce(bounds, towardOlder)
                        SystemClock.sleep(SWIPE_SETTLE_MS)
                    }
                    ended = System.nanoTime()
                    cpu = mainCpuNanos() - before
                }
                // Late callbacks still arrive here; only frames that began inside the CPU interval count.
                SystemClock.sleep(FRAME_FLUSH_MS)
                frames = it.drain().filter { frame -> frame.vsyncNanos in started..ended }
            }
            assertTrue("expected rendered frames, got ${frames.size}", frames.size >= MIN_FRAMES)
            val idleShare = idle * ((ended - started) / 1_000_000) / WINDOW_MS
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

    /** Mount the production conversation on the Android frame clock and expose its window for optional tracing. */
    private fun withConversation(
        size: Int = messageCount,
        test: (InstrumentedConversationFixture, ActivityScenario<ComponentActivity>) -> Unit,
    ) {
        val fixture =
            instrumentedConversationFixture(
                voiceIndices = emptySet(),
                idOffset = ID_OFFSET,
                messageCount = size,
                textFor = ::richText,
                tokensFor = ::tokens,
                messageIdFor = ::hashedMessageId,
            )
        try {
            fixture.awaitLoaded()
            // A plain activity keeps Compose on the real frame clock; a compose test rule's clock stops between its
            // own calls, so nothing would recompose or draw while the test thread sleeps or swipes.
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity {
                    activity = it
                    it.setContent {
                        WhiteNoiseTheme {
                            ConversationScreen(
                                appState = fixture.appState,
                                chat = fixture.chat,
                                controller = fixture.controller,
                                onBack = {},
                            )
                        }
                    }
                }
                SystemClock.sleep(WARMUP_MS)
                test(fixture, scenario)
            }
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

    /** A vertical band through the middle of the window, clear of the top bar and the composer. */
    private fun transcriptWindowBounds(): IntArray {
        val size = IntArray(2)
        instrumentation.runOnMainSync {
            size[0] = activity.window.decorView.width
            size[1] = activity.window.decorView.height
        }
        return intArrayOf(size[0] / 2, (size[1] * SWIPE_TOP).toInt(), (size[1] * SWIPE_BOTTOM).toInt())
    }

    /** One real-time finger drag across most of the transcript in window coordinates, released fast enough to fling. */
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
        // Dispatched into the window's own view tree: system-level injection does not reach the test user's window.
        instrumentation.runOnMainSync {
            activity.window.decorView.dispatchTouchEvent(event)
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
        // Preserve streaming for profiler dumps. A summary belongs to the single test's result.
        val result = Bundle().apply { putString("update_cost_$case", line) }
        if (profile) instrumentation.sendStatus(0, result) else instrumentation.addResults(result)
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
                val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
                samples += FrameSample(ui, metrics.getMetric(FrameMetrics.TOTAL_DURATION), vsync)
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
        val vsyncNanos: Long,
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
            "A longer paragraph that wraps across several lines in the bubble, " +
                "with [a link](https://example.org/$index)" +
                " and some *emphasis* and **strong** words, so inline styles and link spans are part of every layout."
        else -> "👍 nice one $index"
    }

/** Event ids are hashes, so two ids differ within their first characters, as they do in a real conversation. */
private fun hashedMessageId(index: Int): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest("update-cost:$index".toByteArray())
        .joinToString("") { "%02x".format(it) }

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
private const val WARMUP_MS = 3_000L
private const val SETTLE_MS = 300L
private const val WINDOW_MS = 700L
private const val INTERRUPT_MS = 80L
private const val POLL_MS = 2L
private const val SWIPE_MS = 240L
private const val SWIPE_STEP_MS = 8L
private const val SWIPE_SETTLE_MS = 900L
private const val SWIPE_TOP = 0.3f
private const val SWIPE_BOTTOM = 0.7f
private const val FRAME_FLUSH_MS = 300L
private const val MIN_FRAMES = 30
private const val JANK_NANOS = 16_666_667L
