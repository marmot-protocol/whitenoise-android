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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import dev.ipf.whitenoise.android.ui.common.nativePageBodyPresence
import dev.ipf.whitenoise.android.ui.common.surfaceMorphShape
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsCardMorph
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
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

    @Test
    fun theLiveViewportFadesInBothDirectionsAtItsNativeCoordinates() {
        val route = mutableStateOf<ConversationSettingsRoute?>(null)
        val owner = mutableStateOf("first")
        lateinit var motion: ConversationSettingsMotion
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    val morph = remember(owner.value) { SettingsCardMorph(fullScreen = true) }
                    motion = rememberConversationSettingsMotion(route.value, owner.value, morph, animate = true)
                    ConversationSettingsPage(motion, Modifier) {
                        SettingsScaffold(title = "Chat settings", onBack = { route.value = null }) {
                            Box(Modifier.size(40.dp).testTag("settings-action").clickable {})
                        }
                    }
                    if (motion.keepTranscript) {
                        ConversationSettingsLayer(Modifier.fillMaxSize(), motion.transcriptActive) {
                            val host = Modifier.padding(start = 32.dp, top = 160.dp)
                            Box(host.conversationSettingsBody(motion)) {
                                Box(Modifier.size(32.dp).background(Color.Red).testTag("message"))
                            }
                        }
                    }
                }
            }
        }
        rule.onNodeWithTag("message").assertIsDisplayed()
        assertEquals(1f, messageRed(), 0.01f)
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread {
            route.value = ConversationSettingsRoute.Details
            Snapshot.sendApplyNotifications()
        }
        assertEquals(1f, motion.bodyAlpha, 0f)
        repeat(40) {
            advanceFrames(1)
            val outgoing = motion.bodyAlpha
            val incoming = nativePageBodyPresence(motion.progress, destination = true)
            assertTrue("outgoing=$outgoing overlaps incoming=$incoming", outgoing == 0f || incoming == 0f)
        }
        rule.runOnUiThread {
            route.value = null
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(1_000L)
        assertEquals(1f, motion.bodyAlpha, 0f)
        rule.runOnUiThread {
            route.value = ConversationSettingsRoute.Details
            Snapshot.sendApplyNotifications()
        }
        advanceFrames(6)
        val openingRed = messageRed()
        assertTrue("opening transcript red=$openingRed", openingRed in 0.02f..0.98f)
        rule.onNodeWithTag("message").assertDoesNotExist()
        rule.onNodeWithTag("settings-action").assertDoesNotExist()
        rule.onNodeWithContentDescription(context.getString(R.string.back)).assertIsDisplayed().performClick()
        rule.runOnIdle { Snapshot.sendApplyNotifications() }
        advanceFrames(4)
        val reversingRed = messageRed()
        assertTrue("reversing transcript red=$reversingRed", reversingRed in 0.02f..0.98f)
        rule.mainClock.advanceTimeBy(1_000L)
        assertEquals(1f, messageRed(), 0.01f)
        rule.onNodeWithTag("message").assertIsDisplayed()

        rule.runOnUiThread {
            route.value = ConversationSettingsRoute.Composer
            Snapshot.sendApplyNotifications()
        }
        advanceFrames(6)
        val composerRed = messageRed()
        assertTrue("composer settings opening transcript red=$composerRed", composerRed in 0.02f..0.98f)
        rule.runOnUiThread {
            owner.value = "replacement"
            Snapshot.sendApplyNotifications()
        }
        advanceFrames(1)
        assertEquals(0f, messageRed(), 0.01f)
    }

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
}
