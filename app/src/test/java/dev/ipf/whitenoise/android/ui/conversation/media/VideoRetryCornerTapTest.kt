package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A round press highlight must not trim the tap area: a tap in a retry control's corner, inside its square box but
 * outside the drawn circle, still retries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class VideoRetryCornerTapTest {
    @get:Rule val composeRule = createComposeRule()

    private val retryLabel =
        ApplicationProvider.getApplicationContext<android.content.Context>().getString(R.string.video_failed)

    @Test
    fun viewerRetryTakesACornerTap() {
        var retries = 0
        composeRule.setThemed {
            VideoViewerUnavailable(
                cacheInvalidating = false,
                playbackInvalidated = true,
                loadFailed = false,
                onPlaybackRetry = { retries++ },
                onLoadRetry = {},
            )
        }
        tapCorner(insetDp = 4f)
        assertEquals(1, retries)
    }

    private fun tapCorner(insetDp: Float) {
        val inset = cornerInset(insetDp)
        composeRule.onNodeWithContentDescription(retryLabel).performTouchInput { click(Offset(inset, inset)) }
        composeRule.waitForIdle()
    }

    private fun cornerInset(insetDp: Float): Float = with(composeRule.density) { insetDp.dp.toPx() }
}
