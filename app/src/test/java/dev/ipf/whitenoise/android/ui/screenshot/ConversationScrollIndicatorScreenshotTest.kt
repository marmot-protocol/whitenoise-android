package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TIMELINE_TAIL_GAP
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TIMELINE_VERTICAL_ARRANGEMENT
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollIndicatorWindow
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineViewport
import dev.ipf.whitenoise.android.ui.conversation.conversationScrollIndicator
import dev.ipf.whitenoise.android.ui.conversation.conversationTimelineContentPadding
import dev.ipf.whitenoise.android.ui.conversation.measureConversationTimelinePadding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.junit.Test
import org.robolectric.annotation.Config

/** Real reversed native layout and production drawing/projection; no manufactured thumb position. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationScrollIndicatorScreenshotTest : ShotsComposeV2Test() {
    private lateinit var state: LazyListState
    private lateinit var scope: CoroutineScope

    @Test fun newestLight() = capture("conversation_scroll_newest_light", 0f)

    /** Scroll position mid-conversation in dark theme. */
    @Test fun middleDark() = capture("conversation_scroll_middle_dark", 300f, ShotsLook.Dark)

    @Test fun oldestAmoled() = capture("conversation_scroll_oldest_amoled", 3000f, ShotsLook.Amoled)

    @Test fun largeRtlAndRaisedComposer() {
        capture("conversation_scroll_large_rtl_chrome", 300f, ShotsLook.LargeRtl, chrome = 160)
    }

    private fun capture(
        name: String,
        offset: Float,
        look: ShotsLook = ShotsLook.Light,
        chrome: Int = 80,
    ) {
        render(look, chrome)
        var drag: Job? = null
        try {
            composeRule.runOnIdle {
                drag =
                    scope.launch {
                        state.scroll {
                            scrollBy(offset)
                            awaitCancellation()
                        }
                    }
            }
            composeRule.waitUntil { state.isScrollInProgress }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("reading-indicator-fixture").captureRoboImage("src/test/snapshots/$name.png")
        } finally {
            composeRule.runOnIdle { drag?.cancel() }
        }
    }

    private fun render(
        look: ShotsLook,
        chrome: Int,
    ) {
        composeRule.setScaledContent(look) {
            val density = LocalDensity.current
            state = rememberLazyListState()
            scope = rememberCoroutineScope()
            val viewport = remember(state) { ConversationTimelineViewport(state) }
            val keys = remember { listOf<Any>("newest", "tall", "older", "oldest") }
            viewport.enabled = true
            viewport.onComposerMeasured(with(density) { chrome.dp.roundToPx() }, 48)
            viewport.onBottomChromeMeasured(with(density) { chrome.dp.roundToPx() })
            Column(Modifier.fillMaxWidth()) {
                Text("Conversation", Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(480.dp)
                        .background(MaterialTheme.colorScheme.surface)
                        .conversationScrollIndicator(
                            state,
                            viewport,
                            ConversationScrollIndicatorWindow(keys, 0, keys.size + 1, "fixture"),
                            true,
                        ).testTag("reading-indicator-fixture"),
                ) {
                    FixtureTimeline(viewport, keys, chrome)
                    Surface(
                        modifier =
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(chrome.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                    ) {
                        Text("Message", Modifier.padding(16.dp))
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    @Composable
    private fun FixtureMessage(
        key: Any,
        index: Int,
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Text(
                "$key\n" + "A long message keeps its reading position.\n".repeat(24),
                Modifier
                    .fillMaxWidth()
                    .height(if (index == 1) 600.dp else 160.dp)
                    .padding(12.dp),
            )
        }
    }

    @Composable
    private fun FixtureTimeline(
        viewport: ConversationTimelineViewport,
        keys: List<Any>,
        chrome: Int,
    ) {
        LazyColumn(
            state = state,
            reverseLayout = true,
            verticalArrangement = CONVERSATION_TIMELINE_VERTICAL_ARRANGEMENT,
            contentPadding = conversationTimelineContentPadding(chrome.dp),
            modifier =
                Modifier
                    .fillMaxSize()
                    .measureConversationTimelinePadding(
                        viewport,
                        CONVERSATION_TIMELINE_TAIL_GAP,
                        chrome.dp,
                        timelinePublication = emptyList(),
                    ).padding(horizontal = 12.dp)
                    .onGloballyPositioned(viewport::onPaintViewportMeasured),
        ) {
            itemsIndexed(keys, key = { _, key -> key }) { index, key ->
                FixtureMessage(key, index)
            }
            item(key = "top-spacer") { Box(Modifier.height(4.dp)) }
        }
    }
}
