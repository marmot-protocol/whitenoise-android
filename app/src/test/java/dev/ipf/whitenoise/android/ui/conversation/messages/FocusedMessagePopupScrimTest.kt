package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditMotion
import dev.ipf.whitenoise.android.ui.conversation.EDIT_HANDOFF_SCRIM_ALPHA
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Models independently presented chat and popup frames over a white transcript. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FocusedMessagePopupScrimTest {
    @get:Rule val rule = createComposeRule()

    private val host = mutableFloatStateOf(1f)
    private val popup = mutableFloatStateOf(1f)
    private val backdrop = FocusedMessageBackdrop()

    /** The first and last static popup frames need one dim layer, even with no host blur. */
    @Test
    fun reducedPopupKeepsOneScrimAcrossBothWindowBoundaries() {
        val lift = mount(motion = false)
        assertDim(0f)
        rule.runOnIdle { lift.present(hasPreview = true) }
        assertDim(1f)
        assertEquals(0f, backdrop.presence, 0f)
        drawPreview(lift)
        assertEquals(1f, backdrop.presence, 0f)
        assertDim(1f)
        rule.runOnIdle { host.floatValue = 0f }
        assertDim(1f)
        rule.runOnIdle { popup.floatValue = 0f }
        assertDim(0f)
    }

    /** Edit can hide the controls before the popup leaves the composition. */
    @Test
    fun reducedHandoffReleasesTheDimLayerAndAllowsAReplacementOwner() {
        val lift = mount(motion = false)
        rule.runOnIdle { lift.present() }
        assertDim(1f)
        rule.runOnIdle { lift.handoffToOverlay() }
        assertDim(0f)
        rule.runOnIdle { backdrop.owner = mutableFloatStateOf(0.5f) }
        assertDim(0.5f)
    }

    /** A practice menu lacks a composer host and previously drew the dim layer in a separate popup. */
    @Test
    fun reducedStandalonePopupSkipsTheSeparateScrim() {
        val lift = mount(motion = false, inChat = false)
        rule.runOnIdle { lift.present() }
        assertDim(1f)
        rule.runOnIdle { popup.floatValue = 0f }
        assertDim(0f)
    }

    /** Animated entry continues to wait for the preview and follows the chat's draw progress. */
    @Test
    fun animatedMenuStillUsesTheHostScrim() {
        val lift = mount(motion = true)
        rule.runOnIdle { lift.present(hasPreview = true) }
        assertDim(0f)
        drawPreview(lift)
        rule.runOnIdle { host.floatValue = 0.5f }
        assertDim(0.5f)
    }

    /** Supplies separate progress values for the activity and the controls in a single capture. */
    private fun mount(
        motion: Boolean,
        inChat: Boolean = true,
    ): FocusedMessageLift {
        val lift = FocusedMessageLift(source = null, motionEnabled = motion)
        val edit = ComposerEditMotion()
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(
                    LocalFocusedMessageBackdrop provides if (inChat) backdrop else null,
                    LocalComposerEditMotion provides if (inChat) edit else null,
                ) {
                    Box(Modifier.fillMaxSize().background(Color.White)) {
                        FocusedMessageBackdropLease(lift, host)
                        if (inChat) ConversationScrim(backdrop, edit)
                        Box(Modifier.fillMaxSize().then(focusedMessageScrim(lift)))
                        Box(focusedMessageFrame(lift, popup))
                    }
                }
            }
        }
        return lift
    }

    /** Release the existing activity blur latch after the first visible preview. */
    private fun drawPreview(lift: FocusedMessageLift) {
        rule.runOnIdle { lift.onPreviewDrawn(lift.frame(Rect(0f, 0f, 100f, 40f), 1f), 1f) }
    }

    /** Full presence gives 12% white. A second layer would give only 1%. */
    private fun assertDim(presence: Float) {
        val image = rule.onRoot().captureToImage().toPixelMap()
        assertEquals(1f - EDIT_HANDOFF_SCRIM_ALPHA * presence, image[8, 8].red, 0.02f)
    }
}
