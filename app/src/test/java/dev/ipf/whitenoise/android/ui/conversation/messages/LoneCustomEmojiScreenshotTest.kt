package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.EditVersion
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.ui.CustomEmoji
import dev.ipf.whitenoise.android.ui.CustomEmojiSet
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File

/** A message that is one custom emoji shows it at sticker size, while every other shape keeps its bubble. */
@Config(qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
class LoneCustomEmojiScreenshotTest : MessageBubbleV2ClockedScreenshotTest() {
    private enum class Variant { Light, Dark, LargeRtl }

    /** Lone emoji and kept bubbles in the light theme. */
    @Test fun light() = capture(Variant.Light)

    /** Lone emoji and kept bubbles in the dark theme. */
    @Test fun dark() = capture(Variant.Dark)

    /** Lone emoji keep sticker size and mirror their alignment with large text in RTL. */
    @Test fun largeFontRtl() = capture(Variant.LargeRtl)

    /** Only the three lone emoji with ready artwork drop their bubble. */
    @Test fun onlyLoneEmojiWithArtworkLeaveTheBubble() {
        render(Variant.Light)
        composeRule.waitForIdle()
        assertEquals(3, composeRule.onAllLoneEmoji())
    }

    /** A failed lone-emoji send keeps its bubble, so Retry and Discard stay reachable. */
    @Test fun failedSendKeepsRetryAndDiscard() {
        val failed = textTimelineMessage(7, ":marmot:", mine = true, status = MessageStatus.Failed)
        composeRule.setContent { WhiteNoiseTheme { Bubble(failed) } }
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllLoneEmoji())
        composeRule.onNodeWithContentDescription(context.getString(R.string.retry)).assertExists()
        composeRule.onNodeWithContentDescription(context.getString(R.string.discard_failed_message)).assertExists()
    }

    /** A message edited down to one custom emoji still opens its edit history from the Edited label. */
    @Test fun editedLoneEmojiKeepsItsHistoryTap() {
        val original = textTimelineMessage(9, "see you there")
        val id = original.record.messageIdHex
        controller.editsByTarget =
            mapOf(id to EditState(":marmot_wave:", 1, listOf(EditVersion(id, ":marmot_wave:", 2uL))))
        composeRule.setContent { WhiteNoiseTheme { Bubble(original) } }
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllLoneEmoji())
        // The label's semantics are replaced by its text, so tap it as a touch rather than through an OnClick action.
        composeRule.onNodeWithText(context.getString(R.string.edited), useUnmergedTree = true).performClick()
        composeRule.onNodeWithTag("message.history").assertExists()
    }

    /** Entering text selection swaps a lone emoji back to its bubble text, and leaving restores it. */
    @Test fun textSelectionShowsTheBubbleText() {
        var selecting by mutableStateOf(false)
        val lone = textTimelineMessage(8, ":marmot_wave:")
        composeRule.setContent { WhiteNoiseTheme { Bubble(lone, textSelectionMode = selecting) } }
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllLoneEmoji())
        selecting = true
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllLoneEmoji())
        composeRule.onNodeWithText(":marmot_wave:", substring = true, useUnmergedTree = true).assertExists()
        selecting = false
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllLoneEmoji())
    }

    /** Captures lone built-in and local emoji beside unresolved, worded and reply messages that keep their bubble. */
    private fun capture(variant: Variant) {
        render(variant)
        val snapshot = "src/test/snapshots/lone_custom_emoji_${variant.snapshot}.png"
        composeRule.onNodeWithTag(GALLERY).captureRoboImage(snapshot)
    }

    /** Renders six real bubbles: three lone emoji with artwork and three messages that must keep their bubble. */
    private fun render(variant: Variant) {
        val rtl = variant == Variant.LargeRtl
        val messages =
            listOf(
                textTimelineMessage(1, ":marmot_wave:"),
                textTimelineMessage(2, ":marmot:", mine = true),
                textTimelineMessage(3, " :party: "),
                textTimelineMessage(4, ":unknown:"),
                textTimelineMessage(5, ":marmot_wave: hi"),
                textTimelineMessage(6, ":marmot:", hasReply = true),
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalCustomEmoji provides localParty()) {
                ShotsScaledTheme(
                    darkTheme = variant == Variant.Dark,
                    fontScale = if (rtl) 1.6f else 1f,
                    layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Surface(Modifier.fillMaxWidth().testTag(GALLERY)) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            messages.forEach { Bubble(it) }
                        }
                    }
                }
            }
        }
    }

    /** The device's own `:party:` file, a smooth image rather than built-in pixel art. */
    private fun localParty(): CustomEmojiSet {
        val image =
            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                eraseColor(PARTY_ORANGE)
                for (x in 8 until 24) for (y in 8 until 24) setPixel(x, y, PARTY_PURPLE)
            }
        return CustomEmojiSet(listOf(CustomEmoji(":party:", File("party.png"), image.asImageBitmap())))
    }

    private val Variant.snapshot: String
        get() = name.lowercase().replace("largertl", "large_rtl")

    private companion object {
        const val GALLERY = "lone-emoji-gallery"
        const val PARTY_ORANGE = 0xFFEF6C00.toInt()
        const val PARTY_PURPLE = 0xFF6A1B9A.toInt()
    }
}

private fun ComposeContentTestRule.onAllLoneEmoji(): Int =
    onAllNodes(hasTestTag("lone-custom-emoji"), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .size
