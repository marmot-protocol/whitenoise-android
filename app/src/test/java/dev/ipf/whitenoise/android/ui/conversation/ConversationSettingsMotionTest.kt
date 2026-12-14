package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.surfaceMorphShape
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ConversationSettingsMotionTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /**
     * Samples the rendered conversation header, transcript and incoming page on every frame. The outgoing
     * conversation clears before any of either settings page shows: opening, closing, and when a leg reverses
     * before or after the midpoint.
     */
    @Test
    fun outgoingConversationAndIncomingPageNeverShowTogether() {
        val route = mutableStateOf<ConversationSettingsRoute?>(null)
        val owner = mutableStateOf("first")
        val motion = setFadeThroughContent(route, owner)
        rule.onNodeWithTag("message").assertIsDisplayed()
        rule.mainClock.autoAdvance = false

        fun show(destination: ConversationSettingsRoute?) =
            rule.runOnUiThread {
                route.value = destination
                Snapshot.sendApplyNotifications()
            }
        val progress = { rule.runOnIdle { motion().progress } }

        show(ConversationSettingsRoute.Details)
        val detailsOpening = recordFrames(SETTLE_FRAMES)
        val pageNode = rule.onNodeWithTag("settings-action").fetchSemanticsNode()
        val inks = InkSamples(pageNode.boundsInRoot.center)
        inks.assertLeg("details opening", detailsOpening, opening = true)
        inks.assertSettled(detailsOpening.last(), conversation = false)

        pressPageBack()
        val detailsClosing = recordFrames(SETTLE_FRAMES)
        inks.assertLeg("details closing", listOf(detailsOpening.last()) + detailsClosing, opening = false)
        inks.assertSettled(detailsClosing.last(), conversation = true)

        // Reverse before the midpoint, while only the outgoing conversation is fading.
        show(ConversationSettingsRoute.Composer)
        val composerEarly = recordFramesWhile { progress() <= 0f }
        assertTrue("composer reversal must start before the midpoint", progress() in 0.01f..0.5f)
        show(null)
        val composerReversed = recordFrames(SETTLE_FRAMES)
        inks.assertLeg("composer early opening", composerEarly, opening = true)
        inks.assertLeg("composer early reversal", composerReversed, opening = false, directionFrom = 1)
        inks.assertSettled(composerReversed.last(), conversation = true)

        // Reverse after the midpoint, through the page's own Back, while the page is fading in.
        show(ConversationSettingsRoute.Details)
        val detailsLate = recordFramesWhile { progress() <= 0.5f }
        assertTrue("details reversal must start after the midpoint", progress() in 0.5f..0.99f)
        pressPageBack()
        val detailsReversed = recordFrames(SETTLE_FRAMES)
        inks.assertLeg("details late opening", detailsLate, opening = true)
        inks.assertLeg("details late reversal", detailsReversed, opening = false, directionFrom = 1)
        inks.assertSettled(detailsReversed.last(), conversation = true)
        assertTrue("the conversation must fade, not cut", inks.sawPartialConversation)
        assertTrue("the page must fade, not cut", inks.sawPartialPage)

        // A replacement owner starts settled on its route instead of fading in the previous transcript.
        show(ConversationSettingsRoute.Composer)
        advanceFrames(6)
        rule.runOnUiThread {
            owner.value = "replacement"
            Snapshot.sendApplyNotifications()
        }
        advanceFrames(1)
        assertEquals(0f, messageRed(), 0.01f)
    }

    /** A conversation header and transcript stand-in beneath a settings page, each drawn by its production owner. */
    private fun setFadeThroughContent(
        route: MutableState<ConversationSettingsRoute?>,
        owner: MutableState<String>,
    ): () -> ConversationSettingsMotion {
        lateinit var motion: ConversationSettingsMotion
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    val morph = remember(owner.value) { SettingsCardMorph(fullScreen = true) }
                    motion = rememberConversationSettingsMotion(route.value, owner.value, morph, animate = true)
                    ConversationSettingsPage(motion, Modifier) {
                        SettingsScaffold(title = "Chat settings", onBack = { route.value = null }) {
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .background(Color.Green)
                                    .testTag("settings-action")
                                    .clickable {},
                            )
                        }
                    }
                    if (motion.keepTranscript) {
                        ConversationSettingsLayer(Modifier.fillMaxSize(), motion.transcriptActive) {
                            CompositionLocalProvider(LocalConversationSettingsMotion provides motion) {
                                ConversationHeaderFrame(
                                    header = {
                                        Box(
                                            Modifier
                                                .padding(start = 200.dp, top = 8.dp)
                                                .size(32.dp)
                                                .background(Color.Blue),
                                        )
                                    },
                                    playbackTransport = {},
                                )
                            }
                            Box(Modifier.padding(start = 32.dp, top = 160.dp).conversationSettingsBody(motion)) {
                                Box(Modifier.size(32.dp).background(Color.Red).testTag("message"))
                            }
                        }
                    }
                }
            }
        }
        return { motion }
    }

    /** Presses the settings page's own Back control, as a user closing the page would. */
    private fun pressPageBack() {
        rule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        rule.runOnIdle { Snapshot.sendApplyNotifications() }
    }

    /** Captures one frame at a time while [condition] holds, up to a settled leg's length. */
    private fun recordFramesWhile(condition: () -> Boolean): List<ImageBitmap> {
        val frames = mutableListOf<ImageBitmap>()
        while (frames.isEmpty() || condition() && frames.size < SETTLE_FRAMES) frames += recordFrames(1)
        return frames
    }

    /** Advances the paused clock one frame at a time and captures each rendered frame. */
    private fun recordFrames(count: Int): List<ImageBitmap> =
        List(count) {
            advanceFrames(1)
            rule.onRoot().captureToImage()
        }

    /** Ink of each pure-colour marker over the neutral backgrounds; the other channels cancel the background. */
    private class InkSamples(
        private val page: Offset,
    ) {
        var sawPartialConversation = false
        var sawPartialPage = false

        /**
         * Asserts that no frame shows the conversation and the page together, and that from [directionFrom] on
         * each moves only in the leg's direction. A reversal's first frame may still finish the old animation tick.
         */
        fun assertLeg(
            leg: String,
            frames: List<ImageBitmap>,
            opening: Boolean,
            directionFrom: Int = 0,
        ) {
            var previous: Ink? = null
            frames.forEachIndexed { index, frame ->
                val ink = ink(frame)
                val at = "$leg frame $index: $ink"
                assertFalse("header overlaps the page at $at", ink.header > VISIBLE && ink.page > VISIBLE)
                assertFalse("transcript overlaps the page at $at", ink.transcript > VISIBLE && ink.page > VISIBLE)
                previous?.takeIf { index > directionFrom }?.let { last ->
                    val direction = if (opening) 1f else -1f
                    assertTrue("page reversed direction at $at", (ink.page - last.page) * direction >= -STEP)
                    val transcriptStep = (last.transcript - ink.transcript) * direction
                    assertTrue("transcript reversed direction at $at", transcriptStep >= -STEP)
                }
                sawPartialConversation = sawPartialConversation || ink.transcript in VISIBLE..1f - VISIBLE
                sawPartialPage = sawPartialPage || ink.page in VISIBLE..1f - VISIBLE
                previous = ink
            }
        }

        /** Asserts the resting state: either the whole conversation or only the page is visible. */
        fun assertSettled(
            frame: ImageBitmap,
            conversation: Boolean,
        ) {
            val ink = ink(frame)
            val expected = if (conversation) 1f else 0f
            assertEquals("settled header $ink", expected, ink.header, VISIBLE)
            assertEquals("settled transcript $ink", expected, ink.transcript, VISIBLE)
            assertEquals("settled page $ink", 1f - expected, ink.page, VISIBLE)
        }

        /** Reads each marker's ink from the frame at its fixed position. */
        private fun ink(frame: ImageBitmap): Ink {
            val pixels = frame.toPixelMap()
            val header = pixels[216, 24]
            val transcript = pixels[48, 176]
            val page = pixels[page.x.toInt(), page.y.toInt()]
            return Ink(
                header = header.blue - maxOf(header.red, header.green),
                transcript = transcript.red - maxOf(transcript.green, transcript.blue),
                page = page.green - maxOf(page.red, page.blue),
            )
        }
    }

    /** Marker ink from 0 (absent) to 1 (fully drawn). */
    private data class Ink(
        val header: Float,
        val transcript: Float,
        val page: Float,
    )

    @Test
    fun measuredDetailsEdgeMovesInBothDirectionsInAmoled() {
        assertMeasuredEdge(ConversationSettingsRoute.Details, dark = true)
    }

    @Test
    fun measuredComposerEdgeMovesInBothDirectionsInLight() {
        assertMeasuredEdge(ConversationSettingsRoute.Composer, dark = false)
    }

    private fun assertMeasuredEdge(
        destination: ConversationSettingsRoute,
        dark: Boolean,
    ) {
        val route = mutableStateOf<ConversationSettingsRoute?>(null)
        val shape = RoundedCornerShape(20.dp)
        lateinit var motion: ConversationSettingsMotion
        rule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = dark) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    val morph =
                        remember {
                            SettingsCardMorph(fullScreen = true).apply { anchor = ConversationMorphAnchor.Composer }
                        }
                    motion = rememberConversationSettingsMotion(route.value, Unit, morph, animate = true)
                    ConversationSettingsPage(motion, Modifier) {
                        SettingsScaffold(title = "Chat settings", onBack = { route.value = null }) {
                            MeasuredSettingsCard(motion, shape, destination)
                        }
                    }
                    if (motion.keepTranscript) {
                        CompositionLocalProvider(
                            LocalSettingsCardMorph provides morph,
                            LocalConversationSettingsMotion provides motion,
                        ) {
                            Surface(
                                modifier =
                                    Modifier
                                        .align(Alignment.BottomCenter)
                                        .size(220.dp, 44.dp)
                                        .conversationSettingsOutline(shape, Color.Black, Color.Red, 1.dp)
                                        .testTag("source")
                                        .clickable {
                                            motion.launchFromComposer()
                                            route.value = destination
                                        },
                                shape = shape,
                                color = Color.Black,
                                border = BorderStroke(1.dp, Color.Red),
                            ) {}
                        }
                    }
                }
            }
        }
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("source").performClick()
        advanceFrames(6)
        assertMovingRedEdge(motion)
        advanceFrames(30)
        rule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        advanceFrames(10)
        assertMovingRedEdge(motion)
        advanceFrames(30)
        rule.onNodeWithTag("source").assertIsDisplayed()
    }

    @Composable
    private fun MeasuredSettingsCard(
        motion: ConversationSettingsMotion,
        shape: Shape,
        destination: ConversationSettingsRoute,
    ) {
        val report = remember(motion) { motion::reportComposerPreview }
        val (card, _) =
            rememberSettingsNativeSurface(
                destination = "destination",
                fill = Color.Black,
                shape = shape,
                strokeColor = Color.Red,
                onMeasured = report.takeIf { destination == ConversationSettingsRoute.Composer },
            )
        Surface(
            modifier = Modifier.size(180.dp, 48.dp).then(card),
            shape = shape,
            color = Color.Black,
            border = BorderStroke(1.dp, Color.Red),
        ) {}
    }

    private fun assertMovingRedEdge(motion: ConversationSettingsMotion) {
        val (x, y) =
            rule.runOnIdle {
                val bubble = checkNotNull(motion.bubble())
                val shape = surfaceMorphShape(bubble, motion.progress)
                assertTrue(shape.top > bubble.card.bounds.top + 5f)
                assertTrue(shape.top < bubble.origin.top - 5f)
                ((shape.left + shape.right) / 2f).toInt() to shape.top.toInt()
            }
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        assertTrue("Expected the moving red edge at ($x, $y)", (y - 1..y + 2).any { pixels[x, it].red > 0.5f })
    }

    private fun advanceFrames(count: Int) {
        repeat(count) {
            rule.mainClock.advanceTimeByFrame()
            ShadowLooper.idleMainLooper(16L, TimeUnit.MILLISECONDS)
        }
    }

    private fun messageRed() =
        rule
            .onRoot()
            .captureToImage()
            .toPixelMap()[48, 176]
            .red

    private companion object {
        /** Long enough for the 280 ms opening and 230 ms closing legs to settle at 16 ms frames. */
        const val SETTLE_FRAMES = 24

        /** Ink below this is treated as absent. */
        const val VISIBLE = 0.02f

        /** Per-frame tolerance for colour quantisation when checking direction. */
        const val STEP = 0.01f
    }
}
