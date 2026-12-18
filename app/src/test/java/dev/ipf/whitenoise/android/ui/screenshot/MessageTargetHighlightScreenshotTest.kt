package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.conversation.messages.BubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_TARGET_HIGHLIGHT_FADE_MILLIS
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class MessageTargetHighlightScreenshotTest : ShotsComposeV2Test() {
    @Test fun destinationHighlightHasTemporaryAccessibleSelection() {
        val highlighted = mutableStateOf(true)
        render(ShotsLook.Light, customBorder = null, highlightedState = highlighted)
        composeRule
            .onNodeWithTag(BUBBLE_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeRule.runOnIdle { highlighted.value = false }
        composeRule
            .onNodeWithTag(BUBBLE_TAG)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
    }

    @Test fun fullReplyTargetHighlightLight() {
        render(ShotsLook.Light, customBorder = null, highlighted = true)
        composeRule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/reply_target_highlight_full_light.png")
    }

    @Test fun replyTargetHighlightMidFadeOnCustomAmoledBubble() {
        composeRule.mainClock.autoAdvance = false
        val highlighted = mutableStateOf(true)
        render(ShotsLook.Amoled, customBorder = 0xFF9C6ADE, highlightedState = highlighted)
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { highlighted.value = false }
        composeRule.mainClock.advanceTimeBy(MESSAGE_TARGET_HIGHLIGHT_FADE_MILLIS / 2L)
        composeRule
            .onNodeWithTag(ROOT_TAG)
            .captureRoboImage("src/test/snapshots/reply_target_highlight_mid_fade_amoled.png")
    }

    private fun render(
        look: ShotsLook,
        customBorder: Long?,
        highlighted: Boolean = false,
        highlightedState: MutableState<Boolean> = mutableStateOf(highlighted),
    ) {
        composeRule.setThemedSurface(look, modifier = Modifier.testTag(ROOT_TAG)) {
            Column(Modifier.padding(24.dp)) {
                ShotsBubbleFrame(
                    mine = false,
                    modifier = Modifier.testTag(BUBBLE_TAG),
                    highlighted = highlightedState.value,
                    presentation =
                        BubblePresentation(
                            backgroundArgb =
                                when {
                                    look.amoled -> 0xFF000000
                                    look.darkTheme -> 0xFF242124
                                    else -> 0xFFF0ECF4
                                },
                            contentArgb = if (look.darkTheme) 0xFFFFFFFF else 0xFF1D1B20,
                            mentionAccentArgb = 0xFF9C6ADE,
                            borderOverrideArgb = customBorder,
                        ),
                ) {
                    Text("Original reply target")
                    Box(Modifier.size(width = 180.dp, height = 8.dp))
                }
            }
        }
    }

    private companion object {
        const val ROOT_TAG = "reply-target-highlight-root"
        const val BUBBLE_TAG = "reply-target-highlight-bubble"
    }
}
