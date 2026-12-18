package dev.ipf.whitenoise.android.ui.conversation

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubblePressState
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberFocusedMessageCapture
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

/** Checks the real Android render-layer capture as a clipped child changes to its compact size. */
@RunWith(AndroidJUnit4::class)
class FocusedMessageMediaLiftAndroidTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** The sender, quote and natural media stay together after the media child narrows. */
    @Test
    fun compactMediaMeasurementDoesNotShrinkTheVisibleSource() {
        val compact = AtomicBoolean()
        composeRule.setContent {
            val press = remember { MessageBubblePressState() }
            val capture = rememberFocusedMessageCapture(press, active = true, hasMedia = true, mine = true)
            SideEffect { compact.set(capture.measureFocusedMedia) }
            Column {
                Column(
                    Modifier
                        .width(60.dp)
                        .background(Color.Black)
                        .testTag("natural-message-source")
                        .then(capture.anchorModifier),
                ) {
                    Box(Modifier.fillMaxWidth().height(8.dp).background(Color.Yellow))
                    Box(Modifier.fillMaxWidth().height(12.dp).background(Color.Cyan))
                    Box(
                        Modifier
                            .size(if (capture.measureFocusedMedia) 24.dp else 60.dp, 30.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.Magenta),
                    )
                }
                Box(
                    Modifier
                        .size(60.dp, 30.dp)
                        .background(Color.Black)
                        .testTag("short-flight-frame")
                        .drawWithContent { capture.source?.drawTravelPicture(this, Rect(Offset.Zero, size)) },
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { compact.get() }
        val pixels = composeRule.onNodeWithTag("natural-message-source").captureToImage().toPixelMap()
        val sender = pixels[pixels.width / 2, pixels.height / 12]
        assertTrue("the source keeps the sender above its quote", sender.red > 0.9f && sender.green > 0.9f)
        val quote = pixels[pixels.width / 2, pixels.height / 4]
        assertTrue("the source keeps the quote above its natural media", quote.green > 0.9f && quote.blue > 0.9f)
        val originalEdge = pixels[pixels.width * 3 / 4, pixels.height / 2]
        assertTrue("natural bitmap must still cover the area beyond the compact child", originalEdge.red > 0.9f)
        assertTrue("the source retains its blue component", originalEdge.blue > 0.9f)
        assertTrue("the source retains its green component", originalEdge.green < 0.1f)
        val flight = composeRule.onNodeWithTag("short-flight-frame").captureToImage().toPixelMap()
        val y = flight.height * 3 / 4
        assertTrue(
            "the shorter frame scales and aligns the photo to the outgoing edge",
            flight[flight.width / 4, y].red < 0.1f,
        )
        assertTrue("the photo stays visible in the shorter frame", flight[flight.width * 3 / 4, y].blue > 0.9f)
    }
}
