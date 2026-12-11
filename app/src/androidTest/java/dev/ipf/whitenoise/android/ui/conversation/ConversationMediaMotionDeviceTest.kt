@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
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
        mountShowcase()
        val thumb = checkNotNull(device.wait(Until.findObject(By.text("Tap photo")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

        thumb.click()
        val closeViewer = checkNotNull(device.wait(Until.findObject(By.text("Close viewer")), TIMEOUT_MS))
        SystemClock.sleep(VIEWER_HOLD_MS)
        closeViewer.click()
        assertTrue(device.wait(Until.gone(By.text("Close viewer")), TIMEOUT_MS))
        SystemClock.sleep(HOLD_MS)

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

    @OptIn(ExperimentalComposeUiApi::class)
    private fun mountShowcase() {
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    CompositionLocalProvider(LocalConversationMotionEnabled provides true) {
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
            modifier =
                Modifier
                    .size(168.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .mediaViewerThumbnail(mediaId.messageIdHex, mediaId.attachmentIndex, 1uL)
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF1E3A8A), Color(0xFF0F766E), Color(0xFF312E81)),
                        ),
                    ).clickable(onClick = onOpenViewer),
            contentAlignment = Alignment.Center,
        ) {
            Text("Tap photo", color = Color.White, style = MaterialTheme.typography.titleMedium)
        }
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
        MediaViewerMotion(
            registry = registry,
            opening = mediaId,
            selected = mediaId,
            closing = closing,
            onClosed = onClosed,
            attachmentAspectRatio = 1f,
        ) { mediaModifier ->
            val travel = LocalMediaViewerTravelProgress.current
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = travel() }.background(Color.Black))
                Box(
                    modifier =
                        mediaModifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .background(
                                Brush.linearGradient(
                                    listOf(Color(0xFF1E3A8A), Color(0xFF0F766E), Color(0xFF312E81)),
                                ),
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Full-screen media", color = Color.White, style = MaterialTheme.typography.headlineSmall)
                }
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
