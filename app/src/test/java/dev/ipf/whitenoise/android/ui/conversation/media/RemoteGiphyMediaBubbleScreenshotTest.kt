package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Pixel evidence for the loaded, manual-load, and retry GIPHY card states. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class RemoteGiphyMediaBubbleScreenshotTest : ShotsComposeTest() {
    /** The GIF opens in the in-app viewer; only the GIPHY credit leaves the app for the source. */
    @Test fun opensViewerFromGifAndSourceFromCredit() {
        var viewerOpens = 0
        render(darkTheme = false, onOpenViewer = { viewerOpens++ })
        val app = ApplicationProvider.getApplicationContext<Application>()
        composeRule.onNodeWithContentDescription("GIF via GIPHY").performClick()
        composeRule.runOnIdle { assertEquals(1, viewerOpens) }
        assertNull(shadowOf(app).nextStartedActivity)
        for (index in 0..2) {
            composeRule.onAllNodesWithTag("giphy.attribution", useUnmergedTree = true)[index].performClick()
            val opened = shadowOf(app).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, opened?.action)
            assertEquals("https://media.giphy.com/media/abc/giphy.gif", opened?.dataString)
        }
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(1, viewerOpens)
    }

    /** Placeholder states have no media to view, so tapping them never opens the viewer. */
    @Test fun placeholdersDoNotOpenViewer() {
        var viewerOpens = 0
        render(darkTheme = false, onOpenViewer = { viewerOpens++ })
        composeRule.onNodeWithContentDescription("Tap to retry").performClick()
        composeRule.runOnIdle { assertEquals(0, viewerOpens) }
    }

    @Test fun giphyCardsLight() {
        render(darkTheme = false)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_cards_light.png")
    }

    @Test fun giphyCardsDark() {
        render(darkTheme = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_cards_dark.png")
    }

    /** A picture whose GIF failed to load keeps showing, with Retry over it. */
    @Test fun giphyRetryOverPictureLight() {
        renderRetryOverPicture(darkTheme = false)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_retry_over_picture_light.png")
    }

    /** The same card in the dark theme. */
    @Test fun giphyRetryOverPictureDark() {
        renderRetryOverPicture(darkTheme = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_retry_over_picture_dark.png")
    }

    /** AMOLED still has one readable attribution and timestamp row per state. */
    @Test fun giphyCardsAmoled() {
        render(darkTheme = true, amoled = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_cards_amoled.png")
    }

    /** Long creator text yields to outgoing metadata at large font scale in RTL. */
    @Test
    @Config(qualifiers = "en-w300dp-h950dp-mdpi")
    fun giphyCardsLargeRtl() {
        render(darkTheme = false, rtl = true, scale = 1.7f)
        composeRule
            .onAllNodesWithContentDescription("via GIPHY · Marmot Studio with a very long creator attribution")
            .assertCountEquals(2)
        composeRule.onAllNodesWithTag("giphy.message-footer", useUnmergedTree = true).assertCountEquals(3)
        val attributions =
            composeRule.onAllNodesWithTag("giphy.attribution", useUnmergedTree = true).fetchSemanticsNodes()
        val metadata =
            composeRule.onAllNodesWithTag("giphy.message-footer", useUnmergedTree = true).fetchSemanticsNodes()
        attributions.zip(metadata).forEach { (credit, details) ->
            assertTrue(credit.boundsInRoot.width > 40f)
            assertTrue(credit.boundsInRoot.left >= details.boundsInRoot.right)
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_cards_large_rtl.png")
    }

    /** Exercises the same footer component used by real incoming and outgoing GIPHY bubbles. */
    private fun render(
        darkTheme: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
        onOpenViewer: () -> Unit = {},
    ) {
        val media =
            RemoteGiphyMedia(
                url = "https://media.giphy.com/media/abc/giphy.gif",
                attribution = "Marmot Studio with a very long creator attribution",
            )
        val presentation = DecodedAttachmentPresentation.Static(sampleBitmap())
        composeRule.setContent {
            ShotsTheme(darkTheme = darkTheme, amoled = amoled, fontScale = scale, rtl = rtl) {
                Surface {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(16.dp),
                    ) {
                        RemoteGiphyMediaCard(
                            media = media,
                            footer = GiphyMessageFooter("10:41 AM", false, MessageStatus.Sent, null, null),
                            presentation = presentation,
                            loading = false,
                            failed = false,
                            onLoad = {},
                            onOpenViewer = onOpenViewer,
                        )
                        RemoteGiphyMediaCard(
                            media = media.copy(attribution = null),
                            footer = GiphyMessageFooter("10:42 AM", true, MessageStatus.Pending, null, null),
                            presentation = null,
                            loading = true,
                            failed = false,
                            onLoad = {},
                        )
                        RemoteGiphyMediaCard(
                            media = media,
                            footer =
                                GiphyMessageFooter(
                                    "10:43 AM",
                                    true,
                                    MessageStatus.Failed,
                                    "Edited a very long time ago",
                                    {},
                                ),
                            presentation = null,
                            loading = false,
                            failed = true,
                            onLoad = {},
                            onOpenViewer = onOpenViewer,
                        )
                    }
                }
            }
        }
    }

    /** One card that has its picture while the GIF failed to load. */
    private fun renderRetryOverPicture(darkTheme: Boolean) {
        val still = DecodedAttachmentPresentation.Static(sampleBitmap(), animationDeferred = true)
        composeRule.setContent {
            ShotsTheme(darkTheme = darkTheme) {
                Surface {
                    Box(Modifier.padding(16.dp)) {
                        RemoteGiphyMediaCard(
                            media = RemoteGiphyMedia("https://media.giphy.com/media/abc/giphy.gif", null),
                            footer = GiphyMessageFooter("10:41 AM", false, MessageStatus.Sent, null, null),
                            presentation = still,
                            loading = false,
                            failed = true,
                            onLoad = {},
                        )
                    }
                }
            }
        }
    }

    private fun sampleBitmap(): Bitmap =
        Bitmap.createBitmap(256, 188, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(35, 18, 70))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(95, 225, 180) }
            canvas.drawCircle(70f, 94f, 48f, paint)
            paint.color = Color.rgb(255, 190, 70)
            canvas.drawCircle(150f, 82f, 58f, paint)
            paint.color = Color.rgb(245, 90, 135)
            canvas.drawCircle(214f, 118f, 44f, paint)
        }
}
