package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import dev.ipf.whitenoise.android.ui.common.longPressOrVerticalDrag
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class VoiceAttachmentPointerTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A secondary click on the active voice track belongs to the message menu. */
    @Test
    fun messageSecondaryClickAndDragDoNotSeekTheVoiceTrack() {
        val seeks = mutableListOf<Float>()
        var secondaryClicks = 0
        composeRule.setThemed {
            VoiceAttachmentContent(
                loading = false,
                failed = false,
                startDownload = true,
                localFileAvailable = true,
                isPlaying = true,
                isPaused = false,
                activePositionMs = 3_000,
                activeDurationMs = 12_000,
                totalDurationMs = 12_000,
                progressFraction = 0.25f,
                outgoing = false,
                onLongPress = {},
                onActionClick = {},
                playbackSpeed = 1f,
                onSeek = { seeks += it },
                modifier =
                    Modifier.longPressOrVerticalDrag(
                        onLongPressStart = {},
                        onLongPressRelease = {},
                        onDragStart = {},
                        onDrag = { false },
                        onDragEnd = {},
                        onGestureCancel = {},
                        onSecondaryClick = { secondaryClicks++ },
                    ),
            )
        }

        val track = composeRule.onNodeWithTag(VOICE_SEEK_TRACK_TAG)
        track.performMouseInput { rightClick() }
        track.performMouseInput {
            moveTo(center)
            press(MouseButton.Secondary)
            moveTo(centerRight)
            release(MouseButton.Secondary)
        }
        composeRule.runOnIdle {
            assertTrue("secondary input sought to $seeks", seeks.isEmpty())
            assertEquals(1, secondaryClicks)
        }
        track.performMouseInput { click(Offset(width * 0.75f, centerY)) }
        composeRule.runOnIdle {
            assertEquals(0.75f, seeks.last(), 0.05f)
            assertEquals(1, secondaryClicks)
        }
    }
}
