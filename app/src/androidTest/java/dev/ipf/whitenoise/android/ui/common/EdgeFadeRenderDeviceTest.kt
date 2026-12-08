package dev.ipf.whitenoise.android.ui.common

import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Measures what the scroll edge fade costs the render thread and GPU on a real device.
 *
 * Each pass scrolls the same synthetic list by a fixed distance every frame, so every frame redraws, and records the
 * window's FrameMetrics. Passes differ only in the fade: none, the earlier full-viewport offscreen mask kept here as
 * [legacyVerticalEdgeFade], the production [verticalEdgeFade] masking strips, and the same with a backdrop scrim. The
 * fade's cost is a variant's median minus the no-fade median of the same scene. Variants run in the order given
 * (mirrored by default) so drift and heat land on every variant. `edge_fade_dark true` measures the dark theme.
 *
 * ```
 * adb shell am instrument -w -r -e class dev.ipf.whitenoise.android.ui.common.EdgeFadeRenderDeviceTest \
 *   -e edge_fade_variants none,legacy,strip,scrim,scrim,strip,legacy,none -e edge_fade_frames 600 RUNNER
 * ```
 */
@ManualDeviceFixture
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
@RequiresApi(Build.VERSION_CODES.S)
@RunWith(AndroidJUnit4::class)
class EdgeFadeRenderDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val variants =
        (arguments.getString("edge_fade_variants") ?: DEFAULT_VARIANTS)
            .split(',')
            .map { name -> EdgeFadeVariant.entries.single { it.argument == name.trim() } }
    private val measuredFrames = arguments.getString("edge_fade_frames")?.toInt() ?: DEFAULT_FRAMES
    private val darkTheme = arguments.getString("edge_fade_dark")?.toBoolean() ?: false

    @Test
    fun chatListScroll() = measure(Scene.ChatList)

    @Test
    fun transcriptScroll() = measure(Scene.Transcript)

    private fun measure(scene: Scene) {
        val results = variants.map { variant -> variant to runPass(scene, variant) }
        report(scene, results)
    }

    private fun runPass(
        scene: Scene,
        variant: EdgeFadeVariant,
    ): List<FrameSample> {
        val scrolling = AtomicInteger(0)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var window: Window
            scenario.onActivity { activity ->
                window = activity.window
                activity.setContent {
                    WhiteNoiseTheme(darkTheme = darkTheme) {
                        BenchScene(scene, variant) { scrolling.get() == 1 }
                    }
                }
            }
            scrolling.set(1)
            SystemClock.sleep(WARMUP_MS)
            val probe = FrameProbe(window, instrumentation)
            val started = System.nanoTime()
            probe.use {
                SystemClock.sleep(measuredFrames * FRAME_BUDGET_MS)
                it.flush()
            }
            scrolling.set(0)
            val frames = probe.framesAfter(started)
            assertTrue("frame callbacks dropped: ${probe.dropped.get()}", probe.dropped.get() == 0)
            assertTrue("expected at least $MIN_FRAMES frames, got ${frames.size}", frames.size >= MIN_FRAMES)
            return frames
        }
    }

    private fun report(
        scene: Scene,
        results: List<Pair<EdgeFadeVariant, List<FrameSample>>>,
    ) {
        val byVariant = results.groupBy({ it.first }, { it.second }).mapValues { (_, runs) -> runs.flatten() }
        val baseline = byVariant[EdgeFadeVariant.None]
        val lines =
            byVariant.map { (variant, frames) ->
                val stats = FrameStats.of(frames)
                val overhead = baseline?.let { stats.minus(FrameStats.of(it)) }
                "scene=${scene.name} dark=$darkTheme variant=${variant.argument} frames=${frames.size} $stats" +
                    (overhead?.let { " overhead[$it]" } ?: "")
            }
        lines.forEach { Log.i(TAG, it) }
        val summary = Bundle()
        lines.forEachIndexed { index, line -> summary.putString("edge_fade_${scene.name}_$index", line) }
        instrumentation.sendStatus(0, summary)
        // One bundle per pass keeps each binder transaction small at any refresh rate or frame count.
        results.forEachIndexed { index, (variant, frames) ->
            val samples = frames.joinToString(",") { "${it.draw}:${it.sync}:${it.issue}:${it.gpu}:${it.total}" }
            val key = "edge_fade_${scene.name}_pass_${index}_${variant.argument}"
            instrumentation.sendStatus(0, Bundle().apply { putString(key, samples) })
        }
    }

    /** The chat list fades 28dp at both edges; the transcript fades its whole composer overlap at the bottom. */
    private enum class Scene(
        val bottomFade: Dp,
        val maxBandFraction: Float,
    ) {
        ChatList(28.dp, MAX_VIEWPORT_FADE_FRACTION),
        Transcript(96.dp, 1f),
    }

    @Composable
    private fun BenchScene(
        scene: Scene,
        variant: EdgeFadeVariant,
        scrolling: () -> Boolean,
    ) {
        val listState = rememberLazyListState()
        val reversed = scene == Scene.Transcript
        LaunchedEffect(listState) {
            while (true) {
                withFrameNanos { }
                if (scrolling()) listState.dispatchRawDelta(SCROLL_PX_PER_FRAME)
            }
        }
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            LazyColumn(
                state = listState,
                reverseLayout = reversed,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(top = 64.dp)
                        .clipToBounds()
                        .then(variant.modifier(scene, listState)),
            ) {
                items(ROWS) { index -> if (reversed) BubbleRow(index) else ChatRow(index) }
            }
            if (reversed) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(12.dp)
                        .fillMaxWidth()
                        .height(56.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.92f),
                            RoundedCornerShape(28.dp),
                        ),
                )
            }
        }
    }

    private enum class EdgeFadeVariant(
        val argument: String,
    ) {
        None("none") {
            @Composable
            override fun modifier(
                scene: Scene,
                state: LazyListState,
            ): Modifier = Modifier
        },
        Legacy("legacy") {
            @Composable
            override fun modifier(
                scene: Scene,
                state: LazyListState,
            ): Modifier =
                Modifier.legacyVerticalEdgeFade(
                    topFade = { FADE },
                    bottomFade = { scene.bottomFade },
                    maxBandFraction = scene.maxBandFraction,
                )
        },
        Strip("strip") {
            @Composable
            override fun modifier(
                scene: Scene,
                state: LazyListState,
            ): Modifier =
                Modifier.verticalEdgeFade(
                    topFade = { FADE },
                    bottomFade = { scene.bottomFade },
                    maxBandFraction = scene.maxBandFraction,
                )
        },
        Scrim("scrim") {
            @Composable
            override fun modifier(
                scene: Scene,
                state: LazyListState,
            ): Modifier =
                Modifier.verticalEdgeFade(
                    topFade = { FADE },
                    bottomFade = { scene.bottomFade },
                    maxBandFraction = scene.maxBandFraction,
                    backdrop = rememberThemeBackdrop(),
                )
        }, ;

        @Composable
        abstract fun modifier(
            scene: Scene,
            state: LazyListState,
        ): Modifier
    }

    private companion object {
        const val TAG = "EdgeFadeBench"
        const val DEFAULT_VARIANTS = "none,legacy,strip,scrim,scrim,strip,legacy,none"
        const val DEFAULT_FRAMES = 600
        const val MIN_FRAMES = 100
        const val WARMUP_MS = 1_500L
        const val FRAME_BUDGET_MS = 17L
        const val SCROLL_PX_PER_FRAME = 9f
        const val ROWS = 100_000
        val FADE = 28.dp
    }
}

/** A chat-list row: avatar, title, two-line preview and a timestamp. */
@Composable
private fun ChatRow(index: Int) {
    Row(
        Modifier.fillMaxWidth().height(76.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp).background(AVATAR_COLORS[index % AVATAR_COLORS.size], CircleShape))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Conversation $index", style = MaterialTheme.typography.titleMedium, maxLines = 1)
            Text(
                PREVIEWS[index % PREVIEWS.size],
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text("12:${(index % 60).toString().padStart(2, '0')}", style = MaterialTheme.typography.labelSmall)
    }
}

/** A transcript row: a rounded bubble of wrapped text, alternating sides. */
@Composable
private fun BubbleRow(index: Int) {
    val own = index % 3 == 0
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        horizontalArrangement = if (own) Arrangement.End else Arrangement.Start,
    ) {
        val colors = MaterialTheme.colorScheme
        Text(
            PREVIEWS[index % PREVIEWS.size],
            style = MaterialTheme.typography.bodyLarge,
            modifier =
                Modifier
                    .widthIn(max = 280.dp)
                    .background(
                        if (own) colors.primaryContainer else colors.surfaceVariant,
                        RoundedCornerShape(18.dp),
                    ).padding(horizontal = 14.dp, vertical = 9.dp),
        )
    }
}

private val AVATAR_COLORS = listOf(Color(0xFF7E57C2), Color(0xFF26A69A), Color(0xFFEF5350), Color(0xFF42A5F5))
private val PREVIEWS =
    listOf(
        "See you at the meetup tomorrow.",
        "I pushed the draft, can you take a look before lunch? The second half still needs work.",
        "Sounds good",
        "Here is the long version: the relay was down for a few minutes, so some messages arrived late " +
            "and out of order, but everything caught up once it reconnected.",
        "😂😂",
        "Photos from the weekend are in the shared album.",
    )

/** Render-side costs of one drawn frame, in nanoseconds. */
internal class FrameSample(
    val vsync: Long,
    val draw: Long,
    val sync: Long,
    val issue: Long,
    val gpu: Long,
    val total: Long,
)

/** Medians and means of the render-side phases across a set of frames. */
internal class FrameStats(
    private val values: Map<String, Pair<Double, Double>>,
) {
    fun minus(other: FrameStats): FrameStats =
        FrameStats(
            values.mapValues { (key, value) ->
                val base = other.values.getValue(key)
                (value.first - base.first) to (value.second - base.second)
            },
        )

    override fun toString(): String =
        values.entries.joinToString(" ") { (key, value) ->
            "${key}_p50_us=%.1f ${key}_mean_us=%.1f".format(value.first / 1_000.0, value.second / 1_000.0)
        }

    companion object {
        fun of(frames: List<FrameSample>): FrameStats {
            fun stat(select: (FrameSample) -> Long): Pair<Double, Double> {
                val sorted = frames.map(select).sorted()
                return sorted[sorted.size / 2].toDouble() to sorted.average()
            }
            return FrameStats(
                linkedMapOf(
                    "draw" to stat { it.draw },
                    "sync" to stat { it.sync },
                    "issue" to stat { it.issue },
                    "gpu" to stat { it.gpu },
                    "render" to stat { it.sync + it.issue },
                    "total" to stat { it.total },
                ),
            )
        }
    }
}

/** Collects FrameMetrics on a background handler until closed. */
@RequiresApi(Build.VERSION_CODES.S)
internal class FrameProbe(
    private val window: Window,
    private val instrumentation: Instrumentation,
) : AutoCloseable {
    private val thread = HandlerThread("edge-fade-frame-metrics").apply { start() }
    private val frames = ConcurrentLinkedQueue<FrameSample>()
    val dropped = AtomicInteger()
    private val endMarker = AtomicLong(Long.MAX_VALUE)
    private val drained = CountDownLatch(1)
    private val listener =
        Window.OnFrameMetricsAvailableListener { _, metrics, missed ->
            dropped.addAndGet(missed)
            val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            if (vsync >= endMarker.get()) drained.countDown()
            if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                frames.add(
                    FrameSample(
                        vsync = vsync,
                        draw = metrics.getMetric(FrameMetrics.DRAW_DURATION),
                        sync = metrics.getMetric(FrameMetrics.SYNC_DURATION),
                        issue = metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
                        gpu = metrics.getMetric(FrameMetrics.GPU_DURATION),
                        total = metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                    ),
                )
            }
        }

    init {
        instrumentation.runOnMainSync { window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }
    }

    /** Waits until a frame that started after this call has been reported. */
    fun flush() {
        endMarker.set(System.nanoTime())
        instrumentation.runOnMainSync { window.decorView.invalidate() }
        drained.await(2, TimeUnit.SECONDS)
    }

    fun framesAfter(startNs: Long): List<FrameSample> = frames.filter { it.vsync in startNs until endMarker.get() }

    override fun close() {
        instrumentation.runOnMainSync { window.removeOnFrameMetricsAvailableListener(listener) }
        thread.quitSafely()
    }
}
