@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptBody
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerAttachmentId
import dev.ipf.whitenoise.android.ui.conversation.media.LocalMediaViewerTravelProgress
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerMotion
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerThumbnailHost
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerThumbnailRegistry
import dev.ipf.whitenoise.android.ui.conversation.media.mediaViewerThumbnail
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMediaTileShape
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Clockless real-device verification of Wave 4 media viewer and conversation animations on AMOLED:
 * thumbnail-to-fullscreen travel with synchronized backdrop/chrome opacity, PlaybackStrip play/pause
 * morph, and AudioTranscriptBody reveal/collapse.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ConversationMediaMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Exercises media viewer travel, playback strip morph, and audio transcript expand/collapse. */
    @Test
    fun mediaViewerAndConversationControlsAnimateSmoothlyOnDevice() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val trace = MediaDialogTrace()
        try {
            mountShowcase(trace)
            repeat(2) { pass ->
                val thumb = checkNotNull(device.wait(Until.findObject(By.desc("Tap photo")), TIMEOUT_MS))
                SystemClock.sleep(HOLD_MS)
                trace.mark("open$pass")
                thumb.click()
                val closeViewer = checkNotNull(device.wait(Until.findObject(By.text("Close viewer")), TIMEOUT_MS))
                SystemClock.sleep(VIEWER_HOLD_MS)
                trace.mark("close$pass")
                closeViewer.click()
                assertTrue(device.wait(Until.gone(By.text("Close viewer")), TIMEOUT_MS))
                SystemClock.sleep(HOLD_MS)
            }
        } finally {
            trace.publish()
        }
        trace.assertTravelRecorded()

        val playBtn = checkNotNull(device.wait(Until.findObject(By.desc("Toggle playback")), TIMEOUT_MS))
        playBtn.click()
        SystemClock.sleep(HOLD_MS)
        playBtn.click()
        SystemClock.sleep(HOLD_MS)

        val transcriptBtn = checkNotNull(device.wait(Until.findObject(By.text("Toggle transcript")), TIMEOUT_MS))
        transcriptBtn.click()
        checkNotNull(device.wait(Until.findObject(By.textContains("Smooth transcript")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
        transcriptBtn.click()
        assertTrue(device.wait(Until.gone(By.textContains("Smooth transcript")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)
    }

    /** Mount the conversation controls in the activity that owns the thumbnail. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun mountShowcase(trace: MediaDialogTrace) {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    CompositionLocalProvider(
                        LocalConversationMotionEnabled provides true,
                        LocalMediaDialogTrace provides trace,
                    ) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .semantics { testTagsAsResourceId = true },
                        ) {
                            ConversationMediaShowcaseContent()
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val HOLD_MS = 650L
        const val VIEWER_HOLD_MS = 850L
    }
}

@Composable
private fun ConversationMediaShowcaseContent() {
    val registry = remember { MediaViewerThumbnailRegistry() }
    val mediaId = remember { ConversationMediaViewerAttachmentId("wave4-demo", 0) }
    var viewerOpen by remember { mutableStateOf(false) }
    var viewerClosing by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var transcriptOpen by remember { mutableStateOf(false) }

    MediaViewerThumbnailHost(registry) {
        ConversationMediaShowcaseBody(
            mediaId = mediaId,
            playing = playing,
            transcriptOpen = transcriptOpen,
            onOpenViewer = {
                viewerClosing = false
                viewerOpen = true
            },
            onTogglePlay = { playing = !playing },
            onToggleTranscript = { transcriptOpen = !transcriptOpen },
        )
    }
    if (viewerOpen) {
        MediaViewerShowcaseDialog(
            registry = registry,
            mediaId = mediaId,
            closing = viewerClosing,
            onRequestClose = { viewerClosing = true },
            onClosed = {
                viewerOpen = false
                viewerClosing = false
            },
        )
    }
}

@Composable
@Suppress("LongParameterList")
private fun ConversationMediaShowcaseBody(
    mediaId: ConversationMediaViewerAttachmentId,
    playing: Boolean,
    transcriptOpen: Boolean,
    onOpenViewer: () -> Unit,
    onTogglePlay: () -> Unit,
    onToggleTranscript: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 20.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text("Media Viewer & Conversation", style = MaterialTheme.typography.headlineSmall)
        Box(
            Modifier
                .size(168.dp)
                .clip(ConversationMediaTileShape)
                .mediaViewerThumbnail(mediaId.messageIdHex, mediaId.attachmentIndex, 1uL)
                .motionTestPhoto()
                .semantics { contentDescription = "Tap photo" }
                .clickable(onClick = onOpenViewer),
        )
        PlaybackStrip(
            progress = { if (playing) 0.48f else 0.15f },
            leading = {
                PlaybackStripPlayButton(
                    playing = playing,
                    contentDescription = "Toggle playback",
                    onClick = onTogglePlay,
                )
            },
            info = { PlaybackStripInfo(title = "Voice note · 0:42") },
            actions = {},
        )
        Button(onClick = onToggleTranscript) { Text("Toggle transcript") }
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            AudioTranscriptBody(
                state =
                    if (transcriptOpen) {
                        AudioTranscriptUi(
                            phase = AudioTranscriptPhase.COMPLETE,
                            text = "Smooth transcript reveal and collapse synchronized to conversation motion.",
                        )
                    } else {
                        null
                    },
                onRetry = {},
                onGetProvider = {},
                modifier = Modifier.fillMaxWidth().padding(12.dp),
            )
        }
    }
}

@Composable
private fun MediaViewerShowcaseDialog(
    registry: MediaViewerThumbnailRegistry,
    mediaId: ConversationMediaViewerAttachmentId,
    closing: Boolean,
    onRequestClose: () -> Unit,
    onClosed: () -> Unit,
) {
    PlaybackDialog(
        onDismissRequest = onRequestClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val trace = LocalMediaDialogTrace.current
        val window = checkNotNull((LocalView.current.parent as? DialogWindowProvider)?.window)
        DisposableEffect(trace, window) {
            trace.attach(window)
            onDispose { trace.detach(window) }
        }
        MediaViewerMotion(
            registry = registry,
            opening = mediaId,
            selected = mediaId,
            closing = closing,
            onClosed = onClosed,
            attachmentAspectRatio = 1f,
        ) { mediaModifier ->
            val travel = LocalMediaViewerTravelProgress.current
            Box(
                Modifier.fillMaxSize().drawWithContent {
                    drawContent()
                    trace.sample(closing, travel())
                },
            ) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = travel() }.background(Color.Black))
                Box(
                    mediaModifier
                        .align(Alignment.Center)
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .onGloballyPositioned { body ->
                            val target = Rect(body.positionOnScreen(), body.size.toSize())
                            trace.geometry(registry.resolve(mediaId)?.bounds, target)
                        }.motionTestPhoto(),
                )
                Row(
                    modifier =
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .height(56.dp)
                            .padding(horizontal = 16.dp)
                            .graphicsLayer { alpha = travel() },
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onRequestClose) { Text("Close viewer") }
                }
            }
        }
    }
}

/** The thumbnail and expanded square have identical pixels, without a text or corner swap on landing. */
private fun Modifier.motionTestPhoto(): Modifier {
    val colors = listOf(Color(0xFF1E3A8A), Color(0xFF0F766E), Color(0xFF312E81))
    return background(Brush.linearGradient(colors))
}

private val LocalMediaDialogTrace = staticCompositionLocalOf<MediaDialogTrace> { error("Missing media trace") }

/** The viewer draws in its own window. Collect its actual frame metrics separately from Compose draw samples. */
private class MediaDialogTrace {
    private val worker = HandlerThread("viewer-motion-metrics").apply { start() }
    private val handler = Handler(worker.looper)
    private val actions = StringBuilder()
    private val frames = StringBuilder()
    private val draws = ArrayList<PhotoDraw>()
    private var published = emptyList<PhotoDraw>()
    private var active: Window? = null
    private var pass = -1
    private var source: Rect? = null
    private var target: Rect? = null
    private val listener =
        Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            val start = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) metrics.getMetric(FrameMetrics.DEADLINE) else -1L
            frames.append("$start:$duration:$deadline:$lost,")
        }

    /** Use the renderer time base for input markers. */
    fun mark(action: String) {
        actions.append("$action:${System.nanoTime()},")
    }

    /** Measure the dialog window separately from the activity under the viewer. */
    fun attach(window: Window) {
        check(active == null)
        window.addOnFrameMetricsAvailableListener(listener, handler)
        active = window
        pass++
    }

    /** Ignore stale disposal from an earlier opening of the viewer. */
    fun detach(window: Window) {
        if (window !== active) return
        window.removeOnFrameMetricsAvailableListener(listener)
        active = null
        source = null
        target = null
    }

    /** Keep the latest measured endpoints for the next draw sample. */
    fun geometry(
        thumbnail: Rect?,
        body: Rect,
    ) {
        source = thumbnail
        target = body
    }

    /** Capture the actual draw progress before a later layout can replace its endpoints. */
    fun sample(
        closing: Boolean,
        progress: Float,
    ) {
        draws.add(PhotoDraw(System.nanoTime(), pass, closing, progress, source, target))
    }

    /** Drain the callback queue before serializing off the UI thread, including on an assertion failure. */
    fun publish() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            instrumentation.runOnMainSync {
                active?.let(::detach)
                published = draws.toList()
            }
        } finally {
            worker.quitSafely()
            worker.join(2_000L)
        }
        check(!worker.isAlive)
        instrumentation.addResults(
            Bundle().apply {
                putString("motion_actions_media_dialog", actions.toString())
                putString("motion_frames_media_dialog", frames.toString())
                putString("motion_draws_media_dialog", published.joinToString(",") { it.encode() })
            },
        )
    }

    /** Require an initial thumbnail and intermediate draws in both directions on each visit. */
    fun assertTravelRecorded() {
        assertTrue("No renderer timing from the viewer window", frames.isNotEmpty())
        repeat(2) { index ->
            val samples = published.filter { it.pass == index }
            val first = samples.first()
            assertTrue("Missing initial thumbnail for pass $index", first.source != null && first.progress == 0f)
            assertTrue("Missing opening travel", samples.any { !it.closing && it.inFlight })
            assertTrue("Missing return travel", samples.any { it.closing && it.inFlight })
        }
    }
}

/** Screen coordinates projected from the measured square and sampled progress, independent of presentation time. */
private data class PhotoDraw(
    val nanos: Long,
    val pass: Int,
    val closing: Boolean,
    val progress: Float,
    val source: Rect?,
    val target: Rect?,
) {
    val inFlight get() = progress > 0f && progress < 1f

    /** Project the square for frame comparisons, leaving unknown dimensions explicit. */
    fun encode(): String {
        val bounds = if (source != null && target != null) lerp(source, target, progress) else null
        return "$nanos:$pass:$closing:$progress:${bounds?.left}:${bounds?.top}:${bounds?.width}"
    }
}
