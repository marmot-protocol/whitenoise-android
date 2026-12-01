package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A scrolling full-page host records its settled frame once the page comes to rest, not on every scroll frame,
 * and a leave that follows still replays the page at the position the user left it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SettingsPageMorphScrollCaptureTest {
    @get:Rule val rule = createComposeRule()

    private val stripes = listOf(Color.Red, Color.Green, Color.Blue)

    /** Host-layer draws: each one draws the page once live and, when it records, once more into the Picture. */
    private var hostDraws = 0

    /** Draws of the page content beneath the host. */
    private var contentDraws = 0

    /** Settled-frame recordings so far: every recording draws the content a second time within one host draw. */
    private val recordings: Int get() = contentDraws - hostDraws

    private lateinit var scroll: ScrollState
    private lateinit var scope: CoroutineScope

    /** One settings group spanning the page body, so a leave has an outline whose interior replays the page. */
    private val group = Any()

    private val groupBounds = Rect(16f, 100f, 344f, 600f)

    /** Reports [group] while no transition runs, as a page's measured cards do before every settled draw. */
    private fun reportGroup(morph: SettingsCardMorph) {
        val page = requireNotNull(morph.page)
        if (page.active) return
        page.reportDestination(
            group,
            SettingsRouteEndpoint(
                group,
                "details",
                groupBounds,
                RoundRect(Rect(0f, 0f, groupBounds.width, groupBounds.height), 20f, 20f),
                Color.Black,
                Color.White,
                true,
                true,
            ),
        )
    }

    /** Mounts a page of 100 px stripes that scrolls the way Group details does and reports its offset as input. */
    private fun mount(morph: SettingsCardMorph) {
        val release = morph.observeCaptureInputs { scroll.value }
        rule.setContent {
            scroll = rememberScrollState()
            scope = rememberCoroutineScope()
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        hostDraws++
                        reportGroup(morph)
                        drawContent()
                    }.settingsCardMorphHost(morph, SettingsMorphColors(Color.Black, Color.Black, Color.White)),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .drawWithContent {
                            contentDraws++
                            drawContent()
                        }.verticalScroll(scroll),
                ) {
                    Column {
                        repeat(STRIPES) { index ->
                            Box(Modifier.fillMaxWidth().height(100.dp).background(stripes[index % stripes.size]))
                        }
                    }
                }
            }
        }
        releaseInputs = release
        rule.waitForIdle()
    }

    /** Stops observing the page's scroll offset. */
    private var releaseInputs: () -> Unit = {}

    /** Releases the capture inputs the test registered. */
    @After
    fun releaseCaptureInputs() = releaseInputs()

    /** Plays a fling-like scroll to [target] one frame at a time, drawing every frame, and returns the recordings. */
    private fun scrollFrameByFrame(target: Int): Int {
        val before = recordings
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread {
            scope.launch { scroll.animateScrollTo(target, tween(SCROLL_MILLIS, easing = LinearEasing)) }
        }
        var moving = 0
        var last = rule.runOnUiThread<Int> { scroll.value }
        repeat(SCROLL_MILLIS / FRAME_MILLIS + 2) {
            rule.mainClock.advanceTimeByFrame()
            rule.onRoot().captureToImage()
            val now = rule.runOnUiThread<Int> { scroll.value }
            if (now != last) moving++
            last = now
        }
        rule.mainClock.autoAdvance = true
        assertTrue("the page scrolled across several drawn frames", moving > 5)
        return recordings - before
    }

    /** A drawn scroll frame never records the page; the old per-frame recording recorded each of them. */
    @Test
    fun scrollingRecordsNoFrameUntilThePageComesToRest() {
        val morph = SettingsCardMorph(fullScreen = true)
        mount(morph)
        val duringScroll = scrollFrameByFrame(target = 450)
        assertTrue("recorded $duringScroll times while scrolling", duringScroll <= 1)
        val atRest = recordings
        rule.onRoot().captureToImage()
        rule.runOnIdle {
            assertTrue("the resting page is recorded", recordings > atRest)
            assertTrue(requireNotNull(morph.page).hasSettledPicture)
        }
    }

    /** The leave transition replays the page at the scroll position it settled on, not the live destination. */
    @Test
    fun leavingAfterAScrollReplaysThePageWhereTheUserLeftIt() {
        val morph = SettingsCardMorph(fullScreen = true)
        mount(morph)
        rule.runOnIdle {
            morph.page!!.pendingOrigin = Rect(16f, 340f, 344f, 392f)
            assertTrue(morph.beginPage("members", true, true))
            morph.finish()
        }
        scrollFrameByFrame(target = 150)
        // Row 300, inside the group, now shows content row 450: the fifth stripe.
        val left = rule.onRoot().captureToImage().toPixelMap()
        assertTrue(left[100, 300].green > 0.95f)
        rule.runOnIdle {
            assertTrue(morph.beginPage("details", false, true))
            assertEquals(1, morph.keptPictures)
            morph.time = { 0f }
        }
        // The destination's live content moves away; the outgoing frame must still show the page as it was left.
        rule.runOnIdle { scope.launch { scroll.scrollTo(0) } }
        val outgoing = rule.onRoot().captureToImage().toPixelMap()
        assertEquals("live content now shows the fourth stripe", 0, rule.runOnIdle { scroll.value })
        assertEquals(left[100, 300], outgoing[100, 300])
    }

    private companion object {
        const val STRIPES = 20
        const val SCROLL_MILLIS = 300
        const val FRAME_MILLIS = 16
    }
}
